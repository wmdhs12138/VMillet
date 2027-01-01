# VMillet

面向 **vivo OriginOS** 官方后台冻结（fast_freezer / 墓碑）机制的 LSPosed 控制与统计面板。

VMillet 是独立维护的 vivo 专用移植版，基于 XMillet 的冻结闸门、统计、Doze/广播治理与 UI 架构（GPLv3，保留原项目版权与许可）。
原项目：[XMillet](https://github.com/univers629/XMillet)。

仓库：`https://github.com/wmdhs12138/VMillet`

## 下载与更新

- GitHub Releases：`https://github.com/wmdhs12138/VMillet/releases`
- 模块内置更新检查读取本仓库的 latest release，发布使用带 versionCode 前缀的 tag
  （例如 `1625-1.6.1-vivo.16`），APK 优先选择文件名含 `arm64` 或 `VMillet` 的资产。

## 安装

1. 安装 GitHub Releases 中的 APK。
2. 在 LSPosed / Vector 中启用 VMillet。
3. 作用域至少勾选 `system` 与 `com.vivo.pem`；两个作用域都必需。
4. 软重启或重启系统框架后，打开 VMillet 完成初始化并确认 Hook 覆盖。

适配基线为 OriginOS / Android 17（minSdk 33），需要支持 LibXposed API 102 的框架。
本项目会修改系统冻结、Doze、电池策略与后台唤醒行为，请先在可恢复环境验证并保持备份。
详细适配范围与剩余项见[整体适配报告](docs/vivo-xmillet-parity-report.md)。

## 适配的 vivo 冻结栈（OriginOS / Android 17）

- `com.vivo.services.freezer.FreezerManager`：`freeze / forceFreeze / freezeProcess / thaw / forceThaw / thawProcess`
- `com.vivo.services.freezer.FreezeRecord`：`doFreeze / doThaw`（`isFrozen` / `thawReason` / `frozenPids` 等记录字段）
- `com.vivo.services.freezer.FreezerHandle$Owner`：`SUPERVISOR / TEST / FAST / PEM / RMS / SCENE`
- `com.vivo.services.freezer.FreezeStateSupervisor`：同步 Binder 自动解冻监管
- `android.os.Process#setProcessFrozen`：所有冻结路径的最终落点与统计源
- `com.vivo.services.rms.RmsKillingSkipServer`：查杀跳过闸门
- `com.vivo.services.rms.appmng.AppManager` / `ProcessInfo`：进程可见性与前台服务状态
- AOSP 通用入口：`DeviceIdleController`、`BroadcastSkipPolicy`、`AlarmManagerService`、
  `JobSchedulerService`、`OomAdjuster`、`CachedAppOptimizer`、`ActiveServices`、`Autofill`、
  `BatteryStatsService` 等

## 作用域

需要 **系统框架 (`system`)** 与 **`com.vivo.pem`** 两个作用域。vivo 冻结器运行在 system_server 内；
官方云名单在 system_server 侧读取 UEPP 配置并捕获运行期下发，同时 PEM 的 `FreezeApp`
在自己的进程里读取 `white_list`，屏蔽这份名单需要进入 `com.vivo.pem` 进程。

## 官方云名单

- 只读展示：PEM `FreezeApp` 的 `/freeze`（`white_list` / `unfreeze_list` / `force_freeze_list`）、
  `DozeWhiteAppPlugin` 的云 Doze 名单，以及 system_server 运行期收到的免冻来源
  （`FrozenConfig.updateNonFreezableList` 的 `abe_allowed` / `config_file` 等）；
  另外捕获 `VivoBackgroundActivityController` 通过 ABE 统一配置读取的后台启动白/黑名单
  （`BackgroundActivityWhite` / `BackgroundActivityBlack`，只读）。
- 可选屏蔽：`blockCloudDozeWhitelist` 拦截 `DeviceIdleController` 的 `pem_doze_exempt_list`
  更新；`blockCloudFrozenWhitelist` 同时拦截 system_server 的 `abe_allowed` / `config_file`
  免冻写入，以及 PEM 进程 `FreezeApp` 内存中的 `white_list`（VP2）。两个开关默认开启，
  可在「vivo 官方云名单」页面关闭；关闭后 system_server 会回填最近一次名单，PEM 会从最近
  一次插件配置重新加载 `white_list`。
- 省电白名单保护：独立开关 `blockAddPowerSaveWhitelistApps`（默认开启）拦截 PEM
  `DozeWhiteAppPlugin` 后台增删 AOSP 省电白名单，保留用户在系统设置中的手动修改。
- 保活与查杀：`V16` 保护 `VivoAmsImpl.forceStopPackageByRms`，`V17` 过滤 RMS 批量 PID 强杀；
  `whiteAppSet` 为硬免杀；`forceFreezeSet` 中的已冻结应用为软免杀，遇到 PSI 内存压力
  或一秒内拦截过多时熔断放行（冷却 30 秒）。两者均仅适用于 `uid >= 10000` 应用（含系统应用），
  不再提供全局禁止查杀开关。`VivoKeepAliveSync` 把消息应用投影到 `FrozenConfig` 的
  `alarm_app` / `job_app` 与 `FrozenImApp` 的 `im_push` 名单。`VP4/VP5` 在独立的白名单保护
  开关开启时阻止 PEM 直接增删 AOSP Doze 白名单。
- 电池策略：`BatteryPolicyApplier` 同时写 AOSP Doze/AppOps 与 vivo ABE
  `highpower.provider/malicelist` 的「允许后台耗电 / 智能控制」模式；App 侧
  `VivoPowerPolicyJournal` 记录原值并在清理时回滚。单应用诊断会显示 vivo 原生
  `type_request_dpms_persistent` 与企业/用户策略的区别。
- Hook 覆盖：system_server 与 PEM 两个作用域的安装账本均上报并合并显示（含 VP1/VP2/VP4/VP5）。

## 构建

需要 JDK 21 与 Android SDK Platform 37.2（compileSdk 37 / minor 2）、Build-Tools 37.0.0。

```bash
./gradlew :app:assembleDebug
```

## 测试

```bash
./gradlew :app:testDebugUnitTest
```

## CI 自动构建

推送到 `main` 或向 `main` 提交 Pull Request 时，GitHub Actions 会自动运行单元测试并
构建 debug APK；仓库配置了签名 Secrets 时还会构建已签名的 release APK。也可以在
Actions 页面手动触发 `Build VMillet`。

构建产物位于对应 Actions 运行的 Artifacts 中，文件名形如
`VMillet-debug-v<versionName>+<短提交>.apk`，并附带 `SHA256SUMS.txt`。

只有推送 tag 才会发布 GitHub Release。tag 必须使用 `<versionCode>-<versionName>`
格式（例如 `1623-1.6.1-vivo.14`），并与 `app/build.gradle.kts` 中的版本一致。
工作流会构建签名 release APK，并将 `VMillet-<versionName>.apk` 和
`VMillet-<versionName>.apk.sha256` 上传到对应 tag 的 Release。未配置签名 Secrets
时 tag 构建会失败，避免发布未签名包；CI 不会创建 tag。

签名 Secrets：`RELEASE_KEYSTORE_B64`、`RELEASE_STORE_PASSWORD`、
`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`。未配置时仅生成 debug APK。

## 文档

- [vivo 冻结栈与适配架构](docs/vivo-freezer-stack.md)
- [Hook 点位矩阵](docs/hook-points-matrix.md)
- [整体适配报告](docs/vivo-xmillet-parity-report.md)
- [Doze 与唤醒治理](docs/doze-and-wake-governance.md)
- [vivo 侧补齐 XMillet 私有策略调查](docs/vivo-xmillet-parity-plan.md)

## 许可

GPLv3。原项目版权与许可详见 `LICENSE` 与源码文件头。
