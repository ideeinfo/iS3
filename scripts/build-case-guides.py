#!/usr/bin/env python3
"""用实际回测图和数据包清单生成在线、离线配置手册。"""
import argparse
from html import escape
import json
from pathlib import Path
import re
import shutil
from case_guide_dag import dag_chapter, screenshot
from case_guide_portability import portability_chapter

ROOT = Path(__file__).resolve().parents[1]
HELP = ROOT / "services/is3-web/public/help"
CASES = {
    "water": ("01-香港沙田防洪.html", "香港沙田防洪", "从区域底图与台账到北入口和 NS23", "full-ns23"),
    "bridge": ("02-城市桥梁监测.html", "城市桥梁监测", "桥梁合模、裂缝和节点位移", "crack"),
    "energy": ("03-四平路建筑能耗.html", "四平路建筑能耗", "四栋建筑、电表和单位面积能耗", "intensity"),
}
PACKAGE_CONTENT = {
    "water": "台账、水深时次、主备水尺试采与公网补录 CSV、5 米测绘 DTM、正射、三维模型及 NS23 复演表",
    "bridge": "桥梁台账、四点试采及历史表、裂缝读数、节点映射、两期位移、装配模型和两份原始 FBX",
    "energy": "建筑台账、四表试采及历史表、建筑年电量、楼层分表、区间用电量、装配模型和建筑原件",
}


def code(value):
    return f"<code>{escape(str(value))}</code>"


def figure(key, image, caption):
    if key == "pump" and image.startswith(("13", "18", "26-", "27-")):
        caption += "（以往实测图，菜单位置以本节文字为准）"
    return screenshot(f"rebuild-{key}-{image}", caption)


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
<div><a href="index.html#blueprint-dag">智能体蓝图怎么用</a> <a href="功能与列表操作.html">功能与列表操作</a> <button type="button" data-help-theme>深色</button></div>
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


def input_item(key):
    project = {"water": "PRJ-SHATIN", "bridge": "PRJ-BRIDGE", "energy": "PRJ-SIPING"}[key]
    catalog = json.loads((ROOT / "samples/project-assets.json").read_text(encoding="utf-8"))
    asset = next(item for item in reversed(catalog[project]["scopedAssets"])
                 if item["assetId"] == f"CASE-GUIDE-{key.upper()}-INPUTS")
    return dict(asset, projectId=project, filename=f"is3-{key}-inputs-configuration.zip")


def shatin_workbench_page(offline):
    steps = [
        ("step-01", "创建空白工程", [
            "以「工程与数据管理员」打开「时空基座 → 项目管理」，点「+ 新建工程项目」。"
            "使用未占用的工程编号和名称，业务标签填 <code>water</code>。保存后切换到新工程，记下根区域编号。点「查看岗位与业务模板」，选「香港沙田防洪」。初始成员仅有创建者，请在「系统管理 → 用户与权限」中的「工程岗位矩阵」确认本工程的工程与数据管理员、物联接入工程师、业务运行员和只读巡检员。",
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
            "在「时空基座 → 项目管理」找到「在线获取真实地形与卫星影像（Copernicus）」，中心经纬度只会预填范围。核对下列四至，勾选地形和卫星影像，"
            "点「检索候选数据」及「拉取并登记为本工程受控资产」。首次保存的资产版本为 1。",
            table(("西", "南", "东", "北"), [
                tuple(code(value) for value in ("114.1819670989", "22.3728456255", "114.2014381706", "22.3909536166")),
            ]),
            "文件库应出现 <code>COPERNICUS-DEM</code> 与 <code>SENTINEL2-RGB</code>。"
            "本次 GLO-30 地形为 71 × 66 格，使用 EGM2008。Sentinel-2 区域卫星影像为 512 × 512 像素，不能替代 1080 × 1080 的本地正射。若仅一层失败，保留已有版本，只勾选失败层重试。沙田局部测绘地形使用 HKPD。",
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
            "在「历史数据补录」核对设备、通道和换算单位，点「选择 CSV / Excel」，直接选择资料包里的 <code>PT-01历史补录.csv</code>。"
            "点「预检」，确认有效 1 条、缺测 1 条、重复 0 条，再点「确认补录」。"
            "切换测点为备尺 <code>PT-02</code>，同样补录 <code>PT-02历史补录.csv</code>，应为有效 2 条。预检不会写入，确认后每尺入库 2 条。再次预检每份应识别 2 条重复。",
            "也可点「CSV 模板」或「Excel 模板」，按当前通道填写 <code>sampledAt,deviceId,channel,seq,depth_mm</code>。时间带时区，如 <code>2026-11-16T08:15:00+08:00</code>。末列填毫米数，120 换算为 0.120 m，空白表示缺测，0 为有效零值。每份最多 1,000 行、1 MiB。"
            "试采用的两份六列报文用于上一节的通道激活。",
            "留在「时序数据」，把起止时间设为北京时间 2026-11-16 08:10 至 08:35，聚合粒度选「原始观测」。"
            "分别选择 <code>PT-01</code> 和 <code>PT-02</code>，点击「读取数据」，核对各 2 条。"
            "也可由同工程只读巡检员查询。场景发布后，按<a href=\"#step-13\">驾驶舱回读步骤</a>核对两个测点。",
            table(("测点 / 通道", "08:15", "08:30"), [
                ("主尺 PT-01 / GAUGE-A / h", "0.120 m", "缺测"), ("备尺 PT-02 / GAUGE-B / h", "0.100 m", "0.130 m"),
            ]),
        ], [("history", "备用水尺的两条历史观测回读")]),
        ("step-05", "填写防洪、地理及设施表单", [
            "切回工程与数据管理员，打开「时空基座 → 项目管理」，在「防洪工程配置」点「展开配置」。",
            table(("表单项", "沙田填写值"), [
                ("分析区域 / 核值对象 / 观测测点", code("AREA-01 / ENT-01 / PT-01")),
                ("场景模型", code("北入口.glb · v1")),
                ("局部东、北坐标 (m)", code("270 / -295")),
                ("地坪 / 入口槛 / 深水阈值 (m)", code("3.20 / 3.40 / 0.30")),
                ("显示时区", code("Asia/Shanghai")),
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
            "先核对 08:15 的 0.140 m、08:30 的 0.310 m，再点「核对全部 2 帧」。若第二帧误填 0.300 m 会被拦截，改回 0.310 m 重新核对。核值通过后点「发布场景」，确认出现「场景已发布」。",
            table(("时间", "模拟净水深", "主尺", "水深 > 0", "水深 ≥ 0.30 m"), [
                ("08:15", "0.140 m", "0.120 m", "641,550 m²", "350 m²"),
                ("08:30", "0.310 m", "缺测", "926,400 m²", "61,675 m²"),
            ]),
        ], [("full-published", "两帧同点核值及场景发布")]),
        ("step-13", "在综合态势核对区域和 NS23", [
            "确认场景已发布，登录账号在当前工程已获授「只读巡检员」。同一账号兼有该岗位时，可以保留当前的「工程与数据管理员」岗位。"
            "岗位由有授权权限的管理员在「系统管理 → 用户与权限」的「工程岗位矩阵」中分配。",
            "进入「数字孪生 → 综合态势」，在时次条依次选择 08:15 和 08:30。"
            "在视口左侧「测点」先选 <code>PT-01</code>，再选 <code>PT-02</code>，从右侧对象详情的「实测记录」回读。"
            "北入口模拟值为 0.140 m 和 0.310 m。主尺为 0.120 m 和「缺测」，备尺为 0.100 m 和 0.130 m。只授工程管理员岗位时，驾驶舱读取会返回 403。",
            "切换到图层面板，分别开关航空影像、公开地形和 715 栋周边建筑。核对北入口两帧模拟水深与场景装配一致。"
            "区域 09:00 的 0.650 m 为外推值。",
            "点视点按钮「NS23 · 大涌桥路行人隧道」进入设施模型。沿独立时次条切换 10 个时次，核对以下三个代表时次。"
            "设施积水为资料包提供的独立情景模拟，主备水尺的观测留在北入口。08:50 西北、中段和东南段依次为 0.3762、0.1604、0.2187 m。累计进水 51.5350 m³ 减去排水 19.7456 m³，存水 31.7894 m³。",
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
    return chapter("water", "从空白工程拉取在线底图，导入测绘与观测资料，发布北入口防洪场景并回放 NS23。", steps, offline)


def chapter(key, intro, steps, offline):
    item = input_item(key)
    name = CASES[key][1]
    links = '<nav class="toc" aria-label="配置步骤"><strong>配置步骤</strong><ol>' + "".join(
        f'<li><a href="#{anchor}">{title}</a></li>' for anchor, title, _, _ in steps
    ) + '</ol></nav>'
    sections = []
    for anchor, title, instructions, photos in steps:
        items = "".join(text if text.startswith('<div class="table-wrap">') else f"<p>{text}</p>"
                        for text in instructions)
        pictures = "".join(figure(key, image, caption) for image, caption in photos)
        sections.append(f'<section class="step" id="{anchor}"><h2>{title}</h2>{items}{pictures}</section>')
    reference = ('<section class="step" id="original-setup"><h2>原示范工程</h2>'
                 f'<p>切换至 {code(item["projectId"])} 查看原案例。演练请另建工程，按上方步骤配置。</p></section>')
    body = ('<div class="guide-layout">' + links + '<div>'
            + download(name, item, key, offline) + "".join(sections) + reference + '</div></div>')
    return shell(name, key, intro, body)


def case_page(key, offline=False):
    if key == "water":
        return shatin_workbench_page(offline)
    bridge = key == "bridge"
    name = CASES[key][1]
    prefix = key.upper()
    point_ids = ["C01", "C02", "C03", "C04"] if bridge else [
        "METER-SPL_" + number for number in ("088", "092", "093", "094")]
    channel, field, unit, target, scale = (("crack", "crack_mm", "mm", "mm", "1") if bridge else
                                           ("electricity", "electricity_wh", "Wh", "kWh", "0.001"))
    run, metric = ("BRIDGE-CRACK", "CRACK-OBS") if bridge else ("CAMPUS-ENERGY", "CAMPUS-INTENSITY")
    registry = "桥梁台账.csv" if bridge else "建筑台账.csv"
    period = "11 月 16 日 07:50 至 08:35" if bridge else "11 月 15 日 23:40 至 16 日 00:35"
    inputs = [
        ("裂缝测点与读数", "裂缝读数.csv"), ("节点映射", "节点映射.csv"), ("两期位移成果", "两期位移.csv"),
        ("装配模型", "桥梁装配.glb"), ("结构原模型", "桥梁结构.fbx"), ("测点模型", "裂缝测点.fbx"),
    ] if bridge else [
        ("建筑面积与年电量", "建筑年电量.csv"), ("楼层与分表", "楼层分表.csv"), ("区间用电量", "分表区间电量.csv"),
        ("装配模型", "建筑装配.glb"), ("结构原模型", "建筑原件.fbx"),
    ]
    steps = []

    def step(title, *paragraphs, photos=()):
        steps.append((f"step-{len(steps)+1:02}", title, paragraphs, photos))

    step("创建独立的空白工程",
         f"解压资料包。用「工程与数据管理员」进入「时空基座 → 项目管理」，点「+ 新建工程项目」。填写独立的编号和名称，业务标签填 {code(key)}。",
         table(("经度", "纬度", "局部坐标系", "高程基准"),
               [("121.5", "31.28", "ENU", "LOCAL-Z") if bridge else ("121.49563", "31.285377", "ENU", "LOCAL-Z")]),
         ("桥梁中心为教学坐标，不能用于现场测量。" if bridge else "本章使用四平路建筑案例的局部坐标。") +
         f"保存并切换到新工程。展开「查看岗位与业务模板」，每次进入确认工程类型选「{name}」。初始成员仅有创建者。请有权限的管理员在"
         "「系统管理 → 用户与权限」中的「工程岗位矩阵」核对工程与数据管理员、物联接入工程师、业务运行员和只读巡检员。按步骤在顶栏切换岗位。")
    step("导入对象层级",
         f"打开 {code(registry)}，将 {code('AREA-NEW-PROJECT')} 改成新工程对象树显示的根区域编号，通常为 AREA- 加实际工程编号。保存为 UTF-8 CSV。",
         "在「数据基座 → 工程对象」点「批量导入台账」，选表、预览，核对上级后勾选全部并提交。",
         "应新增 6 行。区域 BRG-01 下设中跨梁段 SPAN-01，梁段下有 C01 至 C04 四个测点。" if bridge else
         "应新增 13 行。区域 AREA-SPL 下有四栋建筑，每栋建筑下各有一个练习楼层和一个分表测点。核对 SPL_088 → L1-SPL_088 → METER-SPL_088 等四组关系。")
    step("发布对象和感知字典",
         "在「数据基座 → 项目数据字典」点「新建字典」，按下表添加字段，版本均为 1，分别校验并发布。",
         table(("字典编码", "类型", "字段编码 / 名称 / 数据类型 / 用途 / 单位"), [
             (code(f"guide_{key}_objects"), "通用", "objectId / 对象编号 / string / attr<br>name / 对象名称 / string / attr"),
             (code(f"guide_{key}_observations"), "时序", "deviceCode / 设备编号 / string / ts_identity<br>"
              f"sampledAt / 采集时间 / timestamp / ts_time<br>{field} / 监测量原值 / double / ts_field / {unit}"),
         ]))
    step("登记换算模板和物联产品",
         f"切换「物联接入工程师」，在「物联基座 → 物联产品」中的「换算模板」发布 {code(f'GUIDE-{prefix}-CONVERT')} v1。字段 {code(field)}，"
         f"源单位 {unit}，目标单位 {target}，系数 {scale}，偏置 0。",
         f"切到「网关监听」，产品编码 {code(f'GUIDE-{prefix}-DEVICE')} v1，名称填「{name}试采设备」，"
         f"主题填 {code(f'is3/guide/{key}')}。选择感知字典 {code(f'guide_{key}_observations')} v1 和刚发布的换算模板。")
    step("按测点配对试采表和历史表",
         "在「物联基座 → 物联任务」点「新增试采与报文导入」。试采表有六列，末两列分别为字段名和原值。历史表留到通道激活后使用。",
         table(("测点", "设备 / 通道", "试采文件", "历史文件"), [
             (code(point), code(("GAUGE-" + point if bridge else point.replace("METER-", "POWER-")) + " / " + channel),
              code(point + "-试采.csv"), code(point + "-历史.csv")) for point in point_ids]))
    step("逐个试采并激活四个通道",
         "逐份选择试采表，选中已登记的产品和对应测点，点「1. 执行试采预览」。核对设备、通道和换算值后点「2. 激活通道绑定」。每个测点重复一次。",
         "C01 试采首值为 0.15 mm。08:30 裂缝读数来自原案例，前七个时次为频谱练习合成序列。" if bridge else
         "衷和楼试采首值 423390 Wh 换算为 423.39 kWh。楼层及分表关系用于练习。区间首值由原案例试采值换算，其余为跨日核验合成数据。")
    step("补录历史并回读原始观测",
         "用「工程与数据管理员」或「物联接入工程师」打开「物联基座 → 数据查看」中的「时序数据」。逐个选测点，在「历史数据补录」核对设备和通道。"
         "点「选择 CSV / Excel」选该测点的历史文件，也可先下载「CSV 模板」或「Excel 模板」再填表。",
         f"五列为 {code('sampledAt,deviceId,channel,seq,' + field)}。采集时间保留时区，如 {code('2026-11-16T08:15:00+08:00')}。"
         f"序号按通道填写，末列直接填 {unit} 数值，空白表示缺测，0 有效。每份最多 1,000 行、1 MiB。",
         f"点「预检」，确认无冲突和其他错误后点「确认补录」。预检不写入，再预检同一文件应识别 {8 if bridge else 4} 条重复。"
         f"时区用 Asia/Shanghai，查询 2026 年 {period}，选「原始观测」，点「读取数据」。",
         "每点 8 条，每 5 分钟 1 条。核对 08:30 四个值与本章末表一致。" if bridge else
         "每表 4 条，每 15 分钟 1 条。衷和楼 00:15 缺测，北楼 00:30 为有效的 0 kWh。切换测点后核对设备编号与数值。")
    step("在项目管理选择业务表和模型",
         f"切回「工程与数据管理员」。进入「时空基座 → 项目管理」中的「查看岗位与业务模板」，选「{name}」。按下表选择文件。"
         "前三项可下载 CSV 模板，或使用 Excel 首个工作表，每张表不超过 2 MiB。",
         table(("表单项", "选择文件"), [(label, code(file)) for label, file in inputs]))
    step("预检并发布工程配置",
         "点「预检」。只有尚未发布配置、未归档且未受保护的工程可首次发布。",
         "确认 SPAN-01 的节点 128 对应显示节点 1，东、北、上坐标为 300、−310、6 m，向下为正。"
         "缺 C04 会阻止发布。若看到 1.8 / 2.8 → 2 / 3.2，检查两期标签是否互换。正确顺序为 base 2 / 3.2 → recompute 1.8 / 2.8 mm。" if bridge else
         "核对四栋楼 2021 至 2023 年共 12 行面积和年电量。分表按上海自然日分别汇总，缺测不计入有效条数，合法零值计入。按日查询时，用均值乘有效条数可复算区间合计。",
         *([] if bridge else [table(("分表编号尾数", "11 月 15 日合计 (kWh)", "11 月 16 日合计 (kWh)"),
                                    [("088", "423.39", "850.78"), ("092", "220.25", "443.50"),
                                     ("093", "276.75", "836.25"), ("094", "224.73", "680.19")])]),
         f"核对无误后点「发布工程配置」，等待出现「工程配置已发布」，在工程配置修订核对 {code(key + '.1')}。"
         "系统登记原件并生成工程配置和成果清单。大模型会分片上传，中断后在同一浏览器标签页重新选择相同文件并预检，再次提交。",
         photos=[("inputs", "业务表、模型与预检结果")])
    step("提交分析并接收成果",
         f"切换「业务运行员」，进入「分析基座 → 分析任务」。在运行树选 {code(run)}，点「提交当前运行」。"
         f"等待计算成功，点「接收并核验成果」，核对成果编号 {code(metric)}。")
    if bridge:
        step("核对节点方向、原始与派生位移和频谱",
             "以业务运行员打开「分析基座 → 桥梁位移分析」，核对节点 128，执行派生复演。分别播放 BRIDGE-FEM 和 BRIDGE-FEM-2，核对原始快照仍保留。",
             table(("时间", "原始位移 (mm)", "派生位移 (mm)"), [("08:15", "2.00", "1.80"), ("08:30", "3.20", "2.80")]),
             "切换只读巡检员，到「物联基座 → 数据查看」中的「频谱诊断」。选 2026 年 11 月 16 日 07:55 至 08:30（UTC+8），"
             "刷新后查看去均值频谱。八点序列主峰约 0.000833 Hz，幅值 0.01 mm，对应 20 分钟周期。",
             photos=[("node", "节点 128 两期原始位移与只读快照，派生复演需切到业务运行员")])
    else:
        step("复算建筑年度强度",
             "用最新年度的年用电量（kWh）除以同一建筑同一年的面积（m²），逐栋与 CAMPUS-INTENSITY 核对。"
             "区间分表和年度统计的时间范围、数据来源不同。请将分表留在时序查询中单独核对，避免重复累计。")
    step("发布装配模型并建立孪生组",
         f"切回「工程与数据管理员」。在「时空基座 → 底图与模型」选以 {code('MODEL-BRIDGE-' if bridge else 'MODEL-CAMPUS-')} "
         f"开头的装配模型原件 v1、内置引擎和 glTF 格式。在高级选项填模型编号 {code(prefix + '-NORMALIZED')}，提交作业并等待发布。",
         f"在「数字孪生 → 孪生体配置」新建分组 {code('GUIDE-' + prefix + '-TWINS')}，名称填「{name}孪生组」，模板填 {code('GUIDE-' + prefix + '-TWIN')}。"
         f"选刚发布的模型 v1，主表选 {code('guide_' + key + '_objects')} v1，感知子表填 {code('guide_' + key + '_observations')}，分析成果填 {code(metric)}。",
         "类别选「构件」，核对 SPAN-01 共一个实例。" if bridge else "类别选「设施」，核对四栋建筑共四个实例。")
    step("核对合模与驾驶舱",
         "在「数字孪生 → 场景视图配置」检查模型和已接收的指标。场景使用已发布的工程配置。切换到「只读巡检员」，"
         "打开「数字孪生 → 综合态势」，旋转模型、开关图层，依次选择对象，核对下表。",
         table(("测点", "08:30 实测 (mm)", "裂缝成果 (mm)"),
               [("C01", "0.14", "0.14"), ("C02", "0.05", "0.05"), ("C03", "0.08", "0.08"), ("C04", "0.11", "0.11")])
         if bridge else table(("建筑", "编号", "2023 年强度 (kWh/m²)"),
                              [("衷和楼", "SPL_088", "80"), ("北楼", "SPL_092", "92"), ("图书馆", "SPL_093", "110"), ("南楼", "SPL_094", "93")]),
         photos=[("crack", "中跨梁段 C01 的裂缝与测点读数") if bridge else ("intensity", "图书馆的年度能耗强度")])
    return chapter(key, CASES[key][2] + "。使用业务表和模型从空白工程复建，全程无需填写或上传 JSON。", steps, offline)



def index(inventory, offline=False):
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
<p>用已开通的个人账号登录 <a href="{login}">iS3 工作台</a>，在顶部选工程和已授予的岗位。每个案例各建一个工程。在「时空基座 → 项目管理」点「查看岗位与业务模板」，选工程类型，按提示切换岗位或申请授权。先在对应示范工程下载资料包，解压后切回自己的工程。</p>
<p>建工程、管理台账、登记产品、试采激活、报文上报和时序回读见<a href="功能与列表操作.html#workspace-roles">岗位职责与交接</a>。</p>
<section class="step" id="zero-json-quickstart"><h2>真实新建项目快速上手（零 JSON 主路径）</h2>
<p>沙田、桥梁和四平路均已从空白工程完成公网复建，<strong>用户上传的 JSON 文件数为 0</strong>。使用表单、CSV 或 Excel 和原始测绘与模型文件，工程配置和成果清单由工作台生成。想先看场景配置方案，可直接<a href="#blueprint-dag">跟着沙田试用蓝图</a>。泵站是单独的进阶练习。</p>
<ol>
<li><strong>建项目与获取底图</strong>：在「时空基座 → 项目管理」新建并切换工程，系统会按工程经纬度预填范围。在「在线获取真实地形与卫星影像」卡片勾选资料，点击「拉取并登记为本工程受控资产」。工程自有的裸地高程和高精度正射可在「数据基座 → 文件与数据管理」登记。</li>
<li><strong>逐个上传三维模型</strong>：在「时空基座 → 底图与模型」点击「+ 上传三维模型 / 3D Tiles」，直接上传单个 <code>.glb / .gltf / .fbx</code> 或 3D Tiles 目录（倾斜摄影 OSGB ZIP 可在同页一键转换为 3D Tiles），编号、版本与格式均自动识别。</li>
<li><strong>建台账与接物联</strong>：在「数据基座 → 工程对象」直接新增对象或导入 Excel/CSV 台账；依次在「物联基座 → 物联产品」「物联基座 → 设备管理」「物联基座 → 测点绑定」「物联基座 → 物联任务」按向导配置设备与实时采集。</li>
<li><strong>装配场景与配置外部资源</strong>：在「数字孪生 → 孪生体配置」关联模型和对象，在「场景视图配置」核对图层，在「综合态势」查看。沙田可单独发布场景，桥梁和四平示范工程直接展示组合模型。外部数据源（CDSE / 天地图）与五大 AI 模型（OpenAI / Gemini / DeepSeek / Qwen / Cloudflare）均在「系统管理」独立菜单可视化配置。详见<a href="功能与列表操作.html#v22-unified-upload-and-settings">统一文件上传、在线 GIS、OSGB 转换与外部数据源 / 五大 AI 配置</a>。</li>
</ol>
<p>按<a href="功能与列表操作.html#project-workflow">业务台账和三维发布步骤</a>可核对字段、配准值和发布后的场景。复建沙田按<a href="01-香港沙田防洪.html#step-02">准备表格和原始资料</a>，通过表单、CSV 和原生资料完成地理、物联、分析及设施复演。</p></section></section>"""
    return shell("正式版操作手册", "", "新建工程、管理权限和数据、发布三维场景，并按岗位完成监测、分析与应急协同。",
                 workflows + '<div class="guide-preview-grid">' + previews + "</div>" + start
                 + "".join(download(CASES[key][1], input_item(key), key, offline)
                           for key in inventory)
                 + '<p><a href="#portable-configuration">第四业务练习 · 泵站双指标与跨日回放</a></p>'
                 + dag_chapter() + portability_chapter(figure, offline))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--packages", type=Path, required=True)
    parser.add_argument("--screenshots", type=Path, help="从完整三案例回测更新配图；省略时使用已收录配图")
    parser.add_argument("--registration-screenshots", type=Path, help="从四案例登记与发布专项回测更新配图")
    parser.add_argument("--dag-screenshots", type=Path, help="蓝图浏览器回测证据目录")
    parser.add_argument("--offline", type=Path, required=True)
    args = parser.parse_args()
    inventory = json.loads((args.packages / "downloads.json").read_text())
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
        for shot in ("shatin-form", "shatin-preview", "bridge", "review"):
            name = f"blueprint-{shot}.png"
            shutil.copy2(args.dag_screenshots / name, HELP / "images" / name)
    pages = {CASES[key][0]: case_page(key) for key in inventory}
    pages["index.html"] = index(inventory)
    for name, html in pages.items():
        for image in re.findall(r'<img\b[^>]*\bsrc="(images/[^"]+)"', html):
            if not (HELP / image).is_file():
                raise ValueError(f"{name} 缺少配图 {image}")
        (HELP / name).write_text(html, encoding="utf-8")
    for path in (HELP / "images").glob("*.png"):
        if path.stat().st_mode & 0o777 != 0o644:
            path.chmod(0o644)
    # 旧版非引用截图不随离线手册分发，避免混入过时的空白页。
    used = {Path(name).name for page in HELP.glob("*.html")
            for name in re.findall(r'<img\b[^>]*\bsrc="(images/[^"]+)"', page.read_text(encoding="utf-8"))}

    def skip_unused(directory, names):
        if Path(directory) == HELP / "images":
            return set(names) - used
        return set()

    shutil.copytree(HELP, args.offline, dirs_exist_ok=True, ignore=skip_unused)
    # 复用旧版输出目录时，清除本轮从手册下架的运维附件。
    for retired in ("构建摘要.txt", "解压部署复验.txt"):
        (args.offline / "evidence" / retired).unlink(missing_ok=True)
    (args.offline / "packages").mkdir(exist_ok=True)
    for key in inventory:
        item = input_item(key)
        shutil.copy2(ROOT / "samples/files" / item["file"], args.offline / "packages" / item["filename"])
    import runpy
    pump_name = "is3-pump-configuration.zip"
    build_pump = runpy.run_path(str(Path(__file__).with_name("build-pump-guide.py")))["build"]
    (args.offline / "packages" / pump_name).write_bytes(build_pump())
    for key in inventory:
        (args.offline / CASES[key][0]).write_text(case_page(key, offline=True), encoding="utf-8")
    (args.offline / "index.html").write_text(index(inventory, offline=True), encoding="utf-8")
    print("已生成三章、综合索引和离线版第四业务资料包。")


if __name__ == "__main__":
    main()

