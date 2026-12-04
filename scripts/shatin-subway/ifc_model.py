"""将同源 Blender 测绘面与核查行人线写为带香港方格网定位的 IFC4 参考模型。"""
import argparse
import json
from pathlib import Path
from uuid import NAMESPACE_URL, uuid5

import ifcopenshell
import ifcopenshell.api as api
import ifcopenshell.geom
import ifcopenshell.validate


def create(data, filename):
    model = api.run("project.create_file", version="IFC4")

    def root(ifc_class, name, **kwargs):
        entity = api.run("root.create_entity", model, ifc_class=ifc_class, name=name, **kwargs)
        entity.GlobalId = ifcopenshell.guid.compress(uuid5(NAMESPACE_URL, f"hk.hyd/NS23/{name}").hex)
        return entity

    def add_props(entity, name, values):
        pset = api.run("pset.add_pset", model, product=entity, name=name)
        api.run("pset.edit_pset", model, pset=pset, properties=values)

    project = root("IfcProject", "沙田 NS23 公开测绘参考模型")
    length = api.run("unit.add_si_unit", model, unit_type="LENGTHUNIT")
    area = api.run("unit.add_si_unit", model, unit_type="AREAUNIT")
    api.run("unit.assign_unit", model, units=[length, area])
    context = api.run("context.add_context", model, context_type="Model")
    body = api.run("context.add_context", model, context_type="Model", context_identifier="Body",
                   target_view="MODEL_VIEW", parent=context)
    e, n, h = data["gridOrigin"]
    crs = model.create_entity("IfcProjectedCRS", Name="EPSG:2326", GeodeticDatum="Hong Kong 1980",
                              VerticalDatum="Hong Kong Principal Datum", MapUnit=length)
    model.create_entity("IfcMapConversion", SourceCRS=context, TargetCRS=crs, Eastings=e, Northings=n,
                        OrthogonalHeight=h, XAxisAbscissa=1., XAxisOrdinate=0., Scale=1.)
    site = root("IfcSite", "香港沙田")
    facility = root("IfcBuilding", "NS23 · 大涌桥路行人隧道")
    facility.ObjectType = "行人隧道"
    level = root("IfcBuildingStorey", "测绘参考层")
    level.Elevation = 0.
    for parent, child in ((project, site), (site, facility), (facility, level)):
        api.run("aggregate.assign_object", model, products=[child], relating_object=parent)
        api.run("geometry.edit_object_placement", model, product=child)
    add_props(facility, "NS23_资料来源", {
        "设施编号": data["id"], "图幅": data["sheet"], "官方三维原件": data["sourceModel"],
        "设施平面投影面积_m2": round(data["footprintAreaM2"], 6), "测绘单位": "香港特别行政区政府路政署和地政总署",
        "设施边界": data["sources"]["structure"], "三维表面": data["sources"]["geometry"],
        "设施名称依据": data["sources"]["name"], "用途": "公开测绘表面参考 BIM，构造、材料和净空须以竣工资料核实。",
    })

    def place(obj, representation):
        api.run("spatial.assign_container", model, products=[obj], relating_structure=level)
        api.run("geometry.edit_object_placement", model, product=obj)
        api.run("geometry.assign_representation", model, product=obj, representation=representation)

    for group, label in (("upper", "上部测绘面"), ("side", "侧向测绘面"), ("lower", "下部测绘面")):
        obj = root("IfcBuildingElementProxy", f"NS23 · {label}", predefined_type="USERDEFINED")
        obj.ObjectType = label
        faces = [face for face, g in zip(data["faces"], data["groups"]) if g == group]
        used = sorted({v for face in faces for v in face})
        remap = {old: new for new, old in enumerate(used)}
        rep = api.run("geometry.add_mesh_representation", model, context=body,
                      vertices=[[data["vertices"][v] for v in used]],
                      faces=[[[remap[v] for v in face] for face in faces]])
        place(obj, rep)
        add_props(obj, "NS23_测绘表面", {"三角面数": len(faces), "来源原件": data["sourceModel"], "分组依据": "面朝向和相对高度"})
    for name, points in [("设施平面边界", data["footprint"])] + [
        (str(r["routeId"]), r["points"]) for r in data["routes"]
    ]:
        obj = root("IfcAnnotation", "NS23 · " + name)
        line = model.create_entity("IfcPolyline", [model.create_entity("IfcCartesianPoint", tuple(map(float, p))) for p in points])
        rep = model.create_entity("IfcShapeRepresentation", context, "Axis", "Curve3D", [line])
        place(obj, rep)
        if name.isdigit():
            add_props(obj, "NS23_行人路网", {"线路标识": name, "高程来源": "FieldChecking", "路网记录高程_mHKPD": h,
                                      "路网元数据": data["sources"]["routeMetadata"]})
    model.write(str(filename))
    reopened = ifcopenshell.open(str(filename))
    logger = ifcopenshell.validate.json_logger()
    ifcopenshell.validate.validate(reopened, logger)
    if logger.statements:
        raise ValueError(logger.statements)
    proxies = reopened.by_type("IfcBuildingElementProxy")
    if len(proxies) != 3 or len(reopened.by_type("IfcAnnotation")) != 3:
        raise ValueError("缺少表面或线要素")
    triangle_count = 0
    settings = ifcopenshell.geom.settings()
    settings.set("precision", 1.e-7)
    for obj in proxies:
        shape = ifcopenshell.geom.create_shape(settings, obj)
        triangle_count += len(shape.geometry.faces) // 3
    if triangle_count != len(data["faces"]):
        raise ValueError(f"交换模型的面数有差异：{triangle_count}")
    print(f"IFC4 重开、坐标与模式检查通过，{len(proxies)} 组表面，共 {triangle_count} 个三角面。")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mesh", type=Path)
    parser.add_argument("ifc", type=Path)
    args = parser.parse_args()
    create(json.loads(args.mesh.read_text()), args.ifc)
