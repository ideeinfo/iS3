"""用 Blender 将同一份米制测绘网格制成可编辑源文件、联网展示模型和预览图。"""
import json
import sys
from pathlib import Path

import bpy
from mathutils import Vector


def material(name, color, alpha=1.0):
    mat = bpy.data.materials.new(name)
    mat.diffuse_color = (*color, alpha)
    mat.use_nodes = True
    bsdf = mat.node_tree.nodes.get("Principled BSDF")
    bsdf.inputs["Base Color"].default_value = (*color, 1)
    bsdf.inputs["Alpha"].default_value = alpha
    bsdf.inputs["Roughness"].default_value = 0.78
    return mat


def display_line(name, points, mat, radius):
    curve = bpy.data.curves.new(name, "CURVE")
    curve.dimensions = "3D"
    curve.bevel_depth = radius
    curve.bevel_resolution = 2
    spline = curve.splines.new("POLY")
    spline.points.add(len(points) - 1)
    for point, position in zip(spline.points, points):
        point.co = (*position, 1)
    obj = bpy.data.objects.new(name, curve)
    bpy.context.collection.objects.link(obj)
    curve.materials.append(mat)
    obj["说明"] = "线宽为显示符号，折点使用来源记录坐标。"
    return obj


def build(data, source_dir, asset_dir, preview):
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.context.preferences.filepaths.save_version = 0
    scene = bpy.context.scene
    scene.unit_settings.system = "METRIC"
    scene["设施编号"] = data["id"]
    scene["数据来源"] = "香港特别行政区政府 路政署、地政总署"
    scene["本地原点_E_N_HKPD"] = data["gridOrigin"]
    scene["水平坐标参考"] = "EPSG:2326"
    scene["设施面符号分类"] = "按表面朝向和高度分组，供参考建模。"
    materials = {
        "upper": material("上部测绘面 · 半透明", (.56, .79, .87), .22),
        "side": material("侧向测绘面", (.72, .61, .43)),
        "lower": material("下部测绘面", (.42, .59, .66)),
    }
    for group, mat in materials.items():
        faces = [face for face, g in zip(data["faces"], data["groups"]) if g == group]
        used = sorted({v for face in faces for v in face})
        remap = {old: new for new, old in enumerate(used)}
        mesh = bpy.data.meshes.new("NS23-" + group)
        mesh.from_pydata([data["vertices"][v] for v in used], [],
                         [[remap[v] for v in face] for face in faces])
        mesh.update()
        obj = bpy.data.objects.new(mesh.name, mesh)
        bpy.context.collection.objects.link(obj)
        mesh.materials.append(mat)
        obj["原件"] = data["sourceModel"]
        obj["设施"] = "NS23"
        obj["图幅"] = data["sheet"]
        obj["来源"] = data["sources"]["geometry"]
    route_mat = material("现场核查行人线", (.02, .79, .69))
    for route in data["routes"]:
        obj = display_line(f"NS23-ROUTE-{route['routeId']}", route["points"], route_mat, .085)
        obj["来源"] = data["sources"]["routes"]
        obj["高程来源"] = "FieldChecking"
    boundary = display_line("NS23-FOOTPRINT", data["footprint"], material("设施边界", (.99, .49, .12)), .055)
    boundary["平面面积_平方米"] = data["footprintAreaM2"]
    boundary["来源"] = data["sources"]["structure"]
    # glTF 导出网格化的线符号，原位保留可编辑的中心线样条于 blend。
    bpy.ops.object.select_all(action="SELECT")
    bpy.ops.export_scene.gltf(filepath=str(asset_dir / "ns23.glb"), export_format="GLB",
                              export_extras=True, export_yup=True, use_selection=True)
    camera_data = bpy.data.cameras.new("设施视图")
    camera = bpy.data.objects.new("设施视图", camera_data)
    scene.collection.objects.link(camera)
    camera.location = (24, 33, 26)
    camera.rotation_euler = (Vector((0, 0, 1.2)) - camera.location).to_track_quat("-Z", "Y").to_euler()
    camera_data.type = "ORTHO"
    camera_data.ortho_scale = 47
    scene.camera = camera
    scene.world = bpy.data.worlds.new("背景")
    scene.world.use_nodes = True
    scene.world.node_tree.nodes["Background"].inputs["Color"].default_value = (.15, .21, .27, 1)
    scene.world.node_tree.nodes["Background"].inputs["Strength"].default_value = .85
    for name, position, energy, size in [("主光", (5, -12, 25), 10500, 17), ("侧光", (-8, 10, 15), 6500, 13)]:
        light = bpy.data.lights.new(name, "AREA")
        light.energy, light.shape, light.size = energy, "DISK", size
        lamp = bpy.data.objects.new(name, light)
        scene.collection.objects.link(lamp)
        lamp.location = position
        lamp.rotation_euler = (-lamp.location).to_track_quat("-Z", "Y").to_euler()
    scene.render.engine = "CYCLES"
    scene.cycles.samples = 20
    scene.render.resolution_x, scene.render.resolution_y = 1100, 560
    scene.render.resolution_percentage = 100
    scene.render.image_settings.file_format = "PNG"
    scene.render.filepath = str(preview)
    for screen in bpy.data.screens:
        for area in screen.areas:
            if area.type == "VIEW_3D":
                area.spaces.active.region_3d.view_rotation = camera.rotation_euler.to_quaternion()
                area.spaces.active.region_3d.view_distance = 43
                area.spaces.active.shading.color_type = "MATERIAL"
    bpy.ops.wm.save_as_mainfile(filepath=str(source_dir / "沙田NS23.blend"))
    bpy.ops.render.render(write_still=True)


if __name__ == "__main__":
    model, src, assets, png = map(Path, sys.argv[sys.argv.index("--") + 1:])
    build(json.loads(model.read_text()), src.resolve(), assets.resolve(), png.resolve())
