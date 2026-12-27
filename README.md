# VMillet

面向 **vivo OriginOS** 官方后台冻结（fast_freezer / 墓碑）机制的 LSPosed 控制与统计面板。

VMillet 是 [XMillet](https://github.com/univers629/XMillet) 的 vivo 移植版（GPLv3，保留原项目版权与许可）。
XMillet 的冻结闸门、统计、Doze/广播治理、UI 与 IPC 架构保留；所有小米私有 Hook 点位
（GreezeManagerService / AurogonImmobulusMode / com.miui.powerkeeper）替换为 vivo-services.jar 的
`com.vivo.services.freezer.*` 冻结栈。

## 适配的 vivo 冻结栈（OriginOS 7 / Android 17）

- `com.vivo.services.freezer.FreezerManager`：`freeze / forceFreeze / freezeProcess / thaw / forceThaw / thawProcess`
- `com.vivo.services.freezer.FreezeRecord`：`doFreeze / doThaw`（`isFrozen` / `thawReason` / `frozenPids` 等记录字段）
- `com.vivo.services.freezer.FreezerHandle$Owner`：`SUPERVISOR / TEST / FAST / PEM / RMS / SCENE`
- `com.android.server.am.*` AOSP 通用入口：DeviceIdleController / BroadcastSkipPolicy / AlarmManagerService /
  JobSchedulerService / OomAdjuster / CachedAppOptimizer / ActiveServices / Autofill / BatteryStatsService 等
- `com.vivo.services.rms.RmsKillingSkipServer`：查杀跳过闸门
- `com.vivo.services.rms.appmng.AppManager`：进程状态（`ProcessInfo.isVisible/hasFgService`）

## 作用域

只需要 **系统框架 (`system`)**。vivo 冻结器运行在 system_server 内，不需要额外作用域。

## 构建

需要 JDK 21 与 Android SDK Platform 37.2（compileSdk 37 / minor 2）、Build-Tools 37.0.0。

```bash
./gradlew :app:assembleDebug
```

## 许可

GPLv3（继承自 XMillet）。原项目：<https://github.com/univers629/XMillet>
