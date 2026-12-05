# 游迹 · 免编译改造包（port）

这个目录收录了我们对上游 [WanderTrace](https://github.com/zsnmsl/WanderTrace) 做的一整套增强，
以及把 APK 直接打补丁的构建流水线。特点：**所有改动都不进被模拟的 App 进程**，
全部落在 `system_server`（原生层）与游迹自己的界面里，因此不会触发第三方 App 的注入检测。

> 上游采用 GPLv3，本目录同样以 GPLv3 发布。详见仓库根目录 `LICENSE`。

## 目录

| 路径 | 内容 |
| --- | --- |
| `native/wander_native.cpp` | 打过补丁的原生层：连接挑选、步频投递、加速度波形、白名单、诊断 |
| `app/Pro.java` | 自动化增强卡片：目标自动停止、实况面板、路线内缩、自然度、历史、预设、导入导出、白名单、版本自检 |
| `app/DiagExport.java` | 一键导出诊断（读 config.json / status.json，复制到剪贴板并落盘） |
| `app/MapCenterView.java` | 极简选点准心（同色系圆环 + 中心点） |
| `tools/build-port.sh` | 一键构建：apktool 打包 → 注入 .so → 补 `META-INF/xposed` → zipalign → apksigner |
| `docs/` | 功能说明、诊断字段表、常见问题 |

## 原生层改了什么

1. **连接挑选**：同一 uid 可能有多条 `ISensorEventConnection`（App 每个 listener 一条）。
   旧逻辑按「最新」投递，一旦 App 多开一条别的传感器连接就会喂错，表现为步频掉到个位数。
   现在按连接**订阅的传感器类型**排序：`step counter(19) > step detector(18) > 其他`，同档再比新旧。
2. **每连接每步只发一条**：一条连接内部可能注册多个 step handle，按 handle 逐个发会让消费方重复计数
   （实测放大 5–32 倍）。现在每连接每步只投一条。
3. **加速度波形**：App 如果自己用加速度算步频，只给计步事件是不够的。对同时订阅了
   `ACCELEROMETER(1)` / `LINEAR_ACCELERATION(10)` 的连接，按当前步频合成 3 Hz 正弦波形
   （重力 ±2.4 m/s²），真实数据照常透传，只做叠加。
4. **白名单**：`/data/misc/wandertrace/whitelist.txt` 每行一个 uid；文件存在且非空时只给这些 uid 投递。
5. **运行时调参**：`/data/misc/wandertrace/override.txt`
   ```
   cadence=120     # 固定步频，跳过抖动，用于对照实验
   accelall=1      # 加速度波形投给所有 uid（含 OEM 计步服务）
   ```
6. **诊断**：`status.json` 增加 `calls`（最近 24 次传感器 activate 记录）、
   `conns[].ht/hd/rk`（连接订阅的类型 / handle / 优先级）、`conns[].q`（BitTube 未读字节）。

## 构建

前置：JDK、apktool、android build-tools（zipalign / apksigner）、Android NDK（编 .so）、
一份签名用 keystore。

```bash
# 1. 编原生层（或直接用 CI 产物）
cmake -S native -B build -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake \
      -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=27 -DCMAKE_BUILD_TYPE=Release
cmake --build build -j --target wander_native

# 2. Java 增强类
javac -encoding UTF-8 -source 8 -target 8 -cp $ANDROID_JAR -d classes app/*.java
d8 --min-api 27 --lib $ANDROID_JAR --output dex classes/com/wandertrace/*.class
#   → 反汇编成 smali 塞进 apktool 工程的 smali/com/wandertrace/

# 3. 打补丁并签名
tools/build-port.sh <apktool工程目录> <libwander_native.so> <keystore> <alias>
```

关键点：apktool 重新打包会丢掉 `META-INF/xposed/{java_init.list,module.prop,scope.list}`，
必须从上游原始 APK 里补回去，否则 LSPosed 认不出模块。

## 免责声明

仅用于本机调试、运动数据复盘与教学研究。请勿用于伪造他人运动记录、骗取活动奖励或任何违反平台规则、
法律法规的用途。使用产生的后果由使用者自行承担。
