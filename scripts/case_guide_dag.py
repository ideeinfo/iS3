"""从同一份案例包构建手册中的蓝图，供读者复制并在新工程复验。"""
from html import escape
import io
import json
import zipfile


def blueprint(key, package):
    with zipfile.ZipFile(package) as files:
        project = json.loads(files.read("01-project.json"))
        dictionary = json.loads(files.read("03-dictionary-main.json"))
        product = json.loads(files.read("06-product.json"))
        with zipfile.ZipFile(io.BytesIO(files.read("02-assets.zip"))) as assets:
            setup = json.loads(assets.read("project-setup.json"))
            manifest_file = {"water": "WATER-BASE", "bridge": "BRIDGE-FEM", "energy": "CAMPUS-ENERGY"}[key]
            manifest = json.loads(assets.read(f"manifest-{manifest_file}.json"))
    prefix = "DAG-" + key.upper() + "-01"
    twin = setup["twin"]
    points = setup["iot"]["points"]
    model_asset = {"assetId": setup["profile"]["registration"]["primaryAssetId"], "version": "1"}
    focus = {"water": "ENT-01", "bridge": "SPAN-01", "energy": "SPL_093"}[key]
    point = {"water": "PT-01", "bridge": "C01", "energy": "METER-SPL_093"}[key]
    objects = [focus, manifest["objectId"]]
    if key == "energy":
        objects.extend(p["objectId"] for p in points.values())
    layers = [{"layerId": "model", "mode": "originalModel", "asset": model_asset},
              {"layerId": "observations", "mode": "pointSeries", "pointId": point}]
    if key in ("water", "bridge"):
        layers.append({"layerId": "result", "mode": "groundRaster" if key == "water" else "nodeValues",
                       "resultId": manifest["resultId"], "gridVersion": manifest["gridVersion"]})
    return {
        "blueprintId": prefix, "version": "1", "intentSummary": project["name"] + "蓝图依赖核对",
        "mcpSources": ["is3_config_mcp"], "dictionaries": [dictionary],
        "modelJobs": [{"jobId": prefix + "-JOB", "modelId": prefix + "-MODEL", "version": "1",
                       "layerRole": "interactive", "sourceFormat": "gltf", "sourceAsset": model_asset,
                       "engineMode": "builtin", "spatialTransform": {"crs": project["localCrs"],
                                       "originLonLat": [project["originLon"], project["originLat"]]}}],
        "iotTasks": [{"taskCode": prefix + "-IOT", "productId": product["productId"],
                      "productVersion": product["version"], "targetDictCode": product["dictionaryCode"],
                      "protocol": "mqtt", "endpoint": {"host": "mosquitto-mqtt", "port": 1883,
                      "topic": product["topic"] + "/dag"}, "desiredState": "online"}],
        "twinGroups": [{"groupId": prefix + "-TWINS", "templateCode": twin["template"],
                        "label": project["name"] + "复核组", "modelId": prefix + "-MODEL",
                        "mainDictCode": dictionary["dictCode"], "mainDictVersion": dictionary["version"],
                        "filter": {"kind": twin["kind"]},
                        "subBindings": [{"subName": "实测", "subType": twin["telemetry"], "category": "telemetry"},
                                        {"subName": "成果", "subType": twin["result"], "category": "simulation"}]}],
        "sceneDraft": {"sceneId": prefix + "-SCENE", "version": "1", "model": model_asset,
                       "gridVersion": manifest["gridVersion"], "layers": [layer["layerId"] for layer in layers],
                       "breaksM": [], "colorRamp": ["#2879A9"], "noData": -9999, "rawUnit": manifest["unit"],
                       "timeField": "simulationTime", "objectId": focus, "scopeObjectIds": list(dict.fromkeys(objects)),
                       "view": {"crs": project["localCrs"], "eye": [100, -550, 220], "target": [0, 0, 0], "fovDeg": 45},
                       "layerBindings": layers, "engineMode": "builtin"},
        "needsHumanConfirm": [f"核对本工程 {model_asset['assetId']} v1、主对象 {focus} 与测点 {point}"],
    }


def dag_chapter(cases, packages, inventory):
    hints = {
        "water": "北入口 ENT-01 与水尺 PT-01。栅格成果 WATER-REGION-OUT 使用 G-W1；匹配 1 个模型对象。",
        "bridge": "中跨 SPAN-01 与裂缝测点 C01。用于孪生登记的 glTF 匹配 1 个中跨对象；节点位移取 FEM-BASE / G-B1。完整桥梁和测点 FBX 在案例合模页核对。",
        "energy": "图书馆 SPL_093 与电表 METER-SPL_093。原建筑几何转换的 glTF 匹配 4 栋楼；孪生组关联 CAMPUS-INTENSITY，驾驶舱按建筑显示能耗强度。",
    }
    examples = []
    for key, (path, name, _, _) in cases.items():
        draft = blueprint(key, packages / inventory[key]["filename"])
        source = escape(json.dumps(draft, ensure_ascii=False, indent=2))
        examples.append(f'<details class="dag-example" id="dag-{key}"><summary>{name} · 完整蓝图 JSON</summary>'
                        f'<p>{hints[key]} <a href="{path}#step-13">打开本案例驾驶舱核对步骤</a></p>'
                        f'<div class="cmd"><pre><code>{source}</code></pre><button type="button" class="copy">复制</button></div>'
                        f'{dag_figure(key + "-preview", name + "的预检结果和依赖图")}</details>')
    return """<section id="blueprint-dag" class="step dag-guide"><h2>读懂蓝图 DAG</h2>
<p>工作台中能直接看到依赖图的地方是「系统管理 → 智能体蓝图」。选好顶部工程，粘贴配置草案，点「预览变更」，中栏便会出现「蓝图依赖」。DAG 是有向无环图，箭头从前置配置指向使用它的下游配置。</p>
<figure class="dag-map" aria-label="蓝图依赖关系">
<div class="dag-branches"><strong>数据字典</strong><strong>模型转换</strong><strong>物联采集</strong></div>
<div class="dag-merge"><span aria-hidden="true">↓</span><strong>孪生组</strong><span aria-hidden="true">↓</span><strong>场景草案</strong></div>
<figcaption>三路配置并行预检。模型提供可匹配构件，字典定义字段，采集任务引用已登记的产品和目标字典。孪生组组织对象与数据，场景草案引用模型、图层和测点。箭头表示配置依赖；图中不显示任务进度或耗时。</figcaption></figure>
<h3>从类型图追到真实资源</h3>
<p>展开中栏「资源依赖明细」。每行箭头左侧是输入，右侧是使用它的资源。先找到当前工程的「原件 → 模型」，核对资产编号、版本和 SHA-256，再沿「模型 → 孪生组」核对选定的模型版本。场景可以直接引用模型文件、成果或测点，按明细中的实际箭头逐一核对。</p>
<p>「已登记」的节点已有上游记录，「待写入」的节点将在批准后创建，「缺少前置」需要按错误提示补齐并重新预检。「等待成果」表示运行产生的数据尚待接收。批准回执保存本次预检的资源图，可以用同一组编号在模型作业、任务目录和图层来源中查证。</p>
<h3>在预置蓝图练习环境操作</h3><ol class="dag-steps">
<li>本节为独立的蓝图练习，需要预置原版案例的字典、产品及模型编号。三章复建无需执行本节。请准备两名具有练习工程权限的不同账号。公网可以阅读本章，预检和批准在内网同域名或本机沙箱操作。</li>
<li>用已授权的人工账号登录，打开「系统管理 → 智能体蓝图」。展开下面对应案例，点「复制」，粘贴到「草案内容 JSON」。每份示例使用新蓝图、模型任务、采集任务、孪生组和场景编号，复用该案例已登记的字典、产品及模型文件。</li>
<li>点「预览变更」。逐项核对蓝图编号、版本、三条分支、匹配模型对象数、孪生组和场景编号。空分支会标「本次无变更」。此时平台保存预检记录，业务配置在人工批准后写入。</li>
<li>让另一名具有全项目范围的工程与数据管理员或物联接入人员登录同一工程。使用完全相同的 JSON 再点「预览变更」。逐项勾选「待人工确认事项」，再勾选「我已核对本版草案与待确认事项」，点「批准并提交」。</li>
<li>右栏「已提交分支」给出各分支状态和场景编号。三个示例可核对 <code>data:published / model:published / iot:online / twin:published</code>。相同的已发布字典会复用。<code>iot:online</code> 代表任务配置状态，报文是否收到可在「物联基座 → 物联任务」核对。提交在同一事务内依次处理字典、模型、采集、孪生组，并保存场景草案。场景发布及显示核验按案例的「场景装配」步骤单独进行。</li>
</ol><p>三个蓝图示例使用独立采集主题 <code>/dag</code> 和单色色标。三个新建工程的驾驶舱读数见各章「综合态势」步骤。</p>
<h3>在推演运行树中查看父子关系</h3>
<p>打开「分析基座 → 分析任务」，左侧「试验事件与派生运行」以缩进表示父子关系。点击节点，中间分别显示「计算」「成果接收」「场景显示」。逐个查看父、子运行和各自的成果编号。下列编号取自预置练习工程。新建工程的实际运行及成果以对应章节为准。</p>
<ul><li><a href="01-香港沙田防洪.html#step-11">沙田防洪</a>：新建工程使用系统生成的 FLOOD-RUN 系列编号。预置案例的区域积水 <code>WATER-BASE</code> → 室内次生进水 <code>WATER-INDOOR</code>。子运行的关系为 <code>secondary</code>，成果编号为 <code>WATER-INDOOR-OUT</code>。</li>
<li><a href="02-城市桥梁监测.html#step-11">桥梁监测</a>：<code>BRIDGE-FEM</code> → 复算 <code>BRIDGE-FEM-2</code>，关系为 <code>recompute</code>。分别核对 <code>FEM-BASE</code> 和 <code>FEM-SECOND</code>。裂缝运行 <code>BRIDGE-CRACK</code> 是另一个根节点。</li>
<li><a href="03-四平路建筑能耗.html#step-11">四平路能耗</a>：<code>CAMPUS-ENERGY</code> 是一个独立根节点，成果为 <code>CAMPUS-INTENSITY</code>。四栋楼是模型对象，此例只需一条运行。</li></ul>
""" + "".join(examples) + dag_figure("water-committed", "独立工程与数据管理员批准后的分支收据和场景编号") + """
<details class="dag-example"><summary>阻止提交、403、版本冲突如何处理</summary>
<dl><dt>页面标「有阻止提交项」</dt><dd>即使预检请求返回 200，也要看状态是否为 <code>blocked</code>。例如源资产缺失，先在「数据基座 → 文件与数据管理」核对本工程下的编号和版本，再由草拟人重新预检。</dd>
<dt>草案内容有修改</dt><dd>页面显示「待重新预览」。已经向服务端登记的草案如要修改 JSON，应给蓝图新的 <code>version</code>；重做已成功提交的示例则把整份 JSON 中同一 <code>DAG-…-01</code> 前缀统一换为新前缀，使新建资源也有独立编号。保留源资产、产品和字典编号。</dd>
<dt>403 或依赖版本已变化</dt><dd>先核对入口、当前项目、账号与岗位。配置助手只能预检；同一账号切岗仍是原草拟人。若提交时报告 <code>409 VERSION_CONFLICT</code>，先查该版是否已提交；依赖发生变化时由草拟人重新预检，再由另一人按照最新确认项复核。</dd>
<dt>预检在场景配置处阻断</dt><dd>按提示的字段路径核对 <code>sceneDraft</code> 的视点、阈值和图层。阈值必须递增，色标个数须等于阈值个数加一。修正输入后重新预检，批准时平台会再次核对资源版本和场景规则。</dd></dl>
""" + dag_figure("water-blocked", "模型资产未登记时的阻止提交项和禁用提交按钮") + "</details></section>"


def dag_figure(name, caption):
    source = f"images/dag-{name}.png"
    return (f'<figure><a href="{source}" target="_blank" rel="noopener"><img loading="lazy" '
            f'width="1500" height="960" src="{source}" alt="{caption}"></a>'
            f'<figcaption>{caption}。点击可查看原图。</figcaption></figure>')
