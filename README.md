# MyTherapy

MyTherapy 是一套用于 Android 手机和 Wear OS 手表的用药提醒与记录应用。

## 主要功能

### 手机端

- 创建**用药计划**，设置剂量、服药时间和重复周期。按剂次确认服药、跳过或延后，并处理服药后的复核提醒。
- 按**用药账户**管理计划和记录。查看药品库存及库存变化，设置低库存提醒。
- 记录**健康日记和检验结果**，查看检验趋势、服药依从率和连续服药天数。
- 导入用药归档、完整数据 CSV 或应用备份。支持**导出**完整数据 CSV、选定检验项目的 CSV 和完整 ZIP 备份。

### 手表端

- 使用最近同步的计划**离线提醒服药和复核**。手机离线时可在表上确认、跳过或延迟，操作会在恢复连接后同步。
- 在手机设置中开启**「同时提醒」**后，手机和手表各自提醒。关闭后，手表会在无法确认手机可达时启用本地提醒。
- 手表设为静音或仅震动时，服药提醒**只震动**。从手表首页进入「设置 → 连接与提醒 → 设置提醒通知」，可以单独静音「服药提醒」。关闭应用通知后，本地闹钟仍可震动。若系统勿扰策略禁止闹钟，提醒会跳过震动。

## 项目模块

| 模块 | 用途 | 最低 Android API |
| --- | --- | --- |
| `:app` | Android 手机应用 | 24 |
| `:wear` | Wear OS 手表应用 | 30 |
| `:companion` | 两端共享的提醒调度和配对同步逻辑 | 24 |

## 构建

- 使用 JDK 17 构建和运行单元测试。命令行使用 `JAVA_HOME`，Android Studio 使用项目的 Gradle JDK 设置。
- 在 SDK Manager 中安装 Android SDK Platform 33 和 SDK Build-Tools 30.0.3。将 `ANDROID_HOME` 指向 SDK 目录，也可以在仓库根目录的 `local.properties` 中设置 `sdk.dir`。
- 仓库通过 Gradle Wrapper 使用 Gradle 7.5，Android Gradle Plugin 固定为 7.4.0。首次构建需要联网下载工具和依赖。 [AGP 7.4 兼容性说明](https://developer.android.com/build/releases/agp-7-4-0-release-notes#compatibility)

在仓库根目录执行对应平台的命令。

### Windows PowerShell

```powershell
.\gradlew.bat :app:assembleDebug :wear:assembleDebug
```

### macOS 和 Linux

```sh
sh ./gradlew :app:assembleDebug :wear:assembleDebug
```

| 安装目标 | Debug APK |
| --- | --- |
| 手机 | `app/build/outputs/apk/debug/app-debug.apk` |
| 手表 | `wear/build/outputs/apk/debug/wear-debug.apk` |

## 安装与配对

手机和手表应先完成系统配对。将两个 APK 分别安装到对应设备。两端应用 ID 都是 `medichine.mediacationalert.mytherapy`，配对同步需要两端使用同一签名证书。 [Wear OS Data Layer 签名要求](https://developer.android.com/training/wearables/data/overview)

如果使用 ADB 安装，先通过 `adb devices -l` 查出手机和手表的设备序列号，再替换下列命令中的 `PHONE_SERIAL` 与 `WATCH_SERIAL`。

```sh
adb -s PHONE_SERIAL install -r app/build/outputs/apk/debug/app-debug.apk
adb -s WATCH_SERIAL install -r wear/build/outputs/apk/debug/wear-debug.apk
```

1. 在手机 MyTherapy 选择要同步的用药账户，打开「账户信息 → 设置 → 配对手表」，选择目标手表并发起配对。
2. 在手表打开 MyTherapy，核对两端的配对码和用药账户，在手表上确认。
3. 需要弹窗时，在系统设置中允许 MyTherapy 发送通知。应用提示「允许准时提醒」时，可进入系统的闹钟设置授权。

## 单元测试

手机端、手表端和共享模块的 JVM 单元测试可通过 Gradle 一起运行。

```powershell
.\gradlew.bat :app:testDebugUnitTest :wear:testDebugUnitTest :companion:testDebugUnitTest
```

```sh
sh ./gradlew :app:testDebugUnitTest :wear:testDebugUnitTest :companion:testDebugUnitTest
```
