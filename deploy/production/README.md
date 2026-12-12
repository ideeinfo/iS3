# iS3 固定端生产部署

生产编排使用 Java 21、PostgreSQL 16、SeaweedFS、Valkey、Mosquitto、物联网接入节点与空间及分析节点。Web 仅通过回环地址接入同机 TLS 网关，新客户端使用 `/api/v1`，存量 `/poc/v1` 继续按同一项工程、岗位与公网准入策略校验。

## 空环境启动

将仓库中的 `.env.production.example` 复制到运行目录，设置权限 `0600`，并填入数据库、S3、计算节点、空间节点及会话密钥。S3 访问标识及密钥分别至少 16 和 32 字符，使用字母、数字、连字符或下划线。会话密钥为至少 32 字节随机值的 Base64 编码。首次安装需要独立的正式管理员，口令沿用工作台的正式账号规则。第一次成功登录后，从运行环境移除首次账号与口令并重建 API 容器。后续启动使用数据库内的管理账号。

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml \
  up -d --build --wait --wait-timeout 240
python3 scripts/check-deploy-guardrails.py --production
```

首次登录进入初始工作区。固定端网关默认绑定该工作区，接入现场 MQTT 时在环境文件中登记真实的 `IS3_IOT_PROJECT_ID`、`IS3_GATEWAY_ID` 和授权的 broker。已有三个官方工程的固定端升级，额外使用 `legacy-installation.yml` 指向指定的老卷和只读资料。先停用旧实例，再挂载这些卷。

从旧编排接管时，保留已经使用的外部数据源与模型环境变量。Cloudflare 使用 `CF_ACCOUNT_ID`、`CF_API_TOKEN`、`CF_AI_MODEL`，其他渠道沿用平台识别的供应商变量。已存到工作台的数据源和模型设置随数据库迁移。

## 构建和发布

GitHub Actions 对分支及 PR 做契约、编译、端到端与隔离恢复测试。分支发布包包含同一提交的镜像、源码、镜像标识和校验清单。源码验证继续检查随仓库交付的文件，外部官方模型和案例 ZIP 由资料齐备的环境执行全量校验。发布使用已验收的镜像包，运行变量由所在主机单独提供。

```bash
(cd release && sha256sum -c SHA256SUMS)
docker load --input release/is3-images.tar.gz
tar -xzf release/is3-source.tar.gz
cat release/images.env >> .env.production
bash is3/deploy/production/up.sh .env.production
```

在固定端采用经过检查的 `deploy/nginx/is3.ontobase.ai.13b-public.conf` 并执行 `nginx -t` 后重载。首次接管存量环境前保留正在运行的 Compose 项目、网关配置和数据库恢复点。运行 `up.sh` 后同时核对当前镜像标识、公网 443 与内网 443。业务服务保持 3 CPU、8192 MiB 的固定端预算。

## 自动备份与隔离恢复

在生产运行目录构建维护镜像，并将生产源码、环境文件及运行覆盖文件分别绑定为 `/etc/is3/production/current`、`runtime.env` 和 `runtime.yml`。全新安装的覆盖文件可写 `services: {}`。定时器每天北京时间 02:00 触发，最多顺延 10 分钟。一次备份保存同一 PostgreSQL 快照的数据库和资产引用清单、S3 内容及元数据，以及历史上传文件。发布目录在摘要核对完成后一次性落位。

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml --profile maintenance build s3-archive
sudo install -m 0644 deploy/production/is3-backup.{service,timer} /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now is3-backup.timer
sudo systemctl start is3-backup.service
```

演练使用新建的 `is3-restore-*` Compose 项目，目标卷独立于运行系统。PostgreSQL 返回运行态后，对照 Flyway、扩展版本、表计数、S3 对象摘要和元数据。使用指定恢复点接管正式流量前，先验证演练结果并保留当前系统的快照。

```bash
bash deploy/production/restore-drill.sh .env.production \
  /var/backups/is3/20261211T180000Z is3-restore-review01
```

生产挂载了历史只读资料时，随发布点单独保管 `/samples` 与 `/official-cases` 的文件归档和摘要。恢复后按 `legacy-installation.yml` 重新挂载这些资料。技术备份在专用目录生成，保留周期由文件所在主机的容量与管理策略决定。 [TimescaleDB 逻辑备份与恢复](https://www.tigerdata.com/docs/deploy/self-hosted/backup-and-restore/logical-backup)

### 发布与备份完整性

用 `python3 scripts/check-deploy-guardrails.py --render-public` 生成公网配置，提交前与受控站点文件逐行比较。托管 CI 单独启动测试数据库、对象存储和物联服务，运行完整 Maven 测试并逐类核验 Surefire 报告。CI 用合成工作簿和范围读取样本验证导入契约，实物回归在挂载官方资料的完整工作区另行执行。

清单第二版合并主资产、包内文件与离线引用。历史工程需在受限文件 `/etc/is3/production/backup.env` 中设置 `IS3_LIBRARY_ARCHIVE` 指向含 samples 和 official-cases 的独立归档。手工备份和恢复时也需导出该变量。演练可读第一版清单，并在恢复的数据库上重新生成第二版清单核对备份实物。异机副本需另存独立归档及其摘要。备份文件系统达到 85% 或剩余少于 20 GiB 时在服务日志中告警，继续备份，不自动删除历史数据。

### 异机自动接收和容量检查

接收机用现有的严格 SSH 主机校验和非交互密钥访问源主机，使用受信账号和已有主机指纹。接收端需安装 rsync、能读取源库备份格式的 pg_restore、Python 3 和 cryptography。安装过程只在接收端生成独立的 32 字节密钥，权限为 0600。应在单独的安全介质托管该密钥，避免和备份一起损失，切勿将它放入仓库或快照。

```bash
app="$HOME/Library/Application Support/ai.ontobase.is3.backup-pull"
copies="$HOME/Library/Application Support/ai.ontobase.is3.snapshots"
python3 deploy/production/install-backup-agent.py --local-receiver --root "$copies" \
  --host "$IS3_BACKUP_SOURCE" --since "$FIRST_SNAPSHOT_UTC" --library-sha "$LIBRARY_SHA256" \
  --pg-restore "$(command -v pg_restore)"
launchctl print "gui/$(id -u)/ai.ontobase.is3.backup-pull"
cat "$app/status.json"
```

起始时间使用 UTC 快照名，如 `20261212T070400Z`。独立资料库 SHA-256 由已验收的只读归档提供。macOS 当前用户登录、每天 02:40 和每小时执行。Mac 需要登录，运行时要能连通源主机，睡眠或网络中断后在下次执行时补拉。接收端本机盘模式保留最近七个有快照的日期中每天最后一份及最新两份，仅轮换源端仍在且由本任务登记并核对摘要的旧件。独立盘模式省略 `--local-receiver`，须先验证后台任务有挂载卷写权限，独立盘模式不自动删除文件。

每次检查状态时间、最新快照和 verified，超过 28 小时、签名或摘要不符、接收机剩余不足 5 GiB 时排查 `failure.log` 和调度状态。密文损坏时先隔离损坏件并保留现场，再触发同步。源主机 85% 或可用不足 20 GiB 会发出容量告警。用 `df -h /`、`docker buildx du` 和备份目录大小区分构建缓存与业务增长，按授权仅回收闲置源码与普通构建层，另行规划扩容，避免自动清理镜像、备份、卷及缓存挂载。

```bash
umask 077
python3 deploy/production/replicate-backup.py --root "$copies" --key "$app/backup.key" \
  --restore "$SNAPSHOT_UTC" --library-sha "$LIBRARY_SHA256" --dest "$NEW_PRIVATE_DIR" \
  --pg-restore "$(command -v pg_restore)"
export IS3_LIBRARY_ARCHIVE="$NEW_PRIVATE_DIR/official-library.tar.gz"
```

恢复目标须为未占用的新目录。解密认证、数据库目录和全部文件核对通过后，使用上文隔离演练流程，输入 `"$NEW_PRIVATE_DIR/$SNAPSHOT_UTC"`。恢复只使用独立项目、独立卷和内部网络，检查版本、来源、时序及业务摘要，留存脱敏证据后移除本次演练资源和临时明文。
