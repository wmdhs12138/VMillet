# vivo 冻结栈与适配架构

VMillet 注入 `system`（system_server）与 `com.vivo.pem` 两个作用域。vivo 的冻结栈位于
`/system/framework/vivo-services.jar`，运行在 system_server 内，不存在独立冻结服务或额外宿主进程；
PEM 的 `FreezeApp` 在 `com.vivo.pem` 进程内读取 `white_list` 并决定是否跳过冻结，因此云免冻的
源头屏蔽需要第二个作用域。

## 1. 冻结栈类

| 类 | 作用 |
| --- | --- |
| `com.vivo.services.freezer.FreezerManager` | 冻结/解冻总入口：`freeze` / `forceFreeze` / `freezeProcess` / `thaw` / `forceThaw` / `thawProcess` |
| `com.vivo.services.freezer.FreezeRecord` | 按 uid / 包名记账：`doFreeze` / `doThaw`，字段 `isFrozen`、`thawReason`、`frozenPids` 等 |
| `com.vivo.services.freezer.FreezerHandle$Owner` | 冻结来源枚举：`SUPERVISOR` / `TEST` / `FAST` / `PEM` / `RMS` / `SCENE` |
| `com.vivo.services.freezer.FreezeStateSupervisor` | 同步 Binder 事务触发的自动解冻监管 |
| `com.vivo.services.rms.RmsKillingSkipServer` | RMS 查杀跳过闸门 |
| `com.vivo.services.rms.appmng.AppManager` / `ProcessInfo` | 进程可见性与前台服务状态 |
| `android.os.Process#setProcessFrozen` | 所有冻结路径的最终落点；统计与传感器/内存联动以此为准 |

底层仍为 Linux cgroup v2 freezer（`cgroup.freeze=1` / `cgroup.events: frozen`）。

## 2. 冻结与解冻闸门

- **V2–V8**：`FreezerManager` 各冻结/解冻入口按 `GateDecision` 纯函数裁决，白名单、内置保护、
  默认输入法、无障碍、自动填充/通行密钥会话、低延迟视频解码、前台服务、下载与推送宽限均由
  内存快照判定，不在热路径查询 AMS/PMS。
- **V9**：`Process#setProcessFrozen` 是最底层落点，统一用于 FAST 路径统计、失败/成功证据与
  传感器、内存压缩、OOM 留存等后处理。
- **V10/V11**：`FreezeRecord#doFreeze/doThaw` 作为记录路径兜底统计与解冻原因捕获。
- **V12**：`RmsKillingSkipServer` 在用户开启「禁止息屏与夜间清理后台」时阻止 RMS 查杀受保护应用；
  白名单应用在总开关关闭时仍由保护逻辑覆盖。
- **V13/V14**：捕获并可选屏蔽官方云名单。V13 拦截/记录 `FrozenConfig.updateNonFreezableList`
  的云端来源（`abe_allowed`、`config_file` 等）；V14 拦截/记录 DeviceIdle 的
  `pem_doze_exempt_list`。PEM 的 UEPP 配置（`/system/etc/uepp/plugins` 与
  `/data/bbkcore/pem/uepp/unified` 云覆盖）由 `VivoCloudConfigReader` 只读解析，与
  system_server 运行期捕获合并后在「vivo 官方云名单」页展示。
- **V15**：在 `VivoBackgroundActivityController#getBlackListFromUCS` 解析 ABE 下发的
  `BackgroundActivityWhite` / `BackgroundActivityBlack` 后抓取后台启动白/黑名单，只读展示。
- **V16/V17**：`VivoAmsImpl#forceStopPackageByRms` 与批量 `killProcessByRms` 兜底阻止
  RMS 强杀；保护已冻结应用、`whiteAppSet` 及 `disableKill` 开启时的三方包。
- **V18**：`FrozenConfig#setPackageList` 外部刷新后，`VivoKeepAliveSync` 重放模块
  `messageAppSet` 到 `alarm_app` / `job_app` 的投影，保留原生项并只回滚模块新增项。
- **V19**：`FrozenImApp#updateImFrozenPushList` 外部刷新后，重放 `im_push` 名单投影，
  仅在原生 `im_frozen_enable` 开启时生效。
- **传感器联动**：Android 17 vivo `SensorService` 通过 shellCommand
  `set-uid-state <package> idle --user <id>` 在冻结时暂停传感器访问，解冻时
  `reset-uid-state` 交还原生 UID 状态；S64/S65 继续观测活跃硬件传感器。
- **VP1/VP2**：`com.vivo.pem` 进程内捕获 Context 并连接 system_server 的配置回调通道；
  `FreezeApp#onConfigurationChanged` 之后当 `blockCloudFrozenWhitelist` 开启时清空内存中的
  `white_list`（字段 `a`），关闭时用最近一次插件配置重新加载。配置开关经
  `SystemBinderService` 的 `VivoPem` 客户端回调热推送。
- **VP3**：PEM `ForceStopUtils#execute` 的 `force_stop` 后台清理按 `disableKill` 拦截，
  `high_temp_protect` / `pack_mode` 安全清理保持放行。
- **VP4/VP5**：`DozeWhiteAppPlugin` 直接增删 AOSP DeviceIdle 白名单的 helper；
  独立的 `blockAddPowerSaveWhitelistApps` 开启时短路，避免绕过 V14 修改用户白名单。
- **电池策略**：`BatteryPolicyApplier` 除 AOSP 白名单/AppOps 外，通过
  `VivoPowerPolicyWriter` 写 ABE `malicelist` 的 `buttonStatus` / `userKill` /
  `isUserChoice`；App 账本记录原始 vivo 模式，清理时恢复。

## 3. 跨进程协议

App 通过粘性广播 `VMillet-Binder`（`ActivityManagerService#registerReceiverWithFeature`，S1）获取
`SystemBinderService` Binder。事务覆盖实时状态、system_server + PEM 的 Hook 覆盖账本、进程快照、
墓碑统计、AOSP 电池优化白名单写入、内核冻结证据、单应用未冻结诊断、vivo 后台耗电模式查询与写入。
所有响应字段都按
`Parcel.dataAvail()` 可选读取，缺字段退化为未知。

## 4. 数据与清理

- 日志目录：`/data/system/VMillet/`（`log` / `last.log`）
- 统计文件：`/data/system/VMillet/stats.v1`
- 推送代理去重：`/data/system/VMillet/push_proxy.v1`
- 卸载时由 `ModuleCleanupManager` 监听精确包名卸载广播，释放 Doze、还原 AOSP 电池优化改动并删除数据目录；
  App 侧账本同时保存原 vivo 后台耗电模式，手动清理时逐项恢复。
