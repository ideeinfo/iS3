# iS3 数字孪生工作台 V1.0

以《iS3平台深化设计 V0.2 概念验证开发版》及 V0.2-R3 验收为业务基线。城建平台、实施、可视化与测试人员共用此目录。同岩可据专业适配说明核对入参、出参和失败反馈。随附内容是开发约定和标准样板。

## 首次使用

1. 解压至同一目录，运行 `python3 verify.py`。需要 Python 3.9 或以上版本，仅用标准库，无需联网。静态检查覆盖文件、接口样例、台账、报文、栅格、结构映射、流程样例及数据库约束。这是资料自检。真实页面和服务启动后再做 Word 第 8 章的联调。
2. 将 `platform.openapi.json` 和 `professional.openapi.json` 分别导入支持 OpenAPI 3.1 的本地工具。前者给网页、现场端及获准调用方，前缀为 `/poc/v1`。后者是平台后台对专业服务的本地模拟适配，前缀为 `/mock/pro/v1`。同岩私有实例的地址和字段由适配器配置映射。所有 GET 仅在获准项目范围内查询。
3. 数据库存放 UTF-8 文本。新建空数据库，运行 `core.sql`。SQLite 本地试验先执行 `PRAGMA foreign_keys=ON;`；固定端可在空 PostgreSQL 数据库运行同一核心表脚本。本地初始化按 PRJ-SHATIN、PRJ-BRIDGE 和 PRJ-SIPING 分别登记空间基准、对象、服务和受控资产。事件及运行通过接口建立。授权账号、存储地址和应用凭据由本地环境提供。
4. 原始文件在 `samples/files/`。用 `samples/assets.json` 对应不可变的“标识、版本、长度、摘要”。其中 file 是离线文件名；服务端鉴权后按标识和版本取件。向前端和专业程序提供的 FileMeta 仅含 assetId、version、byteSize、sha256、mediaType。清单有摘要，登记资产前仍需验证来源及授权。
5. 锁定仿真/预案时效基准时刻为 `2026-11-16T08:35:00+08:00`；开发及沙箱模式下可通过配置或受控测试头 `X-Demo-Clock` 注入业务钟（仅在 `mode=sandbox` 生效，生产禁用），试验步骤可推进至 08:38 与 08:39 检查回执、09:01 演示指令到期。账号的项目授权、令牌到期与日志时间采用真实服务器时间。正式系统以实际业务时间核验有效期。

## 运行顺序

|入口|操作与期望|
|---|---|
|数据与物联|用 requests/previewConflict.json 找到第 4、5 行冲突。保存 saveRegistryTemplate.json 的字段对应，随后使用 previewWithTemplate.json 导入中文源表；其标准化结果与 previewImport.json 相同。在修正后的预览中认可第 2、3、4 行，第 6 行待补。POST commitImport → previewTelemetry → activateBindings。逐行回放 telemetry.ndjson，预期 stored（DEV-01: 0.120 m）、duplicate、409 冲突、late（0.090 m）、missing、stored（第二台设备 DEV-02 复用模板: 80 mm → 0.080 m）。|
|科研运行|POST createEvent.json，再用 Idempotency-Key 为 W01-v1 提交 createRun.json。模拟适配器依次返回 W01 已受理、运行中、已完成。对未知受理先按原键查；成果清单与两个原文件校验后，北入口可核 0.140 m 和 0.310 m。|
|场景与次生|saveScene.json 保存草稿，用 verifyDisplay.json 上传两个模拟时间点的展示取值并由服务端对照原值核验，再以 publishScene.json 发布。secondary-missing.json 建立待补件记录；secondary-complete.json 使用独立模拟边界和室内模型，生成下一输入版及子运行。室内曲线由独立文件给出。|
|结构核值|提交 bridge.json，模拟服务 STRUCT-DEMO 返回 B01。节点128按向下为正显示 2.00 mm 和 3.20 mm。自制 display.gltf 可加载两个简化构件，含 objectId。|
|研判与回执|searchPlans.json 取模拟条文。值守岗 draftPublication.json、独立授权岗 approvePublication.json（异常需暂停时可调用 revokePublication.json）、后台 dispatchSimulated.json、隔离终端 recordReceipt.json。仅送达为待核实，有渠道匹配的 receiptWithEvidence.json 后方可标“沙箱终端已显示”。|
|移动与复盘|prepareOffline.json 导出签发的清单、文件及离线授权。现场禁用广域网访问，以本地服务和本地数据读取桥梁算例。中心按 syncSelected.json 受理声明并列出缺件；逐件 PUT 原始文件后 GET 批次核对。recompute.json 另建运行，旧运行可按固定版本回放。|

### 首个请求

在开发服务完成挂载后，可按下面的示例发送。会话身份由项目开发环境授予，使用者自行设置本地环境变量 IS3_POC_TOKEN。

```sh
curl -sS -X POST 'http://127.0.0.1:8080/poc/v1/runs' \
  -H "Authorization: Bearer ${IS3_POC_TOKEN}" \
  -H 'Idempotency-Key: W01-v1' -H 'Content-Type: application/json' \
  --data-binary @samples/requests/createRun.json
```

`samples/case.json` 记录入库顺序、模板、绑定、场景、两条算例和沙箱终端。`samples/requests/` 中的 JSON 可直接作为请求体。`samples/example-manifest.json` 给出完整成果返回。`samples/negative.json` 给出模拟异常的人工核对结果。HTTP 成功响应直接返回对应类型，错误格式统一为 code、message、fields、retryable。

## 栅格与模型

完整画面 577 列 × 479 行，5 m 像元。两帧 ASCII 栅格原样取自项目《iS3界面与水淹场景效果图（14幅4K审阅原图）》内“示例空间数据”，请随资料保留 `samples/background-attribution.txt`（原配景图源与使用说明，使用 ASCII 文件名避免跨平台解压乱码）。场景配景地区为香港沙田；设施标高、雨情和灾情均为模拟数据。资料使用及图件来源见随附说明。

左上像元中心（东、北）为（−1630，1120）m，由 ASC 头（xllcorner=−1632.50、yllcorner=−1272.50、nrows=479、cellsize=5）推导的整幅外包左上角为（−1632.50，1122.50）m；入口分块左上像元中心为（185，−90）m，对应分块外包左上角为（182.50，−87.50）m。整幅与分块统一按外包左上角（xul，yul）执行 1 起算行列换算：col=floor((E−xul)/5)+1、row=floor((yul−N)/5)+1（严禁误用首像元中心代替左上角造成 2.5 m 半格边界偏移）。北入口在（270，−295）m，分块42行18列对应整幅284行381列；08:30 在格内偏西（267.6，−295）仍取（284，381）0.310 m，跨西界（267.4，−295）取（284，380）0.313 m。-9999 为掩膜无数据，0 为有效干格。两帧之间没有插补过槛时间。香港地形的实际高程与模拟垂向基准 DEMO-Z 分开。样本平面 DEMO-ENU 的原点经纬度见 case.json；工程模型配准另以实测和获准资料为准。

display.gltf、mesh-bridge.json、室内边界与曲线、雨情、预案和终端凭证为自制小样。glTF 使用右手系、Y 轴向上；本地几何按 (E,U,-N) 转换，构件可按 extras.objectId 查到。单节点样本用于核值和构件定位；核对连续有限元着色须再取得有完整拓扑和映射的专业样例。数据库建表不包含 GIS 扩展安装、实时接口实现、专业求解器、图形SDK、终端控制能力或访问凭据。

## 适配和数据约定

接口定义中的 viewer 表示调用身份在项目和对象上已具备只读权限。开发端应在数据范围允许时向对应业务岗位和后台读取身份授予该权限。字段模板、场景和文件均按指定版本读取。成果的三类清单示例为 example-manifest.json、manifest-bridge.json 和 manifest-interior.json。按同一资产引用共享多帧文件时只校验和入库一次。

图层核验由 verifyDisplay 写入：平台将场景返回的取值与同版专业原值比较，按节点、场景和版本记录。本地底图未配时可加载自制几何和栅格；对外展演再装载获准影像、地形、倾斜摄影及建筑外壳。

## 图形组件接入索引

本次已核对项目图形组件的接口文档。固定端从已授权工程入口打开场景，按本项目标识表关联原始展示构件。接口文档将 openModelProject 标作限制使用的内部入口；项目开场采用获准版本的工程示例。图形集成岗可用下列入口先验证两个交互。

- 拾取：Viewer.pick(windowPosition) 返回 PickObject 或空值。窗口坐标以当前画布为准；有模型标识时用 id 或 bimId 关联业务对象，未命中时返回空选中。来源 [Viewer.pick](https://szsp.suitbim.com.cn:7100/codebox/docs/dist/api/classes/default.Viewer.html#pick)、[PickObject](https://szsp.suitbim.com.cn:7100/codebox/docs/dist/api/interfaces/default.PickObject.html)。
- 视点：经 viewer.camera 读取 Camera，使用 getViewPosition() 保存组件原生 ViewPosition，使用 setViewToViewPosition(viewPosition, durationTime) 恢复。另存便于复用的眼点、目标点、朝向和坐标系；由适配器转换原生对象，复核同点读数。来源 [Camera.getViewPosition](https://szsp.suitbim.com.cn:7100/codebox/docs/dist/api/classes/default.Camera.html#getViewPosition)、[Camera.setViewToViewPosition](https://szsp.suitbim.com.cn:7100/codebox/docs/dist/api/classes/default.Camera.html#setViewToViewPosition)。

栅格着色及模拟时间点切换由时空基座的图层适配完成。验证使用实际项目授权、正式组件及获准工程；包中的自制 glTF 可支持自有开发预览，正式图形组件采用其授权工程对应的模型处理及加载方式。

## 数字基础设施建造与双引擎可视化（Builtin + SUITGP）

对标 iS3 官方《桥梁监测》《建筑能耗监测》示范流程，本开发包完整覆盖六步建造与双引擎配置契约：
1. **元数据字典发布**（`requests/publishDictionary.json`）：区分一般属性表（`general`）与时序感知表（`timeseries`，校验 `ts_identity` / `ts_time` / `ts_field` 标签）。
2. **模型转换发布与配准**（`requests/createModelJob.json`）：区分底图（`basemap`）与交互模型（`interactive`），支持 `builtin`（glTF / 3D Tiles 1.1）与 `suitgp`（SUITGP 轻量化多级 LOD 工程）双路径及 `ENU` 空间配准微调。
3. **物联产品与 MQTT 任务流**（`requests/upsertIotTask.json`）：在同型设备试采之外，支持配置 MQTT 主动监听（Host/Port/Topic）与时序落库任务上线。
4. **L2 数字孪生体组装**（`requests/createTwinGroup.json`、`listTwinInstances`）：按模板将模型构件编码、主表筛选条件、实时感知从表与专业仿真成果组装为统一孪生对象组。
5. **双引擎场景配置与机理着色**（`requests/saveScene.json` vs `requests/saveSceneSuitgp.json`、`requests/issueSuitgpToken.json`）：
   - `engineMode = "builtin"`：使用平台内置开源 WebGL 引擎，零外部服务依赖，支撑单机与车载断网保底；
   - `engineMode = "suitgp"`：服务端安全托管 SUITGP `AppKey` / `AppSecret`（严禁前端硬编码暴露），通过 `issueSuitgpToken` 签发短期令牌，前端经 `BimEngineSDK`（`Viewer.Init`、`Viewer.startTokenRefresh`、`Project.open`、`Project.queryElementsByCustomId`、`Project.setColor`）完成加载、条件着色与拾取，日常采用 WebGL，固定端专用节点可按需启用 UE；开发期可通过 SUITGP `/mcp` 辅助接口调试。
   - 两套引擎共用同一后端 `sampleResult` 与 `verifyDisplay` 进行同点原值核验。

## 三大案例模拟算法与 AI 蓝图协同（V0.2 增强）

1. **四阶声明式孪生蓝图（`TwinBlueprint`）工作流**：
   - 支持 AI Agent（受限角色 `config_assistant`）结合 iS3 配置 MCP 与 SUITGP `BimEngineSDK` MCP（`/mcp`）逆向探查原始台账、报文与模型构件树，通过 `requests/dryRunBlueprint.json` 执行沙盒干跑预检；
   - 数据、模型和物联在蓝图预检时并行读取。独立的数据或物联复核人确认后调用 `requests/commitBlueprint.json`，服务端重新核对依赖，再在同一事务内按顺序写入配置，并将场景保存为草稿。
2. **统一模拟算法接入网关（应对尚未明确的同岩科技正式算法接口）**：
   - 在 `professional.openapi.json` 提供 `proRegisterAlgorithm`（支持 `camelCase ↔ snake_case` 字段映射注册）与同步表格模拟 `proInvokeTabularMock` + 异步场文件 `proSubmit` 双模入口；
   - 随包预置三大验证案例的完整模拟算法资产与校验：
     - **桥梁监测官方案例**：`ALGO-BRIDGE-CRACK`（`files/bridge-crack-metrics.json`，检出 `C01=0.14mm`、`C04=0.11mm` 超 `0.10mm` 阈值标红报警）及 `STRUCT-DEMO` 节点 128 竖向位移；
     - **建筑能耗官方案例**：`ALGO-BLDG-ENERGY`（`files/building-energy-metrics.json`，核算四平路衷和楼等四栋建筑单位面积年耗电量并按 `<85 / <100 / <150` 三色分级）；
     - **香港沙田地形水工与进水案例**：`A04-M-01`（`depth-0815.asc`、`depth-0830.asc` 5 m 栅格漫流）与 `A04-S-01`（`boundary.json` 越槛外水位时程驱动 `inside-curve.json` 室内进水曲线）。

## 联合开发架构分工与双态编排说明

本附件包严格对齐三方联合开发架构，共包含 **46 个平台路径（48 项操作）** 与 **8 项模拟算法及专业适配操作**（合计 **56 项**）：

1. **我方主责实建与源码改造范围（Java 21 主语言一步到位）**：
   - **iS3 数字孪生基座架构（`Java 21 LTS + Spring Boot 3.3` 模块化单体）**：从概念验证期即直接采用 Java 为核心后端主语言（避免正式版跨语言推翻重写），通过单一 `JAR` 进程（分代 ZGC 内存限额 `640MB`）+ `JDK 21 虚拟线程`（`SPRING_THREADS_VIRTUAL_ENABLED=true`）+ `jCasbin` + `Spring AI MCP / 官方 Java MCP SDK` 承载八大业务域骨架、跨服务资产引用（`TwinBlueprint` JSONB）、全链路运行追溯及 **MCP 类能力接入与适配层**（`GET /mcp/manifest` -> `getMcpCapabilityManifest`），前端配套 `Vue 3 + TS + Element Plus`。
   - **采购 C++/Python 源码 IoT 平台原栈改造与孪生一体化配置**：不以 Java 推翻重写异构采集源码，容器化封装原生 C++ 高并发协议采集核（`is3-iot-cpp-gateway`）并将 Python 管控层重构为 `FastAPI` + `IoT-Twin MCP`（`is3-iot-py-service`，遵循 `snake_case` 请求契约）；由 Java 主平台经 Jackson 自动映射编排 `POST /iot/twin-bindings:unify`（`unifyIotTwinBinding`，示例见 `samples/requests/unifyIotTwinBinding.json`），与城建 **SUITGP** 数字孪生引擎实现“构件拾取—通道试采绑定—三维标签生成—超限变色”一步配置闭环。
   - **同济子模块五大装置与双态落地**：贯通宏观风险筛查→微观进水/结构推演→双岗预警签发回执、机房统一虚拟化池下的单装置验收应用壳，以及 **`2-2` 移动式推演装置**物理机独立离线运行与 `SYNC-01` 重联选传。
2. **城建信息（红框自研）与同岩科技模块契约替身及平滑并网**：
   - `docker-compose.poc.yml` 将我方核心容器与外部契约替身（`stub-data-pg`、`stub-s3-seaweed`、`stub-agent-harness`、`stub-tongyan-algo`）显式分离：单机 `4C8G` 可全离线完成验证；中心端联调时通过环境变量直连城建 **Agent Platform**、**SUITGP**、**大数据工程数据服务**及**同岩 Docker 智算引擎**；而 PoC 阶段的轻量 `PostgreSQL 16 (PostGIS + TimescaleDB) + SeaweedFS` 数据栈则 **100% 原样转正复用于 `2-2` 移动推演车离线端**。

## AI Agent 直接编码入口（`V0.2-R3` · `Step-0 ～ Step-13` 共 14 张任务卡）

- `ui-routes-spec.json`：前端 **两级导航与 24 个独立专业路由页面（`P01 ～ P24`）** 机器可读契约，逐页定义组件路径、参考原型（`05_14套既有专业工作台参考原型/*.html`）、角色权限、数据来源分类（「已有契约／PoC受控样本／待批准补契约」）、可验证业务动作及物理硬件验收边界（浏览器端 100% 仅调 `/poc/v1/*`，严禁直调 `/mock/pro/v1/*`）；
- `AGENT_CODING_GUIDE.md`：面向编码 AI Agent 的版本对齐守则、`Gate-Init` 与 `Step-0` 门禁区分、北入口首条业务闭环先行策略、三层验收精确断言及 `13A/13B` 分阶段受控发布规范；
- `agent-tasks.json`：机器可读的 `Step-0` 至 `Step-13`（共 14 步）原子任务 DAG，精确绑定前置依赖、主代理合并范围、52 项后端契约、固定端 `3.0 核 / 8 GiB` 资源预算与无副作用单步 Gate 门禁，已纳入 `python3 verify.py` 全自动核验。
