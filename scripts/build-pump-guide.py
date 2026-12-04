#!/usr/bin/env python3
"""生成独立的泵站双指标验收包。几何、标高及读数均为本例自建数据。"""
import argparse
import base64
import importlib.util
import math
import struct
import zlib
from pathlib import Path

spec = importlib.util.spec_from_file_location("case_guides", Path(__file__).with_name("build-case-guides-data.py"))
guides = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guides)

TIMES = ["2028-03-10T23:52:00+08:00", "2028-03-10T23:59:00+08:00", "2028-03-11T00:13:00+08:00"]
STATION = "RIDGE-HALL"
MOTOR = "MOTOR-AX"
SUMP = "WET-WELL"


def equipment_model():
    """A meter-based motor, concrete plinth and upright well with named, independently pickable nodes."""
    data = bytearray()
    views, accessors, meshes = [], [], []

    def accessor(values, fmt, kind, component_type, target):
        while len(data) % 4:
            data.append(0)
        offset = len(data)
        for value in values:
            data.extend(struct.pack("<" + fmt, *value))
        views.append({"buffer": 0, "byteOffset": offset, "byteLength": len(data) - offset, "target": target})
        entry = {"bufferView": len(views)-1, "componentType": component_type, "count": len(values), "type": kind}
        if kind == "VEC3":
            entry.update(min=list(map(min, zip(*values))), max=list(map(max, zip(*values))))
        accessors.append(entry)
        return len(accessors) - 1

    def mesh(vertices, triangles, material):
        # Flat normals preserve the separate faces of the plinth and cylinders.
        positions, normals = [], []
        for tri in triangles:
            a, b, c = (vertices[i] for i in tri)
            u, v = [b[i]-a[i] for i in range(3)], [c[i]-a[i] for i in range(3)]
            normal = (u[1]*v[2]-u[2]*v[1], u[2]*v[0]-u[0]*v[2], u[0]*v[1]-u[1]*v[0])
            norm = math.sqrt(sum(k*k for k in normal))
            positions.extend((a,b,c)); normals.extend([tuple(k/norm for k in normal)] * 3)
        pos = accessor(positions, "fff", "VEC3", 5126, 34962)
        nor = accessor(normals, "fff", "VEC3", 5126, 34962)
        indices = accessor([(i,) for i in range(len(positions))], "H", "SCALAR", 5123, 34963)
        meshes.append({"primitives":[{"attributes":{"POSITION":pos,"NORMAL":nor},"indices":indices,"material":material}]})
        return len(meshes)-1

    corners = [(-1,-1,-1),(1,-1,-1),(1,1,-1),(-1,1,-1),(-1,-1,1),(1,-1,1),(1,1,1),(-1,1,1)]
    slab = mesh(corners, [(0,2,1),(0,3,2),(4,5,6),(4,6,7),(0,1,5),(0,5,4),
                          (3,7,6),(3,6,2),(1,2,6),(1,6,5),(0,4,7),(0,7,3)], 0)
    def cylinder(material):
        n=24
        rings=[(math.cos(2*math.pi*i/n), y, math.sin(2*math.pi*i/n)) for y in (-1,1) for i in range(n)]
        triangles=[]
        for i in range(n):
            j=(i+1)%n
            triangles.extend(((i,n+i,n+j),(i,n+j,j),(2*n,i,j),(2*n+1,n+j,n+i)))
        return mesh(rings+[(0,-1,0),(0,1,0)],triangles,material)
    motor, well = cylinder(1), cylinder(2)
    def node(name, part, position, scale, **extras):
        return {"name":name, "mesh":part,"translation":position,"scale":scale,"extras":{"objectId":name},**extras}
    nodes=[node("FOUNDATION",slab,[0,0.12,0],[3.7,0.12,1.9]),
           node(MOTOR,motor,[-1.4,1.02,0],[0.56,1.05,0.56],rotation=[0,0,math.sin(math.pi/4),math.cos(math.pi/4)]),
           node(SUMP,well,[1.45,0.69,0],[0.91,0.45,0.91])]
    colors=[[.48,.53,.57,1],[.07,.45,.53,1],[.24,.40,.56,1]]
    return {"asset":{"version":"2.0","generator":"iS3 synthetic pump acceptance fixture"},"scene":0,"scenes":[{"nodes":[0,1,2]}],
            "nodes":nodes,"meshes":meshes,"accessors":accessors,"bufferViews":views,
            "buffers":[{"byteLength":len(data),"uri":"data:application/octet-stream;base64,"+base64.b64encode(data).decode()}],
            "materials":[{"doubleSided":True,"pbrMetallicRoughness":{"baseColorFactor":c,"metallicFactor":.1,"roughnessFactor":.7}} for c in colors]}


def plan_image():
    """A self-authored site plan for the synthetic test area."""
    w, h = 256, 192
    scan = bytearray()
    for y in range(h):
        scan.append(0)
        for x in range(w):
            color = (184,202,169)
            if 65 < y < 86: color = (145,150,149)
            if 42 < x < 148 and 91 < y < 158: color = (204,188,156)
            if 64 < x < 111 and 108 < y < 135: color = (69,112,116)
            if (x-131)**2+(y-121)**2 < 10**2: color = (81,130,149)
            scan.extend(color)
    def chunk(tag, payload):
        return struct.pack(">I",len(payload))+tag+payload+struct.pack(">I",zlib.crc32(tag+payload)&0xffffffff)
    return b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",w,h,8,2,0,0,0))+chunk(b"IDAT",zlib.compress(scan))+chunk(b"IEND",b"")


def build():
    site=dict(originLon=119.88, originLat=30.25, localCrs="RIDGE-ENU", verticalDatum="RIDGE-Z", cellSizeM=2)
    case=guides.CasePack("pump",site,("山脊泵房双指标验收","Ridge pump station acceptance"),STATION,"facility",
                         "reading","mm/s","mm/s",1,"vel")
    case.product.update(productId="AXLE-SENSOR",name="轴承振速仪",dictionaryCode="velocity_stream",topic="ridge/velocity")
    case.product["template"]["templateId"]="AXLE-CONVERT"
    level={"productId":"FLOAT-SENSOR","version":"1","name":"井内液位计","dictionaryCode":"level_stream","topic":"ridge/level",
           "template":{"templateId":"FLOAT-CONVERT","version":"1","field":"reading","sourceUnit":"m","targetUnit":"m",
                       "factor":1,"offset":0,"timeField":"sampledAt"}}
    model=case.original("MECH-SHELL","pump-equipment.gltf","自建泵房设备 glTF",guides.encode(equipment_model()),"model/gltf+json")
    image=case.original("RIDGE-PLAN","site-plan.png","自绘场地平面图",plan_image(),"image/png")
    geo=case.add("SITE-GRID","site-grid.json",{"projectId":guides.PROJECT_MARKER,"crs":"EPSG:4326",
        "bounds":[119.8796,30.2497,119.8804,30.2503],"widthM":77,"heightM":66,"origin":[.5,.5],
        "originLonLat":[119.88,30.25],"footprints":[[[[.22,.47],[.64,.47],[.64,.83],[.22,.83],[.22,.47]]]],
        "grid":{"cols":4,"rows":3,"heights":[11.1,11.1,11.2,11.3,11.05,11.1,11.2,11.25,11,11.08,11.15,11.2],"nativeRangeM":[11,11.3]},
        "sources":{"image":"自绘平面图 · Synthetic site plan","elevation":"自建标高网格 · Synthetic elevations",
                   "footprints":"自建工程轮廓 · Synthetic footprints","verticalDatum":"RIDGE-Z"}},bind=True)
    case.configuration.update(schemaVersion=2,capabilities={"scene":True,"analysis":True,"iot":True,"twin":True,"comparison":False},
        geography={"scene":geo,"image":image,"boundaryZh":"本例用于通用配置验收，设备几何、地图、高程和读数均为自建测试资料。",
                   "boundaryEn":"Synthetic equipment geometry, map, elevations and readings for configuration acceptance."})
    case.profile["registration"]={"primaryAssetId":model["assetId"],"labelZh":"泵房设备","labelEn":"Pump equipment","supportsBuiltinJob":True}
    case.profile["modelLayers"]=[guides.layer(model["assetId"],"泵房机组","Pump equipment")]
    channels=[]; series=[]; points={}; telemetry={}; checks={}
    for obj,zh,en,point,device,channel,product,unit,threshold,values in [
        (MOTOR,"轴承振动速度","Bearing vibration","VS-P17","AXLE-17","vel",case.product,"mm/s",4,[1.4,4.8,2.1]),
        (SUMP,"集水井液位","Wet well level","LS-4","FLOAT-4","head",level,"m",.9,[.42,1.08,.64])]:
        rules=[{"operator":">","threshold":threshold,"color":"#d93026","alarmLevel":"High"},
               {"operator":"<=","threshold":threshold,"color":"#218548","alarmLevel":"Normal"}]
        channels.append({"channel":channel,"productId":product["productId"],"productVersion":"1","rules":rules})
        points[point]={"objectId":obj,"componentId":obj,"deviceId":device,"channel":channel,"raw":values[0]}
        case.rows.extend([(obj,STATION,"facility",zh+"设备"),(point,obj,"point",zh+"测点")])
        telemetry["telemetry/"+device+".ndjson"]=b"".join(guides.encode({"deviceId":device,"channel":channel,"seq":i+1,"sampledAt":time,
             "payload":{"reading":value}}).replace(b"\n",b"")+b"\n" for i,(time,value) in enumerate(zip(TIMES,values)))
        result="TREND-"+channel.upper(); run="SERIES-"+channel.upper(); files=[]
        for i,(time,value) in enumerate(zip(TIMES,values)):
            ref=case.add(channel.upper()+"-SLICE-"+str(i+1),channel+"/frame-"+str(i+1)+".json",{"items":[{"objectId":obj,"value":value}]})
            files.append({"simulationTime":time,"file":case.metadata[ref["assetId"]]})
        man=case.add("INDEX-"+channel.upper(),channel+"/manifest.json",{"resultId":result,"taskId":"DATA-"+channel.upper(),
             "objectId":STATION,"modelVersion":"MECH-SHELL-v1","gridVersion":"LOCAL-INDEX-v1","spatialRef":site["localCrs"],
             "verticalDatum":site["verticalDatum"],"quantity":channel,"unit":unit,"indexKind":"twin_metric","index":{"objectKey":"objectId"},"files":files},guides.MANIFEST_TYPE)
        ev="CAPTURE-"+channel.upper()
        case.configuration["runs"].append({"key":run,"result":result,"label":{"zh":zh,"en":en},"event":{"eventId":ev,"objectId":STATION,
            "sourceTime":TIMES[0],"source":"manual","summary":zh+"文件复演"},"body":{"runId":run,"eventId":ev,"objectId":STATION,
            "serviceId":"FILE-REPLAY","serviceVersion":"1","scenarioStart":TIMES[0],"snapshotId":"SNAP-"+channel.upper(),"inputs":[man]}})
        colors=[guides.rule(">",threshold,"#d93026","超限","danger"),guides.rule("<=",threshold,"#218548","正常","success")]
        colors[0]["labelEn"]="High";colors[1]["labelEn"]="Normal"
        series.append({"resultId":result,"metricLabelZh":zh,"metricLabelEn":en,"decimals":2,"unit":unit,"timeZone":"Asia/Shanghai",
                       "objects":[{"id":obj,"zh":zh,"en":en}],"colorRules":colors})
        checks[point]={"objectId":obj,"resultId":result,"channel":channel,"times":TIMES,"values":values,"unit":unit}
    case.profile.update(resultBinding=series[0],resultBindings=series)
    # Evidence, draft and isolated display reference the same declared event and source times.
    notice = {"publicationId":"RIDGE-NOTICE","version":"1","eventId":"CAPTURE-HEAD","objectId":SUMP,
              "content":"模拟消息：请复核集水井液位。","target":"RIDGE-SCREEN","channel":"display",
              "expiresAt":"2028-03-11T02:00:00+08:00","mode":"sandbox"}
    proof_time = "2028-03-11T00:03:00+08:00"
    proof = case.add("SCREEN-PROOF","duty/terminal-proof.json",{"mode":"sandbox","target":notice["target"],
        "publicationId":notice["publicationId"],"version":"1","stage":"displayed","observedAt":proof_time})
    case.configuration.setdefault("workflows", {})["duty"] = {
        "triage":{"runId":"SERIES-HEAD","resultId":"TREND-HEAD","objectId":SUMP,"pointId":"LS-4",
                  "labelZh":"集水井液位","labelEn":"Wet well level","gridVersion":"LOCAL-INDEX-v1",
                  "unit":"m","threshold":.90,"timeZone":"Asia/Shanghai","index":{}},
        "query":{"eventId":"CAPTURE-HEAD","objectId":SUMP,"hazard":"井内液位偏高","asOf":TIMES[1],"resultId":"TREND-HEAD"},
        "referencePlans":[{"planId":"RIDGE-CHECK","version":"1","objectId":SUMP,"hazard":"井内液位偏高",
            "clause":"泵站演练 2.1","condition":"井内液位超过 0.90 m","source":"泵站验收工程自编",
            "bodyText":"对照源帧复核集水井液位。","validFrom":TIMES[0],"validUntil":notice["expiresAt"]}],
        "publication":notice,
        "delivered":{"receiptId":"RIDGE-ACK","stage":"delivered","occurredAt":"2028-03-11T00:02:00+08:00"},
        "displayed":{"receiptId":"RIDGE-SHOWN","stage":"displayed","occurredAt":proof_time,"evidenceRef":proof}}
    case.offline("SERIES-HEAD", "INDEX-HEAD", "MOBILE-WEST", "RIDGE-LEVEL", {"objectId":SUMP}, "2028-03-12T12:00:00+08:00")
    case.blueprint({"sceneId":"RIDGE-REVIEW", "version":"1","model":model,"gridVersion":"LOCAL-INDEX-v1",
        "layers":["displayModel"],"breaksM":[0.9],"colorRamp":["#218548","#d93026"],"noData":-9999,"rawUnit":"m",
        "timeField":"simulationTime","objectId":STATION,"view":{"crs":site["localCrs"],"eye":[10,-16,11],
        "target":[0,0,1],"fovDeg":48},"scopeObjectIds":[STATION,MOTOR,SUMP],"layerBindings":[{"layerId":"displayModel",
        "mode":"originalModel","asset":model}],"engineMode":"builtin"}, "RIDGE")
    files=case.finish(model["assetId"],model["assetId"],series[0]["colorRules"],
        "本包设备、图形和读数专为软件验收制作。经纬度仅供配准测试。数据日期为虚拟时间。\n".encode(),checks,
        iot_options={"gatewayId":"RIDGE-GATE","sampledAt":TIMES[0],"points":points,"channels":channels,
                     "signal":{"from":TIMES[0],"to":TIMES[-1],"timeZone":"Asia/Shanghai","intervalMinutes":1,"useObservationTimes":True}})
    files.update(telemetry)
    files["04b-dictionary-level.json"]=guides.encode(guides.dictionary("level_stream","液位字典","reading","m"))
    files["06b-template-level.json"]=guides.encode(level["template"])
    files["06b-product-level.json"]=guides.encode(guides.product_reference(level))
    files["README.txt"] += "另导入 04b-dictionary-level.json，发布 06b-template-level.json，再登记 06b-product-level.json。按两通道分别试采和绑定。07-checks.json 列出三个时刻核对值。\n".encode()
    return guides.archive(files)


if __name__ == "__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("output",type=Path,help="输出的配置包 ZIP 文件")
    args=parser.parse_args()
    args.output.parent.mkdir(parents=True,exist_ok=True)
    args.output.write_bytes(build())
