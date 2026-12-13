"""用户手册中的项目修订及第四业务验收章节。"""


def portability_chapter(figure, offline=False):
    filename = "is3-pump-configuration.zip"
    archive = f'<a download href="packages/{filename}">{filename}</a>' if offline else f'<code>{filename}</code>'
    return f"""<section class="step" id="portable-configuration"><h2>从空白工程配置泵站双指标</h2>
<p>这是独立的进阶练习，使用泵站专用资料包。沙田、桥梁和四平的日常配置不用做这一步。本例使用自建泵房模型、场地图、标高网格和模拟采样，适合检查一个新业务能否使用同一套程序。
从离线手册的 packages 目录取 {archive}，解压最外层。保留里面的 <code>02-assets.zip</code>。</p>
<ol>
<li><strong>创建工程。</strong>工程与数据管理员进入「时空基座 → 项目管理」，点「+ 新建工程项目」，填写一个独立编号，例如 <code>PRJ-PUMP-TRAIN</code>。
参照 <code>01-project.json</code> 填写经度 119.88、纬度 30.25、本地坐标系 RIDGE-ENU、高程基准 RIDGE-Z、网格尺寸 2 m。
业务标签可自行填写。点「创建项目」，再点「立即切换至该项目」，记下总区编号。创建者需要邀请同事时，在「工程成员」中按账号授权。</li>
<li><strong>登记模型和底图。</strong>进入「数据基座 → 文件与数据管理」，点「更多操作 → 导入示例数据包 (ZIP)」，在「批量登记资料」中选择 <code>02-assets.zip</code> 后点「确认登记」。
看到「资料已暂存」后点「预检配置」，核对图层、测点和规则的差异。点「发布配置」，等到「配置已生效」再继续。
回到「时空基座 → 项目管理」，在「工程配置修订」核对当前版本和修订作者。若预检提示错误，按字段路径核对资产编号、版本和单位。若他人已发布修订，重新读取并预检。</li>
<li><strong>建字典和台账。</strong>切换到工程与数据管理员，进入「数据基座 → 项目数据字典」，点「导入字典 JSON」。逐一导入、校验并发布 <code>03-dictionary-main.json</code>、
<code>04-dictionary-telemetry.json</code> 和 <code>04b-dictionary-level.json</code>。
把 <code>05-registry.csv</code> 中的 <code>AREA-NEW-PROJECT</code> 换成当前工程的总区编号，再到「数据基座 → 工程对象」，通过「批量导入台账」预览并提交。
应有两个设施 MOTOR-AX、WET-WELL，旗下分别有 VS-P17、LS-4。</li>
<li><strong>发布模型。</strong>工程与数据管理员进入「时空基座 → 底图与模型」，选择 <code>MECH-SHELL</code> 的当前版本、核对本地坐标系，发布并等候成功。
在「数字孪生 → 孪生体配置」以工程与数据管理员创建 <code>GUIDE-PUMP-TWINS</code>，配置文件的 <code>twin</code> 内列有模型、字典和装配范围。</li>
<li><strong>接入两种传感器。</strong>用物联接入工程师打开「物联基座 → 物联产品」，切到「换算模板」，按 <code>06-template.json</code> 和 <code>06b-template-level.json</code> 分别发布振动和液位模板。
切到「网关监听」，点「登记网关接入版本」，用 <code>06-product.json</code> 登记振动产品，用 <code>06b-product-level.json</code> 登记液位产品。依据 <code>templateRef</code> 选择已发布的模板版本。保存后，在「物联产品」选中产品查看版本记录。
再进入「物联基座 → 物联任务」，点页头右侧「+ 新增试采与报文导入」。
给 AXLE-17 选择振动通道 <code>vel</code>、测点 VS-P17，给 FLOAT-4 选择液位通道 <code>head</code>、测点 LS-4。
在弹窗中点「选择 NDJSON / CSV 报文文件」，分别导入 <code>telemetry/AXLE-17.ndjson</code>、<code>telemetry/FLOAT-4.ndjson</code>。
出现「工程匹配」时，点「使用工程配置」带入测点与产品版本。也可分别选择测点及产品，在「继承换算模板」核对对应规则。
完成「1. 执行试采预览」后点「2. 激活通道绑定」。在内网或独立沙箱，用当前岗位回放报文。
<code>telemetry/</code> 是泵站案例 ZIP 解压后的设备报文文件夹，和 <code>02-assets.zip</code> 同级。每个 <code>.ndjson</code> 文件按行保存采样记录。
切到只读巡检员，在「物联基座 → 数据查看」逐一选择测点读取数据，确认单位分别为 mm/s 和 m。<a href="功能与列表操作.html#workspace-roles">查看岗位职责与交接</a>。</li>
<li><strong>在模型或 GIS 上布点。</strong>进入「物联基座 → 测点绑定」，选择「构件布点」，在左侧选择测点。
选择「模型」或「GIS 地图」，点击对应的布点按钮。已有位置时点击「重新布点」。左键拖拽旋转，右键拖拽平移，滚轮缩放。
单击构件或地形表面，在右侧核对坐标和位置来源，点「保存位置」。刷新后重选同一测点核对，重复为第二个点布设。</li>
</ol>""" + figure("pump", "02-preflight", "泵站资料暂存后，核对预检差异并发布") + figure("pump", "03-active", "泵站配置发布后的生效回执") + figure("pump", "13-consolidated-binding", "测点绑定中独立选择的泵站测点和设备构件") + """
<p>例图中，VS-P17 点在 MOTOR-AX 模型表面，坐标按模型局部米制保存；LS-4 点在 SITE-GRID 地图上，经纬度和 RIDGE-Z 高程随关联保存。
重新登录后选择 VS-P17 会返回高亮的模型表面，选择 LS-4 会返回地图标记。自行布点时，坐标随点击位置而变。</p>""" + figure("pump", "13a-model-placement", "在 MOTOR-AX 表面实际拾取后保存的坐标") + figure("pump", "13b-gis-placement", "给 LS-4 在场地正射图上选点并保存高程") + """
<h3>读取成果与跨日复演</h3>
<p>切到「业务运行员」，在「分析基座 → 分析任务」左侧依次选中两项运行。每项先点「提交当前运行」，计算成功后点「接收并核验成果」。核对运行与成果编号 <code>SERIES-VEL → TREND-VEL</code> 和 <code>SERIES-HEAD → TREND-HEAD</code>。
进入「数字孪生 → 场景视图配置」核对组合模型和图层，再打开「数字孪生 → 综合态势」，读取对象与成果。分别切换振动速度和液位，
选择对应的测点或在视口拾取标记，核对定位、高亮与详情。逐一选择时间或连续播放，数值如下。时间均为 UTC+8。</p>
<table><thead><tr><th scope="col">模拟时间</th><th scope="col">轴承振动速度</th><th scope="col">集水井液位</th></tr></thead>
<tbody><tr><td>2028-03-10 23:52</td><td>1.40 mm/s</td><td>0.42 m</td></tr>
<tr><td>03-10 23:59</td><td>4.80 mm/s</td><td>1.08 m</td></tr><tr><td>03-11 00:13</td><td>2.10 mm/s</td><td>0.64 m</td></tr></tbody></table>""" + figure("pump", "18-cockpit-motor-ax", "振动速度的工程构件、单位和时刻") + figure("pump", "18-cockpit-wet-well", "切换至液位后的集水井、单位和时刻") + """
<h3 id="pump-transfer">交接液位成果并核对蓝图</h3>
<p><strong>先核对顶部的工程和岗位。</strong>选择刚建的泵站工程，切到「业务运行员」。先完成上面的液位分析，确认已有 TREND-HEAD。只登记资料就提交选传清单，系统会因缺少对应的分析事件而拒绝接收。</p>
<p>打开「应急协同 → 车载同步」，核对范围 RIDGE-HALL 和服务 FILE-REPLAY@1，点「签发离线清单」。保留本例的批次编号 SYNC-RIDGE-LEVEL，点「提交选传清单」。
为三份待补文件逐一点击「选取已登记文件」，确认界面显示与清单摘要一致后点「上传待补文件」。看到「摘要校验通过，已归档」后，在「本地成果核查」核对编号 LOCAL-RESULT-RIDGE-LEVEL，点「查询本机成果」。应读到 23:52 的 0.42 m、23:59 的 1.08 m 和次日 00:13 的 0.64 m。
若中途断开，回到原批次点「核对批次」，继续上传剩余文件。</p>""" + figure("pump", "23-offline-transfer", "泵站工程以业务运行员回读三条液位，右侧可见批次归档状态") + """
<h3 id="pump-blueprint">在隔离练习环境预览泵站配置</h3>
<p>泵站包带有一份配好的草案。在支持配置复核的内网或隔离练习环境中，切换至「工程与数据管理员」，打开「系统管理 → 智能体蓝图」，点右上角「高级配置」，点「载入本工程草案」和「预览变更」。核对蓝图 BP-RIDGE、场景 RIDGE-REVIEW 和「预览通过」。展开「资源依赖明细」检查引用。练习到这里结束。</p>
<p>公网的「预览变更」受限。要在公网练习，请按<a href="#dag-water">沙田示例</a>使用工程对话，点「预检蓝图」。</p>""" + figure("pump", "24-blueprint-graph", "泵站高级配置中的预览和待复核依赖") + """
<h3>对集水井液位作出研判并验证终端回执</h3>
<p>业务运行员在「应急协同 → 风险研判」点击「读取研判数据」。对照上表核对 LS-4 的三个时刻。阈值为 0.90 m，23:59 的 1.08 m 超限，
次日 00:13 的 0.64 m 已回落。页内的成果编号应为 TREND-HEAD，单位为 m。</p>""" + figure("pump", "25-duty-triage", "三帧集水井液位、对应的测点和阈值") + """
<p>进入「应急协同 → 预案与疏散」，点「匹配候选预案」，核对泵站条款 RIDGE-CHECK v1 和适用对象 WET-WELL。
填写人工研判意见，勾选「已核对所选条款与适用范围」，点击「生成模拟草稿」。记下 RIDGE-NOTICE 及版本号。</p>""" + figure("pump", "26-duty-draft", "匹配泵站条款并生成指向 RIDGE-SCREEN 的草稿") + """
<ol><li>独立签发人使用自己的账号，进入「应急协同 → 预警签发」，输入 RIDGE-NOTICE 并读取。复核草拟人、内容、目标 RIDGE-SCREEN 及有效期后点「批准此版本」。</li>
<li>调度器使用服务凭据分发已批准版本，终端适配端提交送达与实显凭证。</li>
<li>业务运行员重新读取 RIDGE-NOTICE。在终端时间线中核对分发受理、网络送达和实显三项记录，最后一项应显示 SCREEN-PROOF v1。此练习使用内网或独立演练沙箱中的模拟终端。</li></ol>""" + figure("pump", "27-duty-receipt", "模拟分发、送达与经证明文件核验的实显记录") + """
<h3>导出、复建与恢复修订</h3><p>进入「时空基座 → 项目管理」，在「工程配置修订」点「查看配置」，向下找到并点击「导出当前配置」，保存 <code>project-setup.json</code>。
导出文件记录能力、指标、通道、时刻以及版本化的资产引用。模型、影像和测点报文随原案例资料包提供。用不同编号和业务标签再建一个空白工程，
按上面的步骤登记同一批资料。回到「工程配置修订」，点「查看配置」，选择导出的 JSON，填写新修订号，先预检、后发布。重新打开「物联基座 → 数据查看」和「数字孪生 → 综合态势」，
按上表逐项核对两个工程。要恢复先前发布内容，在「修订记录」选对应版本，点击「切换到此修订」，核对当前版本。</p>""" + figure("pump", "configuration-export", "工程配置修订和导出入口") + "</section>"
