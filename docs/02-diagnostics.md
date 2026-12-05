# 诊断字段说明

`/data/misc/wandertrace/status.json`（模块写入，0644 时 App 可直读，否则走 su）：

| 字段 | 含义 |
| --- | --- |
| `moduleVersionCode` | 模块版本号，必须 ≥ APK 的 versionCode，否则需要重启 |
| `sensor.channels` / `handles` | 当前活跃的 sensor 连接数 / 注册的 handle 数 |
| `sensor.cadence` | 当前实际下发的步频（含抖动，180±20 区间摆动） |
| `sensor.counter` | 累计步数（每次 system_server 启动从 0 开始） |
| `sensor.sentEvents` | 累计下发事件数 |
| `sensor.retryWrites` | 写入遇到 EAGAIN 的次数（持续增长 = 对方没在读） |
| `sensor.droppedEvents` | 队列溢出丢弃数 |
| `sensor.calls` | 最近 24 次传感器 activate/deactivate：`u`=uid, `h`=handle, `t`=类型, `a`=1 开 0 关 |
| `sensor.conns[].uid` | 连接所属 uid（分身是多用户 uid，形如 `99910357`） |
| `sensor.conns[].ht` | 该连接订阅的传感器类型（十进制拼接，单 handle 时即类型本身） |
| `sensor.conns[].hd` | 抽样 handle |
| `sensor.conns[].rk` | 优先级：3 = 带 step counter，2 = 带 step detector，1 = 其他 |
| `sensor.conns[].sent` | 该连接累计下发事件数 |
| `sensor.conns[].sel` | 该连接是否被选为该 uid 的主投递目标 |
| `sensor.conns[].q` | BitTube 未读字节数，长期贴着 0 说明对方一直在读 |

## 常见判断

- `sel:1` 且 15 秒内 `sent` 增量 ≈ 步频/4 → 投递正常
- 增量是步数的 5–9 倍 → 一条连接内多个 step handle 被重复发送（旧版问题）
- `q` 持续增长 → App 被冻结或没读传感器，事件堆在管道里
- `calls` 里出现未知 `t` 且 `ht` 里没有 → 该传感器类型还没纳入接管范围
