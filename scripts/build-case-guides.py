#!/usr/bin/env python3
"""用实际回测图和数据包清单生成在线、离线配置手册。"""
import argparse
from html import escape
import io
import json
from pathlib import Path
import re
import shutil
import zipfile
from case_guide_dag import dag_chapter
from case_guide_portability import portability_chapter

ROOT = Path(__file__).resolve().parents[1]
HELP = ROOT / "services/is3-web/public/help"
CASES = {
    "water": ("01-香港沙田防洪.html", "香港沙田防洪", "从区域底图与台账到北入口和 NS23", "full-ns23"),
    "bridge": ("02-城市桥梁监测.html", "城市桥梁监测", "桥梁合模、裂缝和节点位移", "18-cockpit-c01"),
    "energy": ("03-四平路建筑能耗.html", "四平路建筑能耗", "四栋建筑、电表和单位面积能耗", "18-cockpit-spl_093"),
}
PACKAGE_CONTENT = {
    "water": "台账、水深时次、主备水尺试采与公网补录 CSV、5 米测绘 DTM、正射、三维模型及 NS23 复演表",
    "bridge": "原始桥梁与裂缝测点 FBX、正射影像和地形",
    "energy": "原始四平路建筑 FBX、正射影像和地形",
}
MODEL_SOURCES = {
    "water": "按本章复建的三维场景使用第 2 步登记的 Sentinel-2 影像，并保留原有的 5 米地形和 715 栋周边建筑。NS23 行人隧道附有公开测绘参考 BIM 和 10 帧独立的分区积水模拟。北入口构件用于防洪模拟和同点核值。",
    "bridge": "三维场景使用官方桥梁主体与裂缝测点 FBX。正射影像和高程对应案例的虚拟测试位置，坐标为 121.50° E、31.28° N。",
    "energy": "三维场景使用官方四平路建筑 FBX。按原案例坐标裁剪的正射影像和高程覆盖四栋楼。",
}


def code(value):
    return f"<code>{escape(str(value))}</code>"


def figure(key, image, caption):
    source = f"images/rebuild-{key}-{image}.png"
    return (f'<figure><a href="{source}" target="_blank" rel="noopener"><img loading="lazy" width="1512" height="982"'
            f' src="{source}" alt="{escape(caption)}"></a><figcaption>{escape(caption)}。点击可放大。</figcaption></figure>')


def table(columns, rows):
    head = "".join(f'<th scope="col">{text}</th>' for text in columns)
    body = "".join("<tr>" + "".join(f"<td>{value}</td>" for value in row) + "</tr>" for row in rows)
    return f'<div class="table-wrap"><table><thead><tr>{head}</tr></thead><tbody>{body}</tbody></table></div>'


def shell(title, key, intro, body):
    cards = []
    for case, (path, name, summary, _) in CASES.items():
        current = ' aria-current="page"' if case == key else ''
        cards.append(f'<a class="guide-case-link" href="{path}"{current}><strong>{name}</strong><span>{summary}</span></a>')
    return f"""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>{title}｜iS3 配置手册</title>
<link rel="stylesheet" href="manual.css?v=guide-navigation"><script src="manual.js?v=guide-navigation" defer></script></head>
<body class="{key}">
<header class="guide-header"><div class="guide-header-inner">
<a class="brand" href="index.html"><i>iS3</i>工作台帮助</a>
<div><a href="index.html#blueprint-dag">蓝图 DAG 图解</a> <a href="功能与列表操作.html">功能与列表操作</a> <button type="button" data-help-theme>深色</button></div>
</div></header>
<div class="guide-content"><h1>{title}</h1><p class="guide-intro">{intro}</p></div>
<nav class="guide-cases" aria-label="案例">{"".join(cards)}</nav>
<main class="guide-content">{body}<footer class="foot">iS3 数字孪生工作台 · 三案例配置与复演</footer></main>
</body></html>"""


def download(name, item, key, offline=False):
    asset_field = "data-offline-asset" if offline else "data-download-asset"
    project = code(item["projectId"])
    instruction = (f"点击下载读取随手册分发的 ZIP。原始示范项目为 {project}。" if offline
                   else f"在线下载需要登录工作台，并切换到本案例的示范项目 {project}。")
    return f"""<section id="download-{key}" class="step guide-download-card">
<div><h2>{name}配置数据包</h2><p>{PACKAGE_CONTENT[key]}</p></div>
<a class="guide-download" href="packages/{item['filename']}" download="{item['filename']}"
{asset_field}="{item['assetId']}" data-download-version="{item['version']}" data-project="{item['projectId']}"
data-sha256="{item['sha256']}" data-bytes="{item['byteSize']}">下载配置 ZIP</a>
<div class="guide-hash"><p>{instruction}</p>
{item['byteSize']:,} B · SHA-256 <code>{item['sha256']}</code><p class="guide-status" data-download-status role="status"></p></div>
</section>"""


def original_setup(key, project_id, portable):
    samples = Path(__file__).resolve().parents[1] / "samples"
    catalog = json.loads((samples / "project-assets.json").read_text(encoding="utf-8"))
    seed = catalog[project_id]
    version = next((step["to"] for step in reversed(seed.get("setupUpgrades", []))), seed.get("setupUpgrade", {}).get("to", "1"))
    asset = next(item for item in seed["scopedAssets"]
                 if item["assetId"] == "PROJECT-SETUP" and item["version"] == version)
    original = json.loads((samples / "files" / asset["file"]).read_text(encoding="utf-8"))

    def refs(config):
        profile = config["profile"]
        result = config.get("flood", {}).get("resultId") or profile["resultBinding"]["resultId"]
        return [
            ", ".join(layer["assetId"] for layer in profile["modelLayers"]),
            result,
            ", ".join(run["body"]["runId"] for run in config["runs"]),
            ", ".join(config["iot"]["points"]),
        ]

    rows = [(name, code(left), code(right)) for name, left, right in
            zip(("模型图层", "驾驶舱成果", "运行树", "台账测点"), refs(original), refs(portable))]
    if key == "water":
        setup_note = '新建工程按<a href="#step-02">第 2 步在线取数、逐件登记并发布配置</a>。'
        column = "空白工程发布配置后"
        recovery = (
            '缺少 <code>GIS-AERIAL</code> 时回到项目管理按第 2 步拉取卫星影像。'
            '其他引用缺失时，按第 2 步的文件清单补传对应编号及版本。'
        )
    else:
        setup_note = '创建空白工程时，在第 2 步登记资料包即可建立同一资产。'
        column = "空白工程导包后"
        recovery = (
            '可在「数据基座 → 文件与数据管理」重新单独上传解压目录 <code>assets/</code> 中对应的原文件，'
            '或点「更多操作」中的「导入示例数据包 (ZIP)」重新选择 02-assets.zip 补回缺失文件。'
        )
    return (
        '<section class="step" id="original-setup"><h2>打开原始工程并核对配置</h2>'
        f'<p>选择原始工程 {code(project_id)}。在「时空基座 → 项目管理」的「工程配置修订」查看当前版本。再打开「数据基座 → 文件与数据管理」，点「项目文件库」，'
        f'搜索 {code("PROJECT-SETUP")}，点资产编号。新装示范的版本为 {code(version)}，文件大小 {asset["byteSize"]:,} B 和 '
        f'SHA-256 为 {code(asset["sha256"])}。选中对应版本后可以阅读格式化的 JSON。展开「文件信息」核对整份文件的 SHA-256。若工程发布过其他修订，以配置修订卡显示的版本为准。</p>'
        + figure(key, "00-original-setup", "原始工程的配置预览与文件信息")
        + '<p>原始工程启动时已登记这份配置。' + setup_note
        + '工作台切换工程时读取本工程当前生效的 PROJECT-SETUP，再按其中的引用打开模型、绑定测点、构建运行树和驾驶舱。'
        '下表列出两个工程各自的引用编号，可在「底图与模型」「测点绑定」「分析任务」和「综合态势」中逐项核对。</p>'
        + table(("核对内容", "原始示范工程", column), rows)
        + '<p><strong>目录有记录，读取返回 404 时</strong>　先确认顶部工程和文件版本。' + recovery
        + '回到项目文件库重新点开编号，确认配置内容可读，再刷新驾驶舱核对本案例读数。若返回 409，请比对原始摘要并取回匹配版本。'
        '原始示范工程的同名配置可能使用不同的引用编号和摘要，运维可根据上方摘要从对应示范工程的种子目录恢复原文件。</p></section>'
    )



def shatin_input_item():
    catalog = json.loads((ROOT / "samples/project-assets.json").read_text(encoding="utf-8"))
    asset = next(item for item in reversed(catalog["PRJ-SHATIN"]["scopedAssets"])
                 if item["assetId"] == "CASE-GUIDE-WATER-INPUTS")
    return dict(asset, projectId="PRJ-SHATIN", filename="is3-water-inputs-configuration.zip")


def shatin_workbench_page(offline):
    steps = [
        ("step-01", "创建空白工程", [
            "以「工程与数据管理员」打开「时空基座 → 项目管理」，点「+ 新建工程项目」。"
            "使用未占用的工程编号和名称，业务标签填 <code>water</code>。保存后切换到新工程，记下根区域编号。",
            table(("经度", "纬度", "局部坐标系", "水深高程基准", "栅格分辨率"),
                  [(code("114.1917"), code("22.3819"), code("DEMO-ENU"), code("DEMO-Z"), code("5 m"))]),
        ], []),
        ("step-02", "准备表格和原始资料", [
            "解压上方配置数据包。工作台表单填写设备、坐标、配准与业务参数，表格提供需要批量录入的行。",
            table(("用途", "选择的文件"), [
                ("工程对象、主备水尺及 NS23 台账", code("沙田工程台账.csv")),
                ("在线区域底图", "按下一步从 Copernicus 拉取"),
                ("本地测绘和正射", code("沙田测绘DTM-5m.tif") + "、" + code("沙田正射.webp")),
                ("入口、周边建筑及 NS23 模型", code("北入口.glb") + "、" + code("沙田周边建筑.glb") + "、" + code("NS23-隧道.glb")),
                ("水深时次表及两份 5 米 ASC", code("水深时次.csv") + "、" + code("depth-0815.asc") + "、" + code("depth-0830.asc")),
                ("主备水尺试采和通道激活", code("北入口水尺报文.csv") + "、" + code("备用水尺报文.csv")),
                ("主备水尺公网历史补录", code("PT-01历史补录.csv") + "、" + code("PT-02历史补录.csv")),
                ("3 个分区、10 个模拟时次", code("NS23分区复演.csv")),
            ]),
            "完整复建共需选择 14 件文件。两份 ASC 可批量选择。工程配置、栅格分析成果清单和设施复演数据由工作台生成。",
        ], []),
        ("online-geography", "在线拉取区域地形和影像", [
            "在「时空基座 → 项目管理」找到「在线获取真实地形与卫星影像（Copernicus）」，填写下列范围。勾选地形和卫星影像，"
            "点「检索候选数据」及「拉取并登记为本工程受控资产」。首次保存的资产版本为 1。",
            table(("西", "南", "东", "北"), [
                tuple(code(value) for value in ("114.1819670989", "22.3728456255", "114.2014381706", "22.3909536166")),
            ]),
            "文件库应出现 <code>COPERNICUS-DEM</code> 与 <code>SENTINEL2-RGB</code>。"
            "GLO-30 为 EGM2008 在线区域地形，沙田局部测绘地形采用 HKPD。",
        ], [("full-online", "已拉取并登记在线区域地形和影像")]),
        ("object-dictionaries", "通过表单发布字典", [
            "打开「数据基座 → 项目数据字典」，点「新建字典」。填写以下两个字典，版本均为 1。每个字典校验后发布。",
            table(("字典编码", "类型", "字段编码 / 名称 / 类型 / 用途 / 单位"), [
                (code("guide_water_objects"), "通用",
                 code("objectId") + " / 对象编号 / string / attr<br>" + code("name") + " / 对象名称 / string / attr"),
                (code("guide_water_observations"), "时序",
                 code("deviceCode") + " / 设备编号 / string / ts_identity<br>"
                 + code("sampledAt") + " / 采集时间 / timestamp / ts_time<br>"
                 + code("depth_mm") + " / 监测量原值 / double / ts_field / mm"),
            ]),
        ], []),
        ("step-04", "导入工程对象和测点台账", [
            "在电子表格中打开 <code>沙田工程台账.csv</code>，将 <code>AREA-01</code> 的 <code>parentId</code> 填为刚创建工程的根区域，保存为 UTF-8 CSV。",
            "进入「数据基座 → 工程对象」，点「批量导入台账」。选择 CSV，预览、勾选并提交 6 行。"
            "对象树包含区域、地下通道、北入口、主尺 <code>PT-01</code>、备尺 <code>PT-02</code> 和 <code>NS23</code>。",
        ], [("full-registry", "六条工程对象台账 CSV 预检")]),
        ("survey-assets", "登记测绘、正射和原生模型", [
            "在「数据基座 → 文件与数据管理」点「+ 上传项目文件」，逐件选择下列文件。展开高级选项填写文件逻辑编号，版本均为 1。",
            table(("原件", "文件逻辑编号"), [
                (code("北入口.glb"), code("MODEL-ENTRANCE")),
                (code("沙田测绘DTM-5m.tif"), code("SHATIN-DTM")),
                (code("沙田正射.webp"), code("SHATIN-AERIAL")),
                (code("沙田周边建筑.glb"), code("SHATIN-BUILDINGS")),
                (code("NS23-隧道.glb"), code("SHATIN-NS23-GLB")),
            ]),
            "选择 DTM 时确认页面识别为「数字高程模型 (GeoTIFF DEM)」，开启空间图层自动转换，源高程基准选择 HKPD。"
            "上传后核对系统登记的 <code>SHATIN-DTM-TERRAIN</code>。原件为 EPSG:2326 的 401 × 401 格、5 米测绘地形，"
            "系统重投影后的显示网格为 415 × 386 格。",
        ], [("full-terrain", "文件库回读原始 DTM 与地形处理结果")]),
        ("iot-onboarding", "试采并激活主备水尺通道", [
            "切换为「物联接入工程师」，打开「物联基座 → 物联产品」，在「换算模板」发布 <code>GUIDE-WATER-CONVERT</code> v1。"
            "字段为 <code>depth_mm</code>，源单位 mm，目标单位 m，系数 0.001，偏置量 0。",
            "切换到「网关监听」登记 <code>GUIDE-WATER-DEVICE</code> v1。名称填「香港沙田防洪试采设备」，使用感知字典 "
            "<code>guide_water_observations</code>，主题填 <code>is3/guide/water</code>，选择已发布的换算模板。",
            "打开「物联基座 → 物联任务」，点「新增试采与报文导入」。分别选择 <code>北入口水尺报文.csv</code> 和 <code>备用水尺报文.csv</code>，"
            "将 <code>GAUGE-A / h</code> 绑定 <code>PT-01</code>，将 <code>GAUGE-B / h</code> 绑定 <code>PT-02</code>。"
            "对每支水尺选中已登记的产品，依次点「1. 执行试采预览」和「2. 激活通道绑定」。",
        ], []),
        ("water-history-import", "在公网补录历史水尺数据并查询", [
            '登录 <a href="https://is3.ontobase.ai/login">公网 443 工作台</a>，切换到刚配置的工程和「工程与数据管理员」岗位。'
            '也可使用同工程的「物联接入工程师」补录。先确认两支水尺的通道均已激活。',
            "进入「物联基座 → 数据查看」，选「时序数据」。在「测点」选主尺 <code>PT-01</code>，"
            "在「历史 CSV 补录」卡片点「选择 CSV」，直接选择资料包里的 <code>PT-01历史补录.csv</code>。"
            "点「预检」，确认空白工程显示有效 2 条、重复 0 条，再点「确认补录」。"
            "切换测点为备尺 <code>PT-02</code>，同样补录 <code>PT-02历史补录.csv</code>。重复预检已入库的文件时，每份应识别 2 条重复。",
            "两份补录文件已经按五列表头 <code>sampledAt,deviceId,channel,seq,payload</code> 整理，可直接选择。"
            "试采用的两份六列报文用于上一节的通道激活。",
            "留在「时序数据」，把起止时间设为北京时间 2026-11-16 08:10 至 08:35，聚合粒度选「原始观测」。"
            "分别选择 <code>PT-01</code> 和 <code>PT-02</code>，点击「读取数据」，核对各 2 条。"
            "也可由同工程只读巡检员查询。场景发布后，按<a href=\"#step-13\">驾驶舱回读步骤</a>核对两个测点。",
            table(("测点 / 通道", "08:15", "08:30"), [
                ("主尺 PT-01 / GAUGE-A / h", "0.120 m", "缺测"), ("备尺 PT-02 / GAUGE-B / h", "0.100 m", "0.130 m"),
            ]),
        ], [("full-gauges", "备用水尺的两条历史观测回读")]),
        ("step-05", "填写防洪、地理及设施表单", [
            "切回工程与数据管理员，打开「时空基座 → 项目管理」，在「防洪工程配置」点「展开配置」。",
            table(("表单项", "沙田填写值"), [
                ("分析区域 / 核值对象 / 观测测点", code("AREA-01 / ENT-01 / PT-01")),
                ("场景模型", code("北入口.glb · v1")),
                ("局部东、北坐标 (m)", code("270 / -295")),
                ("地坪 / 入口槛 / 深水阈值 (m)", code("3.20 / 3.40 / 0.30")),
                ("显示时区", code("Asia/Hong_Kong")),
            ]),
            "用「导入 CSV / Excel」选择 <code>水深时次.csv</code>，再用「批量选择 ASC」同时选择两份源栅格。"
            "两行显示「已匹配 · v1」后展开「实景与设施复演」。",
            "勾选「叠加在线区域资料」，选择刚拉取的 GLO-30 和 Sentinel-2。"
            "需要单独复核在线区域地形时，可以先发布这一版，在场景视图配置完成分析、接收和保存草稿，核对两个图层实际加载后再补录下列测绘项。",
            table(("模块", "选择或填值"), [
                ("区域推演时次（分钟）", code("5, 10, 15, 20, 25, 30")),
                ("本地测绘资料", code("SHATIN-DTM-TERRAIN / SHATIN-AERIAL / SHATIN-BUILDINGS") + " 各 v1。建筑 715 栋，模型原点高程 12 m。资料署名填写香港地政总署。"),
                ("设施复演", "选择 NS23 台账设施及 " + code("NS23-隧道.glb") + "。英文名填 Tai Chung Kiu Road Subway。"),
                ("设施锚点", code("114.1940571268748° E / 22.38065489118855° N / 3.214 m") + "，沿用测绘地形的 HKPD。"),
                ("导入设施模板", code("NS23分区复演.csv") + "，预检应识别 30 条分区时序记录。"),
            ]),
            "点「预检配置」确认 2 帧水深、核值点第 284 行第 381 列、715 栋建筑、3 个设施分区和 10 个复演时次。"
            "点「发布工程配置」。设施表的局部坐标栏按模板填写东、北坐标对，同一分区的边界和面积在各时次保持一致。",
        ], [("full-preview", "完整工程预检显示地形、建筑和设施时次")]),
        ("point-placement", "在测绘图层上登记水尺位置", [
            "以物联接入工程师打开「物联基座 → 测点绑定」，选择「构件布点」。分别选择两个水尺，切换「GIS 地图」，"
            "点「开始布点」后点击测绘画布中的对应位置，再保存。核对点位挂接的地形修订、局部米制坐标和 HKPD 高程。",
        ], [("full-placement", "双水尺布点及工程米制位置")]),
        ("step-11", "提交栅格分析并接收成果", [
            "以业务运行员打开「数字孪生 → 场景视图配置」，点「开始计算」。看到「计算已完成」后点「接收成果」。"
            "平台读取两份原始 5 米 ASC，计算湿格、淹没面积、深水面积、积水体积及北入口水深，生成成果清单和汇总 CSV。",
        ], []),
        ("step-12", "同点核值并发布场景", [
            "以工程与数据管理员打开「场景视图配置」，点「保存场景草稿」。确认实际加载在线影像、局部正射、测绘地形及周边建筑。"
            "点「核对全部 2 帧」。核值通过后点「发布场景」，确认出现「场景已发布」。",
            table(("时间", "模拟净水深", "原报文观测"), [("08:15", "0.140 m", "0.120 m"), ("08:30", "0.310 m", "缺测")]),
        ], [("full-published", "两帧同点核值及场景发布")]),
        ("step-13", "在综合态势核对区域和 NS23", [
            "确认场景已发布，登录账号在当前工程已获授「只读巡检员」。同一账号兼有该岗位时，可以保留当前的「工程与数据管理员」岗位。"
            "岗位由有授权权限的管理员在「系统管理 → 用户与权限」的「工程岗位矩阵」中分配。",
            "进入「数字孪生 → 综合态势」，在时次条依次选择 08:15 和 08:30。"
            "在视口左侧「测点」先选 <code>PT-01</code>，再选 <code>PT-02</code>，从右侧对象详情的「实测记录」回读。"
            "主尺为 0.120 m 和「当前时段无记录」，备尺为 0.100 m 和 0.130 m。只授工程管理员岗位时，驾驶舱读取会返回 403。",
            "切换到图层面板，分别开关航空影像、公开地形和 715 栋周边建筑。核对北入口两帧模拟水深与场景装配一致。"
            "区域 09:00 推演水深为 0.650 m。",
            "点视点按钮「NS23 · 大涌桥路行人隧道」进入设施模型。沿独立时次条切换 10 个时次，核对以下三个代表时次。"
            "设施积水为资料包提供的独立情景模拟，主备水尺的观测留在北入口。",
            table(("时间", "西北段", "积水体积", "积水分区"), [
                ("08:15", "0.000 m", "0.00 m³", "0"),
                ("08:50", "0.376 m", "31.79 m³", "3"),
                ("09:00", "0.275 m", "19.65 m³", "3"),
            ]),
            "在 153 的空白工程复建中，用户选择及提交的 JSON 文件均为 0。",
        ], [("full-layers", "区域正射、地形和建筑图层"), ("full-ns23", "NS23 峰值时次的西北段水深和积水体积")]),
        ("twin-publication", "发布入口模型和孪生组", [
            "以工程与数据管理员打开「时空基座 → 底图与模型」。选内置引擎、<code>MODEL-ENTRANCE</code> v1 及 glTF 原件格式。"
            "展开高级选项，模型编号填 <code>SHATIN-ENTRANCE-NORMALIZED</code>，发布版本填 1，然后提交模型作业。",
            "在「数字孪生 → 孪生体配置」新建分组。编号为 <code>GUIDE-WATER-TWINS</code>，名称为「香港沙田防洪孪生组」，"
            "模板为 <code>GUIDE-WATER-TWIN</code>，模型选刚发布的 v1，主表选 <code>guide_water_objects</code> v1，类别选入口，"
            "工程对象选 <code>ENT-01</code>。感知子表填 <code>guide_water_observations</code>，分析成果填上一阶段接收到的成果编号。"
            "保存后核对一个入口实例。",
        ], [("full-twin", "已发布的入口孪生实例及所属模型")]),
    ]
    links = '<nav class="toc" aria-label="配置步骤"><strong>配置步骤</strong><ol>' + "".join(
        f'<li><a href="#{anchor}">{title}</a></li>' for anchor, title, _, _ in steps
    ) + '</ol></nav>'
    sections = []
    for anchor, title, instructions, photos in steps:
        items = "".join(text if text.startswith('<div class="table-wrap">') else f"<p>{text}</p>"
                        for text in instructions)
        pictures = "".join(figure("water", image, caption) for image, caption in photos)
        sections.append(f'<section class="step" id="{anchor}"><h2>{title}</h2>{items}{pictures}</section>')
    reference = ('<section class="step" id="original-setup"><h2>原示范工程</h2>'
                 '<p>选择 <code>PRJ-SHATIN</code>，可查看已发布的地理图层、区域水深以及 NS23 隧道的既有复演。</p></section>')
    body = ('<div class="guide-layout">' + links + '<div>'
            + download("沙田", shatin_input_item(), "water", offline) + "".join(sections) + reference + '</div></div>')
    return shell("香港沙田防洪", "water", "从空白工程拉取在线底图，导入测绘与观测资料，发布北入口防洪场景并回放 NS23。", body)


def case_page(key, archive_dir, download_item, offline=False):
    if key == "water":
        return shatin_workbench_page(offline)
    _, name, _, _ = CASES[key]
    with zipfile.ZipFile(archive_dir / download_item["filename"]) as source:
        project = json.loads(source.read("01-project.json"))
        product = json.loads(source.read("06-product.json"))
        template = json.loads(source.read("06-template.json"))
        with zipfile.ZipFile(io.BytesIO(source.read("02-assets.zip"))) as contents:
            setup = json.loads(contents.read("project-setup.json"))
            manifest = json.loads(contents.read("assets.json"))
    raw_model_rows = []
    raw_gis_rows = []
    replay_json_count = 0
    for entry in manifest.get("assets", []):
        rel_path = entry.get("path", "")
        lower = rel_path.lower()
        if lower.endswith((".glb", ".gltf", ".fbx", ".obj")):
            raw_model_rows.append((code(f"models/{Path(rel_path).name}"), code(entry.get("assetId", "")), "时空基座 → 底图与模型（+ 上传三维模型 / 3D Tiles）"))
        elif lower.endswith((".tif", ".tiff", ".webp", ".asc", ".geojson", ".png", ".jpg")):
            raw_gis_rows.append((code(f"gis/{Path(rel_path).name}"), code(entry.get("assetId", "")), "数据基座 → 文件与数据管理（+ 上传项目文件）"))
        else:
            replay_json_count += 1
    raw_upload_rows = raw_model_rows + raw_gis_rows
    twin = setup["twin"]
    items = setup["iot"]["points"]
    module = {"water": "防洪内涝与地下空间", "bridge": "桥梁与结构监测", "energy": "园区与建筑能耗"}[key]
    steps = []

    def add(title, text, check, photos):
        anchor = f"step-{len(steps)+1:02}"
        blocks = ('<div class="table-wrap">', '<details ', '<h3>')
        details = "".join(line if line.startswith(blocks) else f"<p>{line}</p>"
                          for line in text if line)
        shots = "".join(figure(key, image, caption) for image, caption in photos)
        steps.append((title, anchor, f'<section class="step" id="{anchor}"><h2>{title}</h2>{details}'
                      f'<p class="result"><strong>应看到</strong> {check}</p>{shots}</section>'))

    add("创建工程", [
        "下载并解压上方 ZIP。以工程与数据管理员账号登录。打开「时空基座 → 项目管理」，点「+ 新建工程项目」。",
        f"使用新的编号，例如 {code('CASE-' + key.upper() + '-01')}。中文名称和英文名称见 {code('01-project.json')}。业务标签可填写「{module}」或本单位的分类名称；工程将从随后导入的配置读取所需能力。",
        f"输入经度 {project['originLon']}° E、纬度 {project['originLat']}° N，局部坐标填写 {code(project['localCrs'])}，高程基准填 {code(project['verticalDatum'])}。"
        + ("默认栅格分辨率填 5 m。" if key == "water" else "默认栅格分辨率留空。"),
        "点「创建项目」，再点「立即切换至该项目」。初始成员仅有创建者。需要其他账号协作时，在「工程成员」中按账号授予访问。",
    ], "工程仅有一条自动创建的总区。记录根区域编号，用于导入台账。", [("01-created", "新建工程回执与切换入口")])
    add("上传三维模型、真实底图与教学复演包", [
        f"<strong>按本案例复建时用 ZIP 批量登记。</strong>在「数据基座 → 文件与数据管理」打开「更多操作」，点「导入示例数据包 (ZIP)」，选择解压所得的 {code('02-assets.zip')}。依次点「确认登记」「预检配置」，核对差异后在同一抽屉点「发布配置」，看到「配置已生效」后继续。内包含案例模型、底图、配置与复演成果。",
        f"<strong>替换或补充自有资料时再单独上传。</strong>外层的 {code('models/')} 和 {code('gis/')} 供查看原件或选择不同资料。模型从「时空基座 → 底图与模型」登记，正射和地形从「数据基座 → 文件与数据管理」登记。只需通用底图时，可在「时空基座 → 项目管理」点击「拉取并登记为本工程受控资产」，在线获取 Copernicus GLO-30 地形和 Sentinel-2 卫星影像。",
        table(["解压后原始文件路径", "推荐文件编号（自动识别/高级可覆写）", "上传入口"], raw_upload_rows),
        f"内包还包含 {replay_json_count} 个案例配置和预计算成果文件，其中 <code>project-setup.json</code> 定义工程关联，<code>manifest-*.json</code> 提供成果索引。复演使用这些已登记的文件。",
        MODEL_SOURCES[key],
        f"配置发布生效后，打开「时空基座 → 底图与模型」「物联基座 → 测点绑定」和「数字孪生 → 综合态势」，分别核对本工程的模型、测点和结果编号。",
        f"用 {code('08-source-inventory.json')} 核对原始模型和空间资料的 SHA-256。{code('资料来源及许可.md')} 列出公开 GIS 的出处与许可。工程核值沿用本案例局部高程基准。",
    ], f"{code(twin['model'])}、{code('GIS-MAP')} 和 {code('GIS-SCENE')} 已上传登记，{code('PROJECT-SETUP')} 显示「已生效」。",
        [("02-staged", "确认登记后，资料已暂存"),
         ("02-preflight", "预检通过后核对配置差异，再点击发布配置"),
         ("03-active", "发布后的配置生效回执")])
    add("发布对象与感知字典", [
        "在工作台顶部的岗位栏点击「工程与数据管理员」。打开「数据基座 → 项目数据字典」，点「导入字典 JSON」。",
        f"依次导入 {code('03-dictionary-main.json')}、{code('04-dictionary-telemetry.json')}。每份先点「校验字段规则」，查看字段，再点「发布字典版本」。",
        "管理表列出当前工程的已发布版本。需要标准模板时，可在导入窗口下载；需要修改已发布字典时，从相应行点「新版本」。",
        f"核对时序字典的采集时间是 timestamp，数值字段为 {code(template['field'])}，单位为 {code(template['sourceUnit'])}。",
    ], f"{code(twin['dictionary'])} 与 {code(twin['telemetry'])} 均由当前项目发布为 v1。",
        [("04-main-dictionary", "对象主表字典发布"), ("05-telemetry-dictionary", "监测量时序字典发布")])
    add("导入工程台账", [
        f"复制 {code('05-registry.csv')}，用 UTF-8 文本编辑器把 {code('AREA-NEW-PROJECT')} 替换成第 1 步记录的根区域编号。",
        "打开「数据基座 → 工程对象」，点「批量导入台账」。上传修改后的 CSV，点「预览导入」。核对父对象与测点，勾选通过的行，点「提交已选记录」。",
        "添加单条对象时，可以先在对象树选定上级。工程有多个顶层对象时，请在新增表单明确选择上级。",
        "如果提示父对象缺失，检查 CSV 中的根区域编号和当前工程。关闭导入窗口后核对已入库对象树。",
    ], "导入回执和主表数量一致。各级区域、构件和测点的父子关系有效。",
        [("06-registry-preview", "台账预检与审核"), ("07-registry-stored", "已入库对象列表")])
    model_photos = [("08-model-published", "构件预览与模型作业发布回执")]
    if key == "bridge":
        model_photos.append(("08-model-source", "原始桥梁主体、裂缝测点与正射底图"))
    if key != "water":
        model_photos.append(("08-converted-model", "原始 FBX 转换后的真实网格、输入摘要及输出摘要"))
    add("发布工程模型", [
        f"保持「工程与数据管理员」，在「时空基座 → 底图与模型」中读取 {code(twin['model'])}。左键旋转、右键平移、滚轮缩放。",
        f"在「模型转换发布作业」选「内置 glTF / FBX」。在「已登记原件」选择 {code(twin['model'])}，原件格式 glTF、原件版本 1。展开「高级选项（自定义作业/模型编号与版本）」，填写模型编号 {code(twin['model'])}、发布版本 1 和新作业编号，点「提交模型作业」。",
        {
            "water": "北入口构件用于核值。到驾驶舱查看真实地形和周边建筑。",
            "bridge": f"{code(twin['model'])} 用于中跨节点复演和孪生组登记。发布后点「合模预览」，加载 {code('MODEL-BRIDGE-ORIGINAL')} 和 {code('MODEL-GAUGES')} 两份原始 FBX。",
            "energy": f"{code(twin['model'])} 是从原始 FBX 保留四栋建筑几何转换的 glTF。点「查看原模型」打开 {code('MODEL-CAMPUS-ORIGINAL')}。",
        }[key],
        (f"再选原件 {code('MODEL-BRIDGE-ORIGINAL' if key == 'bridge' else 'MODEL-CAMPUS-ORIGINAL')}，原件版本 1、格式 FBX。为这次作业和输出模型分别填写新编号。提交后在「项目模型作业」跟踪转换，待「已发布」出现，点「查看发布产物」，旋转和缩放核对几何。比对原件与数据包的 SHA-256，另存产物的 SHA-256 供复核。"
         if key != "water" else "核对发布版本、输入原件与输出摘要。沙田的地形与洪水深度来自独立的空间资料及成果栅格。"),
    ], "作业状态已发布，供当前工程孪生组选择。",
        model_photos)
    add("发布换算模板并登记网关接入版本", [
        f"在顶部岗位栏选择「物联接入工程师」。打开左侧「物联基座 → 物联产品」，切到「换算模板」，点「+ 发布换算模板」。按案例 ZIP 解压后的 {code('06-template.json')} 填写并点「发布模板版本」。",
        table(["模板字段", "本案例的值"], [
            ("模板编号与版本", code(f"{template['templateId']} · v{template['version']}")),
            ("载荷数值字段", code(template["field"])),
            ("源单位 → 目标单位", f"{code(template['sourceUnit'])} → {code(template['targetUnit'])}"),
            ("乘法系数 / 偏置量", f"{code(template['factor'])} / {code(template['offset'])}"),
        ]),
        f"本案例报文使用网关接入版本。切到「网关监听」，点「登记网关接入版本」。根据 {code('06-product.json')} 填写产品编号、版本、名称、入库时序字典和默认订阅主题。",
        table(["产品字段", "在产品 JSON 中的位置", "本案例的值"], [
            ("产品编号", code("productId"), code(product["productId"])),
            ("版本", code("version"), code(product["version"])),
            ("产品名称", code("name"), escape(product["name"])),
            ("入库时序字典编码", code("dictionaryCode"), code(product["dictionaryCode"])),
            ("默认订阅主题", code("topic"), code(product["topic"])),
            ("换算模板版本", code("templateRef.templateId / version"), code(f"{template['templateId']} · v{template['version']}")),
        ]),
        "在「换算模板版本」选择刚发布的规则，核对字段、单位和系数后点「保存网关接入版本」。回到「物联产品」，选中产品即可在「版本记录」看到这一版。",
        "建立监听时，在「网关监听」选中已登记版本，填写任务编号、协议、主机、端口和订阅主题。",
    ], f"在「物联产品」可查到 {code(product['productId'])} v{escape(str(product['version']))}。在「网关监听」可查询使用该版本的设备与测点。", [])
    rows = [(code(f'telemetry/{entry["deviceId"]}.ndjson'), code(point), code(entry["componentId"]),
             f'{entry["raw"]} {template["sourceUnit"]}', f'{entry["raw"]*template["factor"]:.3f} {template["targetUnit"]}')
            for point, entry in items.items()]
    device_table = table(["报文文件", "台账测点", "构件", "首帧原值", "首帧换算"], rows)
    sampling_photos = []
    add("试采并激活通道", [
        "选择已导入台账的案例工程，在顶部岗位栏切换到「物联接入工程师」。进入左侧「物联基座 → 物联任务」，点页头右侧「+ 新增试采与报文导入」。侧栏收起时，点左上角「展开导航」。",
        f"{code('telemetry/')} 是 {code(download_item['filename'])} 解压后的设备报文文件夹，和 {code('02-assets.zip')} 同级。若下载的是四套案例总包，先从 {code('packages/')} 找到该案例 ZIP，再解压。每个 {code('.ndjson')} 文件按行保存采样记录，包含设备、通道、采集时间、序号和读数。",
        f"<strong>选报文文件。</strong>点「选择 NDJSON / CSV 报文文件」，按下表一次选一个文件。看到「已读取」和报文条数后，核对设备编号、通道 {code(setup['iot']['channel'])} 和原始载荷。",
        "<strong>选择测点并核对换算。</strong>工程配置提供设备通道与测点的对应关系。若能匹配唯一的测点和已登记产品版本，弹窗会显示「工程匹配」。"
        "点「使用工程配置」带入测点与产品版本。也可自行选择「绑定台账测点」和「物联产品版本」。测点缺少时，先确认第 4 步的台账已导入当前工程。",
        f"<strong>换算规则。</strong>选择 {code(product['productId'])} v{escape(str(product['version']))} 后查看「继承换算模板」。应显示 {code(template['templateId'])} v{escape(str(template['version']))}。<a href=\"#step-06\">查看第 6 步的发布值</a>。",
        device_table,
        "<strong>预览、激活。</strong>点「1. 执行试采预览」，以表中首帧换算值核对结果，再点「2. 激活通道绑定」。第 1 个按钮下方显示待补项，第 2 个按钮等预览通过后启用，第 3 个按钮在内网或独立沙箱回放报文。每份文件分别预览并激活。",
    ], f"激活 {len(items)} 台设备，各设备和测点与上表一致。", sampling_photos)
    add("上报并回读报文", [
        "从授权内网或独立本机沙箱进入，继续使用「物联接入工程师」。进入「物联基座 → 物联任务」，点「+ 新增试采与报文导入」，依次选择相同的 NDJSON 文件。",
        "核对设备和通道后点「3. 批量回放（内网）」。检查每条记录收到的状态和测点。",
        "如果上报提示未绑定，返回步骤 7，确认设备、通道和当前工程一致。",
        f"切换「只读巡检员」，进入「物联基座 → 数据查看」。选择测点，核对本包配置的查询起止时间 {code(setup['iot']['signal']['from'])} 和 {code(setup['iot']['signal']['to'])}，再点「读取时序数据」。图表按 {code(setup['iot']['signal']['timeZone'])} 显示时刻。",
    ], "上报回执标记接收。按台账测点或设备通道读取的时序，应与同一份报文的换算值一致。",
        [("12-telemetry-ingested", "原始报文上报的实际回执"), ("12-signal-readback", "按测点回读时序与采集状态")])
    add("绑定模型构件", [
        "切回「物联接入工程师」，进入「物联基座 → 测点绑定」。如果默认显示「设施分区」，先切到「构件布点」。在左侧搜索并选择台账测点。",
        "选择「模型」或「GIS 地图」。首次布点点击「在模型上布点」或「在 GIS 上布点」，已有位置点击「重新布点」。左键拖拽旋转，右键拖拽平移，滚轮缩放。单击构件或地形表面，核对位置来源与坐标后点「保存位置」。刷新并重选测点可读取保存的位置。",
        "在驾驶舱的测点列表分别选择主水尺和备用水尺，核对各自的读数和已登记位置。" if key == "water" else "",
    ], "右侧显示「位置已保存」和位置修订。设备通道和历史观测仍从各自的页面查看。",
        [("13-consolidated-binding", "测点关联到所选三维构件")])
    add("发布孪生组", [
        "切到「工程与数据管理员」，打开「数字孪生 → 孪生体配置」，点「新建孪生组」。",
        f"分组编号 {code(twin['group'])}，已发布模型 {code(twin['model'])}，主表字典 {code(twin['dictionary'])} v1，感知子表 {code(twin['telemetry'])}。",
        "工程对象范围留空可装配当前工程中符合本配置类型的对象。点「发布孪生组」，在实例主表按对象编号检查。",
    ], "实例显示当前项目的对象、模型版本及关联数据。",
        [("14-twin-instances", "孪生组和实例目录回读")])
    jobs = [(code(p["body"]["runId"]), code(p["body"]["objectId"]), code(p["result"])) for p in setup["runs"]]
    analysis_photos = [("15-results-" + plan["body"]["runId"].lower(), plan["result"] + " 成果接收与文件核验")
                       for plan in setup["runs"]]
    if key == "bridge":
        analysis_photos.append(("15-bridge-node-compare", "节点 128 基准与派生结果对照"))
    add("接收并核验分析成果", [
        "切到「业务运行员」，打开「分析基座 → 分析任务」。从左侧运行树依次点选下表运行，点「提交当前运行」，再点「接收并核验成果」。",
        "刷新或重新登录同一工程，以运行编号检索目录。点击父、子节点，核对次生或复算关系和各自的成果编号；展开成果清单，核对图层版本和文件摘要。检索显示“没有匹配的运行”时，可清除关键词或检查当前工程。",
        "这些任务读取已计算的成果文件进行复演。文件来源、版本与摘要可在成果清单中核对。该步骤不会重新运行专业求解器。",
        table(["运行编号", "对象", "成果编号"], jobs),
        "桥梁的三项成果都接收后，进入「分析基座 → 桥梁位移分析」。点「核对节点 128」核对两帧，再点「派生复演 BRIDGE-FEM-2」。确认原成果保持 2.00、3.20 mm，派生结果为 1.80、2.80 mm。" if key == "bridge" else "",
    ], "运行成功且成果接收就绪。派生任务和父任务是独立成果。若缺件，检查项目、清单编号和文件版本。",
        analysis_photos)
    subway_steps = []
    if key == "water":
        add("同点核值并发布场景", [
            "切换「工程与数据管理员」，进入「数字孪生 → 场景视图配置」。主运行成果已接收时点「保存场景草稿」。",
            "分别选择 08:15 与 08:30，查看北入口读数和栅格。下方点「抽检 6 个坐标」，核对邻格 0.313 m、0.312 m，以及无数据和 0.000 m 两种情况。",
            "选中 08:30，在右侧输入人工读数 0.300 m，再点「核对全部 2 帧」。应提示读数不一致，且「发布场景」保持禁用。",
            "清空人工读数，确认已显示栅格图层，重新点「核对全部 2 帧」。看到通过后点「发布场景」。",
            "其他栅格工程按当前修订核对指定源帧。跨日时轴显示日期与时刻。若提示缺少某一源帧，在「分析任务」检查成果清单和该时次的文件，补齐后回到场景重新核值。切换工程配置修订后，以该修订重新核值。",
        ], "08:15 净水深 0.140 m，实测 0.120 m。08:30 计算 0.310 m，外水位 3.510 m，越过 3.400 m 门槛 0.110 m。",
            [("16-grid-probes", "原栅格六处边界采样"),
             ("16-display-mismatch", "人工读数不一致时发布保持锁定"),
             ("16-scene-verification", "两帧同点读数通过"), ("17-scene-published", "场景版本发布回执"),
             ("17a-overnight-frame-check", "跨日三个已登记源帧的同点核值与发布回执")])
        check = "点选 08:30 核对 0.310 m，再点「播放模拟」。到 09:00 时入口净水深应为 0.650 m，淹没图随时间变化。还可用「地球全景」和「回到沙田」验证视点飞行。"
        final = [("18-cockpit-baseline", "08:30 原始成果渲染"), ("19-cockpit-playback", "播放后 09:00 的淹没范围"),
                 ("19-earth-overview", "从工程视点飞到地球全景")]
        if setup["profile"].get("surveyedFacility"):
            subway_steps = [
                "① 沙田区域。区域时间轴默认定位 08:30。08:15、08:30 是原始栅格，08:35 至 09:00 的六帧按原始栅格的逐格变化率外推。展开对象详情，可在同一时点读取北入口 ENT-01 的净水深与已有水尺记录。",
                "② 进入设施。点画布上的「NS23 行人隧道」，等待镜头定位到大涌桥路。顶部时间轴应切换为「NS23 隧道」，初次进入停在 08:15，三个分区均为干地。用左键旋转、右键平移、滚轮缩放观察测绘模型。继续向后滚动，可沿城门河辨认两岸城区和山脊。关闭「航空影像」图层可查看下方的地球底图。按本章复建的工程重新打开图层时，显示第 2 步登记的 Sentinel-2 影像。",
                "③ 播放隧道。点页首「播放隧道模拟」，或点具体时次。08:15～09:00 每 5 分钟一帧。中部水面按各段湿润边界绘制，右侧为各段模拟最大水深。08:50 西北段 0.376 m、中段 0.160 m、东南段 0.219 m，总积水量 31.79 m³。",
                "④ 检查退水与进度。09:00 自动停止，三段为 0.275、0.105、0.175 m，总量 19.65 m³。点「回到沙田」，区域会停在其上次选择的时点。再次进入 NS23，可接着隧道上次的时点播放。在隧道末帧再次点播放，可从 08:15 重播。若已切换到正射地图或地形，点页首「播放模拟」会回到沙田区域继续播放。",
                "⑤ 对照 08:45。区域与隧道的首个时间按钮在同一左侧位置。进入 NS23 后点 08:45，西北段、中段、东南段的最大水深分别为 0.346、0.192、0.201 m。该帧累计流入 40.9938 m³、排出 10.7456 m³，三段合计存水 30.25 m³。",
                "中段为何较浅。该情景假设雨水从西北和东南两端进入，中段靠相邻区段补水，并设有集中排水。08:45 这一帧已计入此前 6 L/s 的排水能力，随后才按 30 L/s 计算。西北端的汇水面积和径流系数也较大。各段水深取假设横坡底面上方的最大值。",
                "测绘与模拟的区别。NS23 边界和行人线来自公开测绘，采用 HKPD 高程基准。来水、排水和底面横坡属于情景假设，缺少同期隧道水尺和排水运行记录。用 ns23/replay.json 的 assumptions、zones 和 frames 核对各段面积与水量。沙田区域采用 DEMO-Z，08:30 后按两帧原始栅格逐格外推。",
                "旧工程若已有 NS23 模型但提示尚未登记模拟数据，可直接上传新配置包解压目录中的 assets/ns23/replay.json：打开「数据基座 → 文件与数据管理」点「+ 上传项目文件」，系统会自动识别 JSON 类型与版本号，展开「高级选项」将逻辑编号指定为 SHATIN-NS23-REPLAY 后提交，返回设施后点「重试」。",
            ]
            final.extend([("20-ns23", "隧道初始时次 08:15，三段均为干地"),
                          ("20-ns23-context", "从 NS23 拉远，城门河两岸的地形和影像连续覆盖工程边界"),
                          ("20-ns23-0845", "08:45，时间按钮靠左，三个分区的模拟水深与总积水量"),
                          ("20-ns23-peak", "08:50，三段水深与峰值积水量"),
                          ("20-ns23-recession", "09:00，退水后的水面与末帧读数")])
    else:
        add("装配场景并核对图层", [
            "打开「数字孪生 → 场景视图配置」。左侧核对模型图层名称和版本，在右侧成果表点击对象编号，核对高亮、读数和状态。",
            "切换 GIS 正射底图与矢量轮廓开关，核对空间底图随模型显示。",
        ], "场景读取本工程的模型、对象与已核验成果。", [("16-scene-composite", "合模视口、工程图层及构件指标")])
        if key == "bridge":
            check = "C01、C02、C03、C04 的实测裂缝宽度为 0.14、0.05、0.08、0.11 mm。超过 0.10 mm 的 C01 和 C04 显示红色。节点 128 的两帧基准值为 2.00、3.20 mm，复算样本为 1.80、2.80 mm。"
            final = [("18-cockpit-c01", "裂缝测点 C01 高值"), ("18-cockpit-c03", "裂缝测点 C03 正常值")]
        else:
            check = "衷和楼、北楼、图书馆、南楼读数依次为 80.0、92.0、110.0、93.0 kWh/m²。对应填充为绿、蓝、红、蓝。"
            final = [("18-cockpit-spl_088", "衷和楼低能耗强度"), ("18-cockpit-spl_093", "图书馆高能耗强度")]
    add("核验驾驶舱、正射图和地形", [
        "打开「数字孪生 → 综合态势」。确认当前工程，在左侧测点面板选择分类或搜索编号，点击一条记录可定位并高亮。在右侧核对详情，左侧「图层」可切换底图和查看图层设置。",
        check,
        MODEL_SOURCES[key],
        *subway_steps,
        "在三维模型视图展开「图层来源」，核对工程高程基准、模型文件及版本、原始成果时次和单位。沙田切换到 08:30 以后还可核对外推标识。原件摘要可用工程与数据管理员账号在同一面板查看。",
        "点击右上角的视图下拉菜单，分别选择「正射影像」和「地形」，核对实际影像、建筑轮廓和三维高程。若无图层，先回第 2 步核对资料清单和工程坐标。",
    ], "三维模型可操作，正射与地形加载成功，已收成果与所选工程一致。",
        final + [("22-layer-provenance", "本工程图层和成果来源"), ("20-orthophoto", "本工程正射影像和矢量轮廓"), ("21-terrain", "本工程公开地形")])
    if setup.get("workflows", {}).get("offline"):
        spec = setup["workflows"]["offline"]
        transfer = spec["transfer"]
        add("车载离线交接与成果回读", [
            "完成成果接收后，切换到业务运行员，打开「应急协同 → 车载同步」。核对许可范围及服务，点击「签发离线清单」，可下载带资产版本和 SHA-256 的清单。",
            f"核对批次 {code(transfer['batchId'])}，勾选成果文件，点击「提交选传清单」。每出现一项待补文件，点击「选取已登记文件」或选择本地原件，核对字节数与摘要后点「上传待补文件」。",
            f"当批次显示已接收，填入成果编号 {code(transfer['resultManifest']['resultId'])}，点击「查询本机成果」。逐帧核对模拟时间、数值与单位。缺文件时继续在同一批次补传。"
        ], "批次显示已接收，查询表逐行对应所选成果的源帧。", [("23-offline-transfer", "按登记摘要选传后的批次和逐帧回读")])
    if setup.get("workflows", {}).get("blueprint"):
        bp = setup["workflows"]["blueprint"]
        add("预览本工程的蓝图依赖", [
            "以工程与数据管理员进入「系统管理 → 智能体蓝图」，点击「载入本工程草案」。",
            f"核对草案编号 {code(bp['blueprintId'])} 和场景 {code(bp['sceneDraft']['sceneId'])}，点击「预览变更」。沿依赖图从字典、模型、物联读取至孪生组和场景。修改任一输入后重新预览。",
            "遇到待确认项，展开对应节点核对来源。草拟人可预览，正式提交由另一位获得复核权限的人员完成。"
        ], "预览通过并列出当前工程的依赖，草案未提交时可以继续修订。", [("24-blueprint-graph", "本工程蓝图的依赖预检与节点")])
    duty = setup.get("workflows", {}).get("duty")
    if duty:
        add("从入口断面研判到模拟终端回执", [
            f"业务运行员进入「应急协同 → 风险研判」，点「核对入口断面」。核对 {code(duty['triage']['resultId'])} 的两帧原始结果。08:15 净水深 0.140 m，入口外水位 3.340 m；08:30 净水深 0.310 m，入口外水位 3.510 m，超过算例门槛 3.400 m 共 0.110 m。门槛高程和水位须使用同一基准。这两帧与驾驶舱外推帧分开显示。",
            f"进入「应急协同 → 预案与疏散」，点「匹配候选预案」，核对 {code(duty['referencePlans'][0]['planId'])} 的条款和有效期，切换甲、乙两条路线查看覆盖范围。填写人工研判意见，勾选「已核对所选条款和路线限制」，点击「生成模拟草稿」。记下草稿号 {code(duty['publication']['publicationId'])} 和版本。",
            f"独立签发人用自己的账号在「应急协同 → 预警签发」读取同一编号，复核目标 {code(duty['publication']['target'])} 后点「批准此版本」。调度器使用服务凭据分发已批准版本，终端适配端提交送达与实显凭证。",
            f"业务运行员重新读取该版本，展开回执记录并核对证明 {code(duty['displayed']['evidenceRef']['assetId'])} 及其版本。此练习在独立演练沙箱完成，回执来自模拟终端。正式生产环境可核对已发布的场景与成果。",
        ], "状态为「沙箱终端已实显」，时间线同时列出分发、送达与有证明的实显。", [
            ("25-duty-triage", "同一入口两帧源值、断面高程与越槛判断"),
            ("26-duty-draft", "已核对条款和路线并生成的草稿"),
            ("27-duty-receipt", "独立签发后可回读的终端证明"),
        ])
    else:
        add("核对本工程的应急协同范围", [
            "以业务运行员分别打开「应急协同 → 风险研判」「应急协同 → 预案与疏散」和「应急协同 → 预警签发」。本包未声明应急流程，三个页面均应显示当前工程缺少相应配置。",
            "需要开展应急演练时，在工程配置中补充 workflows.duty 的研判成果、取样位置、适用条款、模拟发布目标及回执证明，登记对应资产。再到「时空基座 → 项目管理」，在「工程配置修订」中预检、发布并重开页面。",
        ], "本工程的模型与监测成果可继续在综合态势中核对。", [])
    toc = '<nav class="toc" aria-label="配置步骤"><h2>配置步骤</h2><p><a href="#original-setup">原始工程配置核对</a></p><ol>' + "".join(
        f'<li><a href="#{anchor}">{title}</a></li>' for title, anchor, _ in steps) + "</ol></nav>"
    dag_link = f'<p><a href="index.html#dag-{key}">复制{name}蓝图，查看 DAG 预检与人工复核</a></p>'
    body = '<div class="guide-layout">' + toc + '<div>' + download(name, download_item, key, offline) + original_setup(key, download_item["projectId"], setup) + "".join(s[2] for s in steps) + dag_link + "</div></div>"
    return shell(name, key, "从空白工程开始逐步配置。截图来自实际浏览器回测，截图中的测试编号可换成自己的工程编号。", body)


def index(inventory, packages, offline=False):
    previews = "".join(f'<article class="step"><a href="{path}"><img src="images/rebuild-{key}-{image}.png" alt="{name}驾驶舱实测"></a>'
                       f'<h2>{name}</h2><p>{summary}</p><p><a href="{path}">打开完整步骤</a></p></article>'
                       for key, (path, name, summary, image) in CASES.items())
    login = "https://is3.ontobase.ai/login" if offline else "/login"
    workflows = """<section class="step" id="production-workflows">
<h2>工作台操作指南</h2>
<ul>
<li><a href="功能与列表操作.html#foundation-project">时空基座</a></li>
<li><a href="功能与列表操作.html#foundation-data">数据基座</a></li>
<li><a href="功能与列表操作.html#foundation-iot">物联基座</a></li>
<li><a href="功能与列表操作.html#foundation-analysis">分析基座</a></li>
<li><a href="功能与列表操作.html#foundation-scene">数字孪生</a></li>
<li><a href="功能与列表操作.html#foundation-duty">应急协同</a></li>
<li><a href="功能与列表操作.html#foundation-ops">系统管理</a></li>
</ul></section>"""
    start = f"""<section class="step"><h2>开始前</h2>
<p>用已开通的个人账号登录 <a href="{login}">iS3 工作台</a>，在顶部选工程和已授予的岗位。复建案例使用「工程与数据管理员」岗位，每个案例建一个工程。查看已有工程时，打开对应案例的「打开原始工程并核对配置」。沙田主备水尺历史数据按<a href="01-香港沙田防洪.html#water-history-import">公网 CSV 补录步骤</a>入库。</p>
<p>建工程、管理台账、登记产品、试采激活、报文上报和时序回读见<a href="功能与列表操作.html#workspace-roles">岗位职责与交接</a>。</p>
<section class="step" id="zero-json-quickstart"><h2>真实新建项目快速上手（零 JSON 主路径）</h2>
<p>沙田防洪案例在 153 实测从空白工程完成，<strong>用户上传的 JSON 文件数为 0</strong>。以下是工作台的常用配置入口。</p>
<ol>
<li><strong>建项目与获取底图</strong>：在「时空基座 → 项目管理」新建并切换工程，系统会按工程经纬度预填范围。在「在线获取真实地形与卫星影像」卡片勾选资料，点击「拉取并登记为本工程受控资产」。工程自有的裸地高程和高精度正射可在「数据基座 → 文件与数据管理」登记。</li>
<li><strong>逐个上传三维模型</strong>：在「时空基座 → 底图与模型」点击「+ 上传三维模型 / 3D Tiles」，直接上传单个 <code>.glb / .gltf / .fbx</code> 或 3D Tiles 目录（倾斜摄影 OSGB ZIP 可在同页一键转换为 3D Tiles），编号、版本与格式均自动识别。</li>
<li><strong>建台账与接物联</strong>：在「数据基座 → 工程对象」直接新增对象或导入 Excel/CSV 台账；依次在「物联基座 → 物联产品」「物联基座 → 设备管理」「物联基座 → 测点绑定」「物联基座 → 物联任务」按向导配置设备与实时采集。</li>
<li><strong>装配场景与配置外部资源</strong>：依次在「数字孪生 → 孪生体配置」「数字孪生 → 场景视图配置」「数字孪生 → 综合态势」装配并发布场景；外部数据源（CDSE / 天地图）与五大 AI 模型（OpenAI / Gemini / DeepSeek / Qwen / Cloudflare）均在「系统管理」独立菜单可视化配置。详见<a href="功能与列表操作.html#v22-unified-upload-and-settings">统一文件上传、在线 GIS、OSGB 转换与外部数据源 / 五大 AI 配置</a>。</li>
</ol>
<p>按<a href="功能与列表操作.html#project-workflow">业务台账和三维发布步骤</a>可核对字段、配准值和发布后的场景。复建沙田按<a href="01-香港沙田防洪.html#step-02">准备表格和原始资料</a>，通过表单、CSV 和原生资料完成地理、物联、分析及设施复演。</p></section></section>"""
    return shell("正式版操作手册", "", "新建工程、管理权限和数据、发布三维场景，并按岗位完成监测、分析与应急协同。",
                 workflows + '<div class="guide-preview-grid">' + previews + "</div>" + start
                 + "".join(download(CASES[key][1], shatin_input_item() if key == "water" else item, key, offline)
                           for key, item in inventory.items())
                 + '<p><a href="#portable-configuration">第四业务练习 · 泵站双指标与跨日回放</a></p>'
                 + dag_chapter(CASES, packages, inventory) + portability_chapter(figure, offline))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--packages", type=Path, required=True)
    parser.add_argument("--screenshots", type=Path, help="从完整三案例回测更新配图；省略时使用已收录配图")
    parser.add_argument("--registration-screenshots", type=Path, help="从四案例登记与发布专项回测更新配图")
    parser.add_argument("--dag-screenshots", type=Path, help="蓝图浏览器回测证据目录")
    parser.add_argument("--offline", type=Path, required=True)
    args = parser.parse_args()
    inventory = json.loads((args.packages / "downloads.json").read_text())
    pages = {CASES[key][0]: case_page(key, args.packages, item) for key, item in inventory.items()}
    pages["index.html"] = index(inventory, args.packages)
    if args.screenshots:
        results = json.loads((args.screenshots / "results.json").read_text())
        if not set(CASES).issubset({row["key"] for row in results if row["status"] == "passed"}):
            raise ValueError("须先完成三个新工程的浏览器回测")
        for key in [*CASES, "pump"]:
            for image in (args.screenshots / key).glob("[0-9]*.png"):
                shutil.copy2(image, HELP / "images" / f"rebuild-{key}-{image.name}")
    if args.registration_screenshots:
        directory = args.registration_screenshots
        results = json.loads((directory / "registration-results.json").read_text())
        passed = {row["key"] for row in results if row["status"] == "passed" and row.get("revision") == "1"}
        if not {*CASES, "pump"} <= passed:
            raise ValueError("缺少四个空白工程的配置发布记录")
        for key in [*CASES, "pump"]:
            for name in ("01-created", "02-staged", "02-preflight", "03-active"):
                shutil.copy2(directory / key / f"{name}.png", HELP / "images" / f"rebuild-{key}-{name}.png")
    if args.dag_screenshots:
        for shot in ("water-preview", "bridge-preview", "energy-preview", "water-committed", "water-blocked"):
            name = f"dag-{shot}.png"
            shutil.copy2(args.dag_screenshots / name, HELP / "images" / name)
    for name, html in pages.items():
        for image in re.findall(r'<img\b[^>]*\bsrc="(images/[^"]+)"', html):
            if not (HELP / image).is_file():
                raise ValueError(f"{name} 缺少配图 {image}")
        (HELP / name).write_text(html, encoding="utf-8")
    for path in (HELP / "images").glob("*.png"):
        if path.stat().st_mode & 0o777 != 0o644:
            path.chmod(0o644)
    shutil.copytree(HELP, args.offline, dirs_exist_ok=True)
    # 复用旧版输出目录时，清除本轮从手册下架的运维附件。
    for retired in ("构建摘要.txt", "解压部署复验.txt"):
        (args.offline / "evidence" / retired).unlink(missing_ok=True)
    (args.offline / "packages").mkdir(exist_ok=True)
    water = shatin_input_item()
    shutil.copy2(ROOT / "samples/files" / water["file"], args.offline / "packages" / water["filename"])
    for key, item in inventory.items():
        if key != "water":
            shutil.copy2(args.packages / item["filename"], args.offline / "packages" / item["filename"])
    import runpy
    pump_name = "is3-pump-configuration.zip"
    build_pump = runpy.run_path(str(Path(__file__).with_name("build-pump-guide.py")))["build"]
    (args.offline / "packages" / pump_name).write_bytes(build_pump())
    for key, item in inventory.items():
        (args.offline / CASES[key][0]).write_text(case_page(key, args.packages, item, offline=True), encoding="utf-8")
    (args.offline / "index.html").write_text(index(inventory, args.packages, offline=True), encoding="utf-8")
    print("已生成三章、综合索引和离线版第四业务资料包。")


if __name__ == "__main__":
    main()

