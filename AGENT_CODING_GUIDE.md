# iS3 概念验证版（V0.2-R3）AI Agent 零歧义编码与受控交付执行指南

本指南专供编码 AI Agent（Claude Code、Cursor、Codex、Antigravity 主从智能体）直接参考执行，对应修订号 **`V0.2-R3`（2026-11-25）**。

## 一、版本对齐守则与两级启动门禁（严禁覆盖现有脚手架源码）

1. **增量契约对齐，保留已写代码**：
   - 若工作目录（如 `is3-poc-workspace/`）已存在 `Step-0` 脚手架或业务源码，**只允许增量同步契约与任务卡文件**（`ui-routes-spec.json`、`agent-tasks.json`、`AGENT_CODING_GUIDE.md`、`README.md`、`verify.py`），**严禁覆盖或清空 `services/*`、`infra/*`、`DEVELOPMENT.md` 等既有工程代码**。
2. **严格区分 `Gate-Init` 与 `Step-0` 门禁**：
   - **`Gate-Init`（静态资料基线通过）**：执行 `python3 verify.py` 与 `python3 .../verify_three_cases.py` 返回 `0`，**仅代表契约、SQL、样本指纹与 24 页路由规格静态自检通过**，不得记作 `Step-0` 完成；
   - **`Step-0` Gate（当前执行环境实测通过）**：必须在当前执行机器实测工具链版本（JDK 21、Maven、Python 3.11+、Node/pnpm、Docker）、依赖拉取连通性、OpenAPI 真实生成不可变 `Java Record` 与前端 `platform.openapi.ts` 类型通过编译（`mvn generate-sources test-compile` + `pnpm --filter is3-web typecheck`）以及 `docker compose -f docker-compose.poc.yml config -q`，严禁拿静态脚手架文件或旧会话日志充当通过。

## 二、核心技术栈、浏览器契约边界与防造 API 红线

1. **主控制面后端（`services/is3-base-java`）**：
   - `Java 21 LTS + Spring Boot 3.3` 模块化单体单 `JAR`，启用虚拟线程与分代 ZGC。固定端 API 配额为 1 GiB，JVM 堆上限 416 MiB、软目标 320 MiB，单个原件转换进程的地址空间上限为 256 MiB。发布前须在该配额内连续上传并转换真实原件。
   - 由 `openapi-generator-maven-plugin` 从 `platform.openapi.json` 自动生成接口与 Record。
2. **采购 IoT 原栈改造（`iot-cpp-gateway` + `iot-py-service`）与模拟算法侧车（`stub-tongyan-algo`）**：
   - 保持 C++ 128MB 断网环形缓冲采集核与 Python 3.11 `FastAPI`（强制 `snake_case` 请求体，Java 侧用 `SnakeCase RestClient` 自动转换）；
   - **浏览器与专业侧隔离红线**：前端页面（如 `P11`、`P14`、`P15`）**100% 只允许调用 `/poc/v1/*` 平台接口**，由 Java 平台在服务端内部转发调用 `/mock/pro/v1/*`；**严禁为页面方便将 `/mock/pro/v1/` 直接暴露给浏览器或公网 Nginx**！
3. **24 个独立专业页面深度与数据来源三分类（`ui-routes-spec.json`）**：
   - 严禁“单基座单网页”简化！完整实现 **两级导航与 24 个独立业务页面（`P01 ～ P24`）**，提供 MagicPath 统一视觉下 **`dark / light` 双主题**与 **`zh-CN / en-US` 对称双语**，主键索引一律强制 `String(id)`，严禁用 `OBJ` 替换物理模型；
   - 严格遵守 `ui-routes-spec.json` 每页标注的 `dataSourceMode`（**「已有契约／PoC受控样本／待批准补契约」**）：如 `P01` 新建项目写库、`P11` 浏览器直注算子、`P24` 跨会话后台审计检索均已明确标为「待批准补契约」，PoC 期按规约使用受控种子切换或本会话请求回显，**未经批准严禁 Agent 临时私造未登记后端 API**；
   - **硬件与外部实联诚实记账**：`P14` 物理加速板卡真直通、`P18` 实体四路 4K 拼接屏物理输出及外部生产平台实联必须与 PoC 软件/样本联动分开记账，严禁在验收报告中将样本或 `BroadcastChannel` 多窗口联动写成物理硬件已验收。
4. **多智能体协同合并主责（Coordinator Ownership）**：
   - 仅允许 **主代理（Coordinator）** 修改合并共享契约与底座文件（`*.openapi.json`、`ui-routes-spec.json`、`router/routes.ts`、`locales/*`、`docker-compose.poc.yml`）；`Step-9 / Step-10 / Step-11` 并行子代理仅限修改各自分配的 `src/views/...` 页面与对应 `e2e/pages-*.spec.ts`。

## 三、十四步执行顺序与“北入口首条业务闭环先行”（详见 `agent-tasks.json`）

1. **串行奠基**：`Step-0`（版本对齐与当前环境代码生成门禁） ➔ `Step-1`（Java 21 `jCasbin` 11角色守卫、RFC 8785 幂等切面、`X-Demo-Clock` 隔离与租约队列）。
2. **后端核心三路并行**：`Step-2`（对象目录、官方5行表头Excel解析与孪生组） ∥ `Step-3`（C++/Python IoT 与 `unifyIotTwinBinding`） ∥ `Step-4`（五大模拟算子、AGE 预案与正交三态运行机）。
3. **跨底座集成三路并行**：`Step-5`（Java MCP 网关与蓝图干跑 DAG） ∥ `Step-6`（`Builtin/SUITGP` 适配与服务端 `verifyDisplay` 核值） ∥ `Step-7`（双岗分离签发回执与 `2-2` 车载离线选传）。
4. **UI 壳先行 + 首条业务闭环贯通（`Step-8`）**：
   - 使用 `ui-routes-spec.json` 登记的 27 项 MagicPath V1.0 定稿，包含登录、设计系统、工作台和全部业务页；
   - **不等 24 页写齐，先跑通沙田北入口首条闭环：`P05 台账预检入库 → P08 水尺试采换算（DEV-01: 0.120 m 与第二台设备 DEV-02 复用模板: 80 mm → 0.080 m）→ 后端 R-W01 计算 → P16 同视点两帧核值解锁发布`**，冻结交互与状态契约后再并行铺开：`Step-9`（`P01～P10`） ∥ `Step-10`（`P11～P18`） ∥ `Step-11`（`P19～P24`）。
5. **三层不可替代本地全验（`Step-12`）**：
   - ① `24 页 × 4 组合 = 96 项` 双主题双语矩阵巡检；② `24 页` 逐页核心业务动作单测；③ 三大案例独立全链路端到端 + 五大负向安全测试（精确断言：整幅与分块统一按 ASC 推导外包左上角 `(-1632.50, 1122.50)` / `(182.50, -87.50)` 换算行列号（禁拿首像元中心当左上角）：北入口 `(270,-295)` 及格内偏西 `(267.6,-295)`、偏北 `(270,-292.6)` 均命中整幅 `(284,381)` / 分块 `(42,18)`（`08:30` 取 `0.310 m`），跨西界 `(267.4,-295)` 命中 `(284,380)` 取 `0.313 m`，跨北界 `(270,-292.4)` 命中 `(283,381)` 取 `0.312 m`，且严格区分 `(-1630,1120)` `NoData=-9999` 掩膜与 `(-1630,-295)` `0.000 m` 有效干格，`08:15` 模拟净水深 `0.140 m`、外水位 `3.340 m < 3.400 m` 门槛未越槛，`08:30` 模拟净水深 `0.310 m`、外水位 `3.510 m` 超 `3.400 m` 门槛 `0.110 m`；建筑能耗精确着色 `SPL_088=80.0→rgb(0,255,0)`、`SPL_092=92.0→rgb(0,0,255)`、`SPL_093=110.0→rgb(255,0,0)`、`SPL_094=93.0→rgb(0,0,255)`）。

## 四、`Step-13` 测试服务器 `192.168.2.153` 资源预算与 `13A / 13B` 分阶段受控发布

- **资源预算与执行位置铁律**：
  - 固定端（`fixed`）十容器总上限锁死 **`3.00` 个逻辑核 / `8192 MiB`（`8 GiB`）内存**（见 `docker-compose.poc.yml`）；
  - `2-2` 车载栈（`vehicle`）**仅按需临时启动，完成离线与选传验证后立即停止**；
  - **构建编译与重型 Playwright 浏览器回归放在开发机或 CI 执行**；`stream_simulator.py` 必须带 `--steps` 限时定量自动退出。
- **`Step-13A`（获批后受限试部署）**：部署至 `/opt/is3-poc-platform/`（监听 `127.0.0.1:28332～28390`），**保留 Nginx `allow 127.0.0.1; allow ::1; allow 192.168.0.0/16; deny all;` 内网限制**，经内网/隧道跑通三案例并核对同机既有 17 个容器健康状态、零新增重启与响应时间。
- **`Step-13B`（单独审批后「HTTP 方法＋完整路径」白名单放行与反向验收）**：发布前必须先通过 `python3 scripts/check-deploy-guardrails.py` 预检（不阻塞本地开发，但硬性卡住 `13B`）；获单独批准后，Nginx 采用 `agent-tasks.json -> publicReleaseGovernance13B` 定义的 **「HTTP 方法＋完整路径」白名单 + 默认拒绝（default deny）**，只用获准样本正向复验，并对真实高敏路径执行**反向验收（断言 403/404 阻断）**：包括 `POST /poc/v1/publications/{publicationId}/dispatch`（`dispatchSimulated`）、`POST /poc/v1/publications/{publicationId}/receipts`、`GET /poc/v1/mcp/manifest`、`POST /poc/v1/blueprints/*`、`POST /poc/v1/observations`、`GET /poc/v1/open/assets`、`/poc/v1/offline/*` 以及 `/mcp/`、`/mock/pro/v1/`、`/ops/`、`/actuator/`。
- **失败只回滚 iS3 铁律**：任一环节失败时，仅恢复 `is3.ontobase.ai.conf` 备份并停止 `is3-poc-platform` Compose 项目，严禁影响同机既有 17 个非 iS3 容器。
