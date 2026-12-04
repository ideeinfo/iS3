# iS3 物联采集网关

概念验证支持 Mosquitto MQTT 和受控 NDJSON 回放。MQTT 接收平台 `Raw` 形状的报文，按网关环境标注项目、站点、网关编号和接收时间，再转发给 Python 管控服务。Python 仅转发项目中已上线任务的 MQTT Topic。Modbus、光纤解调、现场串口及采购驱动仍需以授权源码和设备实联验收。

```bash
IS3_SITE=vehicle is3-gateway --print-frames samples/telemetry.ndjson
IS3_GATEWAY_SPOOL=/var/lib/is3-gateway is3-gateway --replay samples/telemetry.ndjson
```

`--print-frames` 只打印内部帧。`--replay` 把报文写入本地缓冲并尝试交付。容器默认运行 `--mqtt`。在物联接入页登记监听任务的代理主机、端口和主题。MQTT 代理确认订阅后，任务显示在线。`IS3_IOT_PROJECT_ID`、`IS3_SITE` 与 `IS3_GATEWAY_ID` 应按固定端或车载端配置。`RING_BUFFER_MB` 的上限为 128 MiB。网关在上游不可用时保留待交付帧，超过容量时从最旧帧开始淘汰。部署时为 `IS3_GATEWAY_SPOOL` 挂载独立持久卷。

网关和 Python 服务共用 `IS3_MQTT_CONTROL_DIR` 指定的私有卷。Python 读取本站工程的启用任务，并回写网关的订阅回执。Python 使用 `MQTT_BROKER_URL` 登记本站代理，`IS3_MQTT_ALLOWED_BROKERS` 可配置更多代理，以逗号分隔各个 `mqtt://主机:端口` 地址。停用任务会撤销相应订阅，工程主题支持 MQTT 的 `+` 和 `#` 通配符。

`PY_CONTROL_URL` 指向内部 Python `/internal/v1`。Python 通过自身 `PG*` 连接查询在线任务，并用短期 `adapter` 会话将报文提交至已有的平台接口。通过 `IS3_IOT_ADAPTER_TOKEN_FILE` 或 `IS3_IOT_ADAPTER_TOKEN` 供给会话。平台不可达或会话暂不可用时，网关继续保留报文以便重试。
