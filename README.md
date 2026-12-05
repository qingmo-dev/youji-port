# 游迹 · 免编译改造包（youji-port）

> 作者：**清墨** · 仓库：https://github.com/qingmo-dev/youji-port

在 [WanderTrace](https://github.com/zsnmsl/WanderTrace) 之上做的一整套增强，可直接打补丁到已有 APK，
**不需要重新编译整个 App**。

核心原则：**所有改动都不注入被模拟的第三方 App 进程**。
定位与步频全部在 `system_server`（LSPosed 模块 + 原生 hook）这一侧完成，
因此不会触发支付宝、微信这类应用的注入检测。

---

## 功能

### 定位
- 单点模拟 / 路线模拟（内置环操场固定路线，96 点闭环）
- 速度、随机幅度、配速上限（女 ≤4'00"/km，男 ≤3'00"/km）
- 路线内缩 0–6 米：把路线整体朝中心等比收缩，提高电子围栏命中率
- 轨迹自然度三档：慢跑 / 快跑 / 骑行（定位精度、GPS 抖动、速度随机）

### 步频（原生层）
- 按连接**订阅的传感器类型**挑选投递目标：`step counter(19) > step detector(18) > 其他`
- 每连接每步只发一条事件，避免消费方重复累加（旧实现会放大 5–32 倍）
- 对同时订阅 `ACCELEROMETER(1)` / `LINEAR_ACCELERATION(10)` 的连接合成 3 Hz 正弦波形，
  App 自己用加速度算步频时也能得出正确值；真实数据照常透传，只做叠加
- 步频抖动 165–200 步/分，模拟真实跑动
- uid 白名单：只给指定 App 投递，避免其它应用跟着涨步数
- 运行时调参：`override.txt` 可临时固定步频或全局开启波形，用于对照实验

### 界面
- 卫星图默认、男生/女生配速置顶、圆角卡片 + 圆角浮动 dock、内容区底部渐隐
- 自动化卡片：目标距离/时长自动停止、实况面板（已跑/配速/剩余）、成绩历史（最近 30 条）、
  路线预设（命名保存/载入）、配置导出导入（JSON 走剪贴板）
- 一键导出诊断：把 `config.json` + `status.json` + 机型信息打包，复制到剪贴板并落盘
- 模块版本自检：模块版本落后于 APK 时，界面红字提示「需要重启」

---

## 原理

```
┌─────────────────────────────┐
│ 游迹 App（普通应用）         │  只写 /data/misc/wandertrace/config.json
│ · UI / 路线 / 参数           │  通过 ROOT 写入，不参与任何注入
└──────────────┬──────────────┘
               │ config.json（坐标、速度、步频、起始时间）
┌──────────────▼──────────────┐
│ system_server（LSPosed 模块）│
│ · 定位：hook 位置服务返回    │
│ · 步频：hook libsensorservice │ → BitTube → 目标 App 的传感器队列
│   · SensorDevice::activate   │
│   · BitTube::write           │
└─────────────────────────────┘
```

关键设计：位置不在进程间每秒推送，而是「配置 + 起始时间 + 速度」在各进程内各自解析，
所以无论多少进程在跑，坐标都严格同步。

原生层通过 `writeHook` 拦下真实传感器数据、按需替换为合成事件；`activateHook` 记录每条
`ISensorEventConnection` 订阅了哪些 handle，才能知道「这条连接到底在听什么传感器」。

---

## 目录

| 路径 | 内容 |
| --- | --- |
| `native/wander_native.cpp` | 原生层完整实现（连接挑选、步频投递、波形合成、白名单、诊断） |
| `app/Pro.java` | 自动化卡片：自动停止、实况、内缩、自然度、历史、预设、导入导出、白名单、自检 |
| `app/DiagExport.java` | 一键导出诊断 |
| `app/MapCenterView.java` | 极简选点准心 |
| `tools/build-port.sh` | 一键构建流水线 |
| `docs/` | 改造总览、功能说明、诊断字段、常见问题 |

`app/` 里的三个类全部通过反射访问 `MainActivity` / `Config`，不依赖任何被修改过的 smali，
因此可以直接 `javac` + `d8` 编译进任意一版上游包里。

---

## 构建

前置：JDK 17+、apktool、Android SDK build-tools、Android NDK、一份 keystore。

```bash
# 1. 原生层
cmake -S native -B build \
  -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=27 -DCMAKE_BUILD_TYPE=Release
cmake --build build -j --target wander_native

# 2. Java 增强类
javac -encoding UTF-8 -source 8 -target 8 -cp $ANDROID_JAR -d classes app/*.java
d8 --min-api 27 --lib $ANDROID_JAR --output dex classes/com/wandertrace/*.class
# 反汇编成 smali，放进 apktool 工程的 smali/com/wandertrace/

# 3. 打包签名
tools/build-port.sh <apktool工程> build/libwander_native.so my.jks myalias
```

⚠️ apktool 重新打包会丢掉 `META-INF/xposed/{java_init.list,module.prop,scope.list}`，
必须从原始 APK 补回，否则 LSPosed 认不出模块 —— `build-port.sh` 已自动处理。

---

## 诊断

`/data/misc/wandertrace/status.json` 里有完整的运行时信息：
`conns[].ht`（连接订阅的传感器类型）、`rk`（优先级）、`sel`（是否被选中）、
`sent`（已投递事件数）、`q`（BitTube 未读字节）、`calls`（最近 24 次 activate 记录）。

字段含义与判读方法见 [`docs/02-diagnostics.md`](docs/02-diagnostics.md)。

---

## 致谢与许可

- 上游：[zsnmsl/WanderTrace](https://github.com/zsnmsl/WanderTrace)（GPLv3）
- 原生 hook 使用 [Dobby](https://github.com/jmpews/Dobby)
- 本项目同样以 **GPLv3** 发布，见 [`LICENSE`](LICENSE)

## 免责声明

仅供**本机调试、运动数据复盘与教学研究**。请勿用于伪造他人运动记录、骗取活动奖励，
或任何违反平台规则与法律法规的用途。使用产生的后果由使用者自行承担。
