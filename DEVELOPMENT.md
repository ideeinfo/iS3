# iS3 数字孪生工作台 V1.0 开发入口

本目录保留既有脚手架。V1.0 保留 V0.2-R3 的三案例业务和数值基线。Spring Boot／Flyway 独占数据库迁移入口。三案例原始模型和工作簿从项目的「测试数据集-三大验证案例」目录读取。当前接口以对应契约为准。[平台契约](platform.openapi.json) · [专业契约](professional.openapi.json)

以 `agent-tasks.json` 的十四步顺序为准。Step 8 先贯通 P05 台账、P08 试采、R-W01 计算和 P16 两帧核值。Step 12 执行本地三层验收。Step 13A 受限试部署与 Step 13B 公网放行各需独立授权。

## 云端开发与 153 发布

### Codex Cloud 轻量验证

登录云端 iS3 测试界面时统一使用系统集成师测试账号 `admin`，口令通过受限测试环境配置提供。岗位权限回归按用例使用各自的账号。

1. 新建任务时通过「位置 → 云端 → iS3」选择已发布的 **iS3** 环境，再选择私有仓库 `ideeinfo/iS3`。在 `/workspace/iS3` 核对 `git status --short` 和 `git rev-parse HEAD`，从任务指定的 `main` 提交建分支。
2. 在仓库根目录用 Bash 执行以下检查。工具链由环境提供。若需重新安装依赖，先用同一工具链执行 `pnpm install --frozen-lockfile`。

```bash
set -euo pipefail
cd /workspace/iS3
toolchain=/workspace/iS3-onboarding/toolchain
export PATH="$toolchain/node-v22.23.5-linux-x64/bin:$toolchain/pnpm/bin:$PATH"
node --version
pnpm --version
pnpm --filter is3-web typecheck
node scripts/check-ui-routes-and-i18n.mjs --all
python3 -m unittest discover -s scripts/tests -p test_check_project_coupling.py
python3 -m unittest discover -s scripts/tests -p test_preview_project_setup_upgrade.py
python3 -m unittest discover -s scripts/tests -p test_render_staging_ingress.py
python3 -m unittest discover -s scripts/tests -p test_verify_field_pilot.py
git diff --check
```

3. 记录实测版本、结果和提交号，再由任务分支向 `main` 开 PR。首轮基线 `9e6c4e52dd95` 实测 Node.js `v22.23.5`、pnpm `10.11.0`。类型检查通过，路由检查覆盖 24 个路由、24 个必需页面组件及双语共用的 51 个键，四个 Python 套件分别通过 8、6、3、3 项测试，`git diff --check` 通过。环境同时可访问本地 Docker 服务（`linux/amd64`、API 1.56），Compose 版本为 `v2.40.3`。

**手册交付测试。** 单独运行 `python3 -m unittest discover -s scripts/tests -p test_case_guide_delivery.py` 时，基线缺少 `samples/files/case-guides/` 下的 WATER、ENERGY 案例 ZIP，插图读取检查也有失败。恢复获准使用的交付资料后，在完整回归任务中重跑该套件。

### 独立 amd64 完整验收

完整回归使用独立的原生 `linux/amd64` 云任务。使用干净检出、隔离的数据库、对象存储、MQTT、密钥和临时卷。准备 Git、JDK 21、Maven、Node.js 22、pnpm 10.11.0、Python 3.11+、Chrome 及 Linux 浏览器依赖，以及带本地 Unix socket 的 Docker Engine、Buildx 和 Compose 2.24.4+。发行打包要求 Docker 客户端和服务端支持 API 1.49+ 及按平台检查和保存镜像。WebGL 用例使用 Chrome 通道与 SwiftShader。

`samples/` 含实际模型、影像及内嵌 ZIP，逐项确认可上传范围。应用目录之外的「测试数据集-三大验证案例」在 2026-12-04 本地核对时共 56 个文件、约 43 MiB。从获准使用的原件或 R2 私有桶的登记对象版本取回资料，按清单核对 SHA-256。将可用文件还原到云机原有相对路径，或将完整三案例目录只读挂载并设置 `IS3_E2E_OFFICIAL_CASE_ROOT`。若原件须留在内网，云机使用合成资料开发，在可读取原件的独立 amd64 内网构建机加载同一批候选镜像，以 `IS3_E2E_NO_BUILD=1` 验收。运行栈需要匹配的 `samples/`、只读原件挂载及发布配置，随发布保留资料来源、输入清单和摘要。

依次执行 Gate-Init、Step 0 和 Step 12，核对固定端、车载端、浏览器回归、数据库集成测试跳过数，以及十镜像和证据清单。实时 Python 联调使用 `IS3_E2E_PYTHON` 指向具备测试依赖的解释器。发布前运行下述候选流程，并保留输入摘要和回退点。

**Step 12 云端实测。** 在 iS3 云环境以应用基线 `9e6c4e52dd95` 完成一轮执行。会话 CA、官方 PGDG 域名、串行编译、原样本及固定路径和 MQTT 的测试适配仅用于本次隔离构建。十个目标镜像均为 `linux/amd64`，复跑前后镜像 ID 一致。固定端、车载端的健康检查和种子数据校验均通过，官方桥梁用例、实时 MCP 用例及 Tier 1 的 96 项检查也通过。

原验收脚本运行至退出，退出码为 `1`。181 项中 158 项通过、15 项失败，另有 8 项在末组首项失败后按原串行设置未执行。剩余问题主要集中在登录与项目、水务首切片、页面渲染及案例断言。153 继续承担发布。

| 位置 | 职责 |
| --- | --- |
| 团队私有 Git、云开发机 | Git 保存代码、锁文件、配置样例和测试资料清单。云机使用独立数据库、对象存储、MQTT、密钥和临时卷开发测试。UI 变更继续在原 MagicPath 项目先设计。 |
| 私有镜像仓库、Cloudflare R2 | 镜像仓库按不可覆盖的版本发布已验收镜像并记录 OCI 摘要。R2 私有桶用于获准上云的模型、GIS 测试资料和交付归档，按对象版本及 SHA-256 还原。开发、制品上传和发布机读取分别授权。第三方云机按其供应商单独计费，R2 的赠金以本账户权益为准。[私有镜像与摘要拉取](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-container-registry) · [R2 访问凭据](https://developers.cloudflare.com/r2/api/tokens/) · [创业计划](https://www.cloudflare.com/startups/) |
| `192.168.2.153` | 同一台主机上的 `is3-poc-staging` 用于候选版本验收，入口为 `127.0.0.1:28480`。`is3-poc-platform` 承载现有试运行发布，通过 `https://is3.ontobase.ai` 和既有 13B/443 访问。两套环境沿用各自卷、配置和会话。发布机从内网管理通道发起出站拉取，开发机无需直连发布数据库或 Docker。[隔离测试 Compose](deploy/cloudflare/compose.staging.yml) · [入口规则](deploy/nginx/is3.ontobase.ai.13b-public.conf) |

### 日常构建与发布

**2026-12-04 发布预检记录。** 本地核对时，三份现行案例包的实际字节摘要与登记值相符。总预检首先在 WATER 处失败，`verify.py` 要求版本为 `2-<摘要前12位>`，制包器和三份现行案例包使用 `3-<摘要前12位>`。`deploy-153.sh --check` 复用同一校验器。发布前须对齐包格式、版本及摘要校验，并重新运行完整验证。[版本校验](verify.py) · [制包逻辑](scripts/build-case-guides-data.py) · [发布预检](scripts/deploy-153.sh)

下例在准备好的 **云机干净检出**中用 Bash 执行。先建好可写的持久制品目录并设置 `IS3_RELEASE_ROOT`，准备三案例数据并设置 `IS3_E2E_OFFICIAL_CASE_ROOT`。新机器先拉取 Compose 中三个直接使用的上游镜像，再用项目脚本构建和验收。每个候选都有独立的镜像前缀和证据目录。

```bash
set -euo pipefail
: "${IS3_RELEASE_ROOT:?请设置持久制品目录}"
: "${IS3_E2E_OFFICIAL_CASE_ROOT:?请设置已还原的三案例目录}"
test -d "$IS3_E2E_OFFICIAL_CASE_ROOT"
export IS3_RELEASE_ID="$(git rev-parse --short=12 HEAD)-$(date -u +%Y%m%d%H%M%S)"
export IS3_E2E_IMAGE_PROJECT="is3-build-$IS3_RELEASE_ID"
export IS3_E2E_EVIDENCE_DIR="$IS3_RELEASE_ROOT/$IS3_RELEASE_ID"
mkdir "$IS3_E2E_EVIDENCE_DIR"
export DOCKER_DEFAULT_PLATFORM=linux/amd64 IS3_E2E_EXPECT_PLATFORM=linux/amd64
docker version --format '{{.Server.Os}}/{{.Server.Arch}} API {{.Server.APIVersion}}'
docker compose version
bash scripts/deploy-153.sh --check
docker compose -f docker-compose.poc.yml pull stub-s3-seaweed valkey-bus mosquitto-mqtt
IS3_E2E_NO_BUILD=0 bash scripts/e2e-verify-all.sh
test -s "$IS3_E2E_EVIDENCE_DIR/local-images.tsv"
```

1. **形成候选。** 从 `local-images.tsv` 取通过验收的本地镜像 ID，用同一发行号标记、推入私有 OCI 仓库。发行清单记录 Git 提交、目标架构、各服务镜像仓库摘要、测试时的镜像配置 ID、Compose/挂载版本、资产清单和回退版本。使用受保护的发布任务归档该清单。R2 可另存完整包 `bundle.json` 和 `images.tar.gz`。现有打包工具使用固定的 `:latest` 导入别名，遇到不同镜像会拒绝覆盖，适用于空引擎装载和灾备核验。现有主机的常规更新使用上述版本化 OCI 镜像。[打包与校验工具](scripts/package-153-images.py)
2. **在 153 验候选。** 先记录两套栈的运行镜像 ID、卷、当前配置和站点摘要。由 153 用只读凭据按 `仓库@sha256:摘要` 拉取，核对配置 ID 后给同一镜像加隔离栈所需的本地版本标签。沿用 `/opt/is3-poc-staging/.stage.env` 和两份 Compose 文件，把受影响服务的发行号记入测试配置。只更新相应服务，使用 `--no-build --pull never --wait`；若更新 Web，同步更新共用该镜像的 `is3-staging-ingress`。在该机核对登录、受影响业务、资产读取、服务就绪及实际镜像 ID。
3. **晋级到发布栈。** 用现有发布流程将已通过测试的**同一仓库摘要**映射到 `is3-poc-platform` 的版本标签，保留目标栈自身的回环端口、Secure Cookie、签名密钥和数据卷。数据库变更先做可恢复的备份。完成后分别从内外网登录原域名，复验变更业务与 13B 范围，并核对同机其他服务的状态。首次可在现有基线版本上做一轮等版本演练；普通应用升级沿用本文末尾的常规更新流程。
4. **回退及自动化。** 首轮实测从候选切回先前记录的镜像摘要、配置和资产引用。数据库按该发行对应的迁移回退方案处理，保留切换后新增业务数据。确认手工流程可重放后，可以在 153 增设限权拉取任务，只读取受保护发行清单。现有 SSH、Docker API、PostgreSQL 和 MQTT 维持在管理网或服务网络中。若需远程管理云开发机，可给开发机单独配置 Cloudflare Access/Tunnel。[Tunnel 连接方式](https://developers.cloudflare.com/tunnel/)

以单独更新 Web 为例，目标机先按发行清单拉取镜像、比对配置 ID，给它加上 `is3-poc-staging-is3-web:<候选发行号>` 的本地标签。备份原绑定，将 `.stage.env` 中的 `IS3_STAGE_WEB_RELEASE` 指向该发行号。下面的 Bash 命令只操作隔离测试栈，清除调用方的同名变量，以受保护的环境文件为准。

```bash
set -euo pipefail
cd /opt/is3-poc-staging
stage=(docker compose -p is3-poc-staging --env-file .stage.env
  -f docker-compose.poc.yml -f deploy/cloudflare/compose.staging.yml)
env -i PATH="$PATH" "${stage[@]}" config --quiet
env -i PATH="$PATH" "${stage[@]}" up -d --no-build --pull never --no-deps --wait is3-web is3-staging-ingress
curl --fail --silent --show-error -o /dev/null -H 'Host: is3-test.ontobase.ai' http://127.0.0.1:28480/login
```

登录页检查之后，用测试账号实走本次变更的业务。回退该 Web 版本时恢复先前的 `IS3_STAGE_WEB_RELEASE` 并重复上述命令。涉及 API 或数据库的版本需同时核对相应服务及迁移记录。

## Gate-Init 资料自检

从本目录执行：

```bash
python3 verify.py
python3 ../同济两新项目/深化设计/测试数据集-三大验证案例/verify_three_cases.py
```

## Step 0 编译与生成

使用 JDK 21、Maven、Python 3.11 或更新版本、Node.js 和 Docker Compose。pnpm 版本与前端 Dockerfile 一致，使用 10.11.0。

```bash
pnpm install --frozen-lockfile
java -version
mvn -B -f services/is3-base-java/pom.xml generate-sources test-compile
pnpm --filter is3-web typecheck
docker compose -f docker-compose.poc.yml config -q
```

Java 构建使用 JDK 21。Maven 在 `generate-sources` 生成 Spring 接口与 Record。前端的 `generate` 使用同一平台契约生成 TypeScript 类型。V1 在运行时映射附件 SQL。V2 按 PostgreSQL 16 启用 PostGIS、TimescaleDB Apache-2.0 版本及 Apache AGE。

## Step 1 权限、幂等与队列

为集成测试指定本机隔离 PostgreSQL 实例。通过环境提供 `IS3_TEST_JDBC_URL`、`IS3_TEST_DB_USER` 和 `IS3_TEST_DB_PASSWORD`。测试在各自新建的 schema 中执行 V1 和 V3，结束后清理。验收时应核对数据库测试的跳过数为 0。

```bash
mvn -B -f services/is3-base-java/pom.xml test '-Dtest=*GuardTest,*IdempotencyTest,DemoClockTest,WorkQueueLeaseWorkerTest,HttpCommandExecutorTest'
```

本地运行时通过 `IS3_SESSION_SIGNING_KEY_BASE64` 提供至少 32 字节的签名密钥（Base64 编码）。`IS3_DEMO_CLOCK` 或请求头 `X-Demo-Clock` 仅在 `IS3_MODE=sandbox` 生效，审计、会话有效期和队列租约均使用服务端 UTC 时间。

浏览器使用 `/login` 和 HttpOnly 会话 Cookie。开发验收可经环境变量 `IS3_AUTH_SEED_PASSWORD` 初始化预置账号，并用 `IS3_AUTH_SHOW_TEST_ACCOUNTS=true` 显示账号快捷填入。生产使用专门开通的账号以及 `IS3_AUTH_COOKIE_SECURE=true`。SSO 页签在开发环境可验证签名模拟登录，学校或企业身份提供方需要实联配置。

预置账号支持邮箱以及短用户名 `admin`、`data`、`iot`、`research`、`duty`、`authorizer`、`field`、`viewer`、`worker`、`adapter` 和 `assistant`。`admin` 是系统集成师的别名，权限与原账号一致。试用口令默认至少 12 字符。本机回环演示可使用至少 6 字符的口令。以 `IS3_SITE=fixed`、`IS3_MODE=sandbox` 运行的固定端可显式设置 `IS3_AUTH_ALLOW_SHORT_TEST_PASSWORD=true`，允许至少 6 字符的试用口令。通过受限环境文件提供 `IS3_AUTH_SEED_PASSWORD`，更新后原试用账号会话失效。

受控沙箱环境可为自动化集成签发短期会话。先按上段通过环境提供同一签名密钥，再为指定项目、身份和对象签发，并由测试进程直接读取凭据文件。`--all-objects` 仅用于显式授予同项目全对象范围的模拟账号。

```bash
IS3_MODE=sandbox python3 scripts/issue-sandbox-session.py \
  --project PRJ-SHATIN --principal demo-data --role data --object ENT-01 --object PT-01 \
  --output /tmp/is3-demo-data.session
```

## Step 12 本地验收

使用本机 Docker Compose 2.24.4 或更新版本及已安装的 Chrome。验收脚本建立独立的固定端和车载 Compose 项目，使用真实测试账号完成浏览器登录，并以各工程独立的短期签名会话验证受控 API。脚本在 API 健康且六项官方案例资产按项目入库后启动相关浏览器用例。车载端只在桥梁验收期间启动。所有服务绑定回环地址，官方数据只读挂载。文件篡改回归写入本轮样本副本，结束时清理这两套临时容器和卷。

```bash
python3 verify.py
bash scripts/e2e-verify-all.sh
```

运行输出会打印证据目录路径。目录中包含北入口浏览器回归、96 项主题语言矩阵、24 页动作、三个独立案例和五项负向回归。已有本机验收镜像时，可通过 `IS3_E2E_NO_BUILD=1` 复用它们，镜像前缀由 `IS3_E2E_IMAGE_PROJECT` 指定。每次验收创建新数据库，镜像仍需与当次待验证源码一致。`IS3_E2E_OFFICIAL_CASE_ROOT` 可指定官方数据目录。

## Step 13A 受限试部署

本地发布预检运行 `bash scripts/deploy-153.sh --check`。取得 13A 授权后，在已确认的测试主机上执行 `--apply-13a`。预先装入与测试主机架构一致的十个固定端镜像，镜像名以 `docker compose -p is3-poc-platform -f docker-compose.poc.yml -f deploy/compose.step13a.yml config --images` 为准。平台模型与工作簿默认从 `/opt/is3-poc-platform/official-cases` 只读挂载。可以通过 `IS3_OFFICIAL_CASE_DIR` 指定实际的预置目录。通过环境或有访问限制的 Compose 环境文件提供模拟签名密钥、数据库密码及专业算子令牌。

每次发布先用 `uname -m` 和 `docker version --format '{{.Server.Os}}/{{.Server.Arch}}'` 核对目的主机。已确认 `192.168.2.153` 使用 `linux/amd64`。优先用独立的 Linux x86 构建机或 CI。Apple Silicon 可在隔离的 Docker 环境中使用 Buildx，构建时显式指定 `--platform linux/amd64`，并用同一参数拉取 Compose 中的基础设施镜像。对应的 Step 12 验收运行如下，`RELEASE_IMAGE_PREFIX` 和 `RELEASE_EVIDENCE_DIR` 分别取本次构建前缀和新证据目录。

```bash
DOCKER_DEFAULT_PLATFORM=linux/amd64 IS3_E2E_EXPECT_PLATFORM=linux/amd64 \
  IS3_E2E_NO_BUILD=1 IS3_E2E_IMAGE_PROJECT="$RELEASE_IMAGE_PREFIX" \
  IS3_E2E_EVIDENCE_DIR="$RELEASE_EVIDENCE_DIR" bash scripts/e2e-verify-all.sh
```

验收通过后，以证据目录下的 `local-images.tsv` 打包，打包命令使用同一 `--source-prefix`。测试机负责装载、启动和提供试用入口。共享 Nginx 使用独立的内网 8443 站点，发布前后复核既有虚拟主机和 17 个容器的基线。

在完成镜像验证的开发机或 CI 使用 `python3 scripts/package-153-images.py pack --platform PLATFORM --source-prefix "$RELEASE_IMAGE_PREFIX" --evidence IMAGE_RECORD --output BUNDLE_DIR`。按平台读取镜像清单需要 Docker API 1.49 或更新版本。平台和镜像记录须对应已验收的同一批镜像。镜像包内全部采用 `is3-poc-platform-…:latest` 标签。使用 `verify BUNDLE_DIR` 可离线核对压缩档、镜像清单和架构。获 13A 授权后，使用 `load BUNDLE_DIR --expected-sha256 SHA256` 在测试机的本地 Docker 装入归档，其中 SHA-256 取自已归档的验收记录。

浏览器验收在开发机或 CI 运行。通过 SSH 回环转发固定端 28380 和 API 就绪端口 28381。固定端启用 Secure Cookie 和同源写入校验，`IS3_WEB_URL` 应指向本轮的回环 HTTPS 代理。代理将请求转往本地的 28380 转发端口，保留浏览器的 `Host` 和 `Origin`。仅为本轮浏览器和 API 测试进程配置信任该回环证书。只做就绪探测的 `IS3_E2E_API_URL` 可使用独立的 HTTP 回环地址。

按固定端实际模拟签名密钥签发协调、草拟、审批的短期会话，分别以私有文件提供给 `IS3_TEST_SESSION_FILE`、`IS3_TEST_DRAFTER_FILE` 和 `IS3_TEST_APPROVER_FILE`。草拟与审批使用独立身份。桥梁和四平路分别以 `IS3_TEST_BRIDGE_SESSION_FILE` 和 `IS3_TEST_ENERGY_SESSION_FILE` 提供工程凭据。独立试用数据库和开发机车载实例由环境变量 `IS3_AUTH_SEED_PASSWORD` 初始化浏览器验收账号。

`IS3_E2E_TRIAL_DRIVER` 指向开发机上的可执行脚本。它将接收的单个操作转发给已授权测试机上的 `deploy-153.sh --trial-op --approval-ref REF --trial-dir DIR --operation NAME`，其中 `REF` 和 `DIR` 属于本次试部署。操作限定为固定 Java API 启停和三项只读证据查询。车载端在开发机运行，可采用下列准备方式。

```bash
export IS3_TRIAL_VEHICLE_STATE_DIR="$(mktemp -d)"
export IS3_TEST_VEHICLE_URL=http://127.0.0.1:28580
export IS3_TEST_VEHICLE_FILE="$IS3_TRIAL_VEHICLE_STATE_DIR/vehicle.session"
export IS3_E2E_VEHICLE_DRIVER="$PWD/scripts/trial-vehicle-local.sh"
"$IS3_E2E_VEHICLE_DRIVER" prepare
```

`prepare` 只签发独立车载会话。验收脚本在桥梁案例开始时启动本地车载栈，收尾时删除该临时栈和它的卷。

```bash
bash scripts/e2e-verify-trial.sh --approval-ref REF --trial-id trial.A1b2C3d4
```

将试部署 ID 替换为 `--apply-13a` 实际返回的目录名。浏览器完成北入口回归和三个正式案例后，脚本生成 `trial-report.json`。测试机的 `--verify-13a` 核对报告归属和四项通过结果，并重新读取固定端场景、车载批次及回执证据，记录既有 17 个容器的状态及读请求耗时前后差值。

## Step 13B 公网验收

`bash scripts/e2e-online-verify.sh` 离线列出反向探测请求。使用 `--loopback-url` 可测试开发机的隔离网关。

13A 已验收且取得独立的 13B 公网放行与旧站切换批准后，测试机上的 `deploy-153.sh --apply-13b` 使用同一试部署记录、两份独立批准引用和获准样本声明。脚本核对原有 iS3 同域站点与 13A 基线完全一致，备份旧站，然后切换默认 HTTPS 443。443 公网和内网的 `/poc/v1/` 平台读取统一按登录会话、岗位与当前工程授权。非读取操作继续执行该入口既有规则。13A 的 8443 附加站点用作受限试用和回退。

内网 DNS 将 `is3.ontobase.ai` 解析为 `192.168.2.153`，有系统代理的设备可以对此域名使用内网直连。公网沿用已核实的 Cloudflare 路由。两侧都通过 `https://is3.ontobase.ai` 访问。

```bash
bash scripts/e2e-online-verify.sh --live PUBLIC_REF --trial-id trial.A1b2C3d4 \
  --prior-approval TRIAL_REF --viewer-token-file VIEWER_SESSION \
  --samples-file APPROVED_SAMPLES --report-file OUTPUT_REPORT
```

获准样本声明包含 `runId`、`resultId`、`sceneId`、`sceneVersion`、`assetId`、`assetVersion`、`assetBytes` 和 `assetSha256`，与申请公网放行时保存的声明一致。公网 443 核对首页、静态入口、带鉴权样本读取、匿名拒绝和受限写入及内部路径。公网 8443 同时核对禁止路径，覆盖 Cloudflare 转到 443 的情形。首次切换的成功报告由 `deploy-153.sh --verify-13b` 记录。后续更新以对应发布的内公网验收及回退记录为准。

## 三案例空间资料

用顶栏选择工程，再在「坐标基准」或「模型配准」打开「查看原模型」「查看正射地图」和「查看地形」。浏览器从当前工程的资产目录读取视图。沙田保留工程地图和 DEMO-Z 入口断面，公开三维地形另用 HKPD。桥梁和四平路使用公开 GLO-30 DSM，为工程模型提供独立的地理参照。

运行以下命令可用已归档的公开 GIS 源文件重建预览输入。Python 环境需安装 NumPy、Rasterio、Shapely 和 Pillow。输出应与 `samples/project-assets.json` 中的大小和摘要核对。

```bash
python3 scripts/prepare-case-spatial.py \
  ../todo/UI重构与登录及多项目架构升级_20261125/公开GIS参考样本 \
  /tmp/is3-case-spatial-check
diff -qr samples/files/case-spatial /tmp/is3-case-spatial-check
python3 verify.py
```

### 沙田 Cesium 合成视图

「场景装配」和「综合态势」的内置引擎读取沙田公开航空影像、5 m 地貌高程和周边建筑白模。进入页面时可以用「地球全景」拉远，用「回到沙田」恢复项目视点。地理图层接自已登记的项目资产。自然地球底图随 Cesium 前端包部署，运行时通过同一站点读取。

用已归档瓦片与地貌数据生成新的 WGS84 影像和高程文件。版本已发布的资产沿用原摘要。

```bash
is3_shatin_src=../todo/UI重构与登录及多项目架构升级_20261125/公开GIS参考样本/01-沙田
python3 scripts/prepare-shatin-globe.py "$is3_shatin_src" "$is3_shatin_src/航空影像16级" /tmp/is3-shatin-globe-check
cmp /tmp/is3-shatin-globe-check/globe.json samples/files/case-spatial/shatin/globe.json
cmp /tmp/is3-shatin-globe-check/aerial-wgs84.webp samples/files/case-spatial/shatin/aerial-wgs84.webp
python3 verify.py
```

## 已上线版本的常规应用更新

账号、界面等应用改动通过相关验证后，在现有试部署中升级受影响的 `linux/amd64` 服务。更新与回退均使用 `deploy-153.sh` 中 `require_authorized_target` 设置的固定端运行参数，包括 `IS3_MODE=sandbox`、`IS3_AUTH_COOKIE_SECURE=true` 和回环端口。应用数据库迁移前保留可验证的一致性备份与旧镜像标记。发布后确认原域名的内外网登录、涉及的业务路径和 13B 公网访问边界，并在交付记录中登记镜像、验收证据与回退点。
