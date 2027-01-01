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
  内存快照判定，不在热路径查询 AMS/PMS。解冻原因识别 vivo 原生 `net im` /
  `net im(not tcp)`（`FrozenImApp` 的 IM TCP 推送唤醒）、`connectivity change`（切网重连）
  与 `net boosterd died`（网络加速进程恢复），避免「强冻消息唤醒」模板的禁止后台解冻误拦消息；
  `ignoreNetworkWakeSet` 仍可按策略压制这些网络唤醒。
- **前台解冻理由**：`blockThawSet` 只放行 Activity 启动与切换前台，因此
  `FreezeReasonClassifier` 将 vivo 在 Activity 启动/切回前台路径传出的
  `resume top activity`、`Start activity`、`real start activity` 按用户打开处理。
  其它如 `critical process state`、`client foreground to unfreeze process`、
  `unfreeze foreground app when screen on`、`show window`、`finish win draw` 不作为
  无条件豁免：它们可由后台前台服务、绑定或窗口事件触发，放行会扩大强冻缺口。
  若只放行上述 Activity 理由，切回前台仍被拦截，应用会停在前台冻结态（卡死），
  直到亮屏等其它路径恢复。
- **V9**：`Process#setProcessFrozen` 是最底层落点，统一用于 FAST 路径统计、失败/成功证据与
  传感器、内存压缩、OOM 留存等后处理。
- **V10/V11**：`FreezeRecord#doFreeze/doThaw` 作为记录路径兜底统计与解冻原因捕获。
- **V12**：`RmsKillingSkipServer` 对 `whiteAppSet` 中的 `uid >= 10000` 应用（含系统应用）做硬免查杀；
  对 `forceFreezeSet` 中当前已冻结的应用做软免查杀。软保护由内存压力/查杀风暴安全阀控制：
  检测到 PSI 内存压力，或一秒内拦截次数超过阈值时暂时放行系统查杀并进入冷却，随后恢复。
  普通缓存/空进程的内存回收交还系统；不再提供全局禁止查杀开关。
- **V13/V14**：捕获并可选屏蔽官方云名单。V13 拦截/记录 `FrozenConfig.updateNonFreezableList`
  的云端来源（`abe_allowed`、`config_file` 等）；V14 拦截/记录 DeviceIdle 的
  `pem_doze_exempt_list`。PEM 的 UEPP 配置（`/system/etc/uepp/plugins` 与
  `/data/bbkcore/pem/uepp/unified` 云覆盖）由 `VivoCloudConfigReader` 只读解析，与
  system_server 运行期捕获合并后在「vivo 官方云名单」页展示。
- **V15**：在 `VivoBackgroundActivityController#getBlackListFromUCS` 解析 ABE 下发的
  `BackgroundActivityWhite` / `BackgroundActivityBlack` 后抓取后台启动白/黑名单，只读展示。
- **V16/V17**：`VivoAmsImpl#forceStopPackageByRms` 与批量 `killProcessByRms` 兜底阻止
  RMS 强杀；保护范围与 V12 一致（`whiteAppSet` 硬保护，`forceFreezeSet` 中已冻结应用软保护）。
- **V18**：`FrozenConfig#setPackageList` 外部刷新后，`VivoKeepAliveSync` 重放模块
  `messageAppSet` 到 `alarm_app` / `job_app` 的投影，保留原生项并只回滚模块新增项。
- **V19**：`FrozenImApp#updateImFrozenPushList` 外部刷新后，重放 `im_push` 名单投影，
  仅在原生 `im_frozen_enable` 开启时生效。
- **传感器联动**：Android 17 vivo `SensorService` 通过 shellCommand
  `set-uid-state <package> idle --user <id>` 在冻结时暂停传感器访问，解冻时
  `reset-uid-state` 交还原生 UID 状态；S64/S65 继续观测活跃硬件传感器。
- **进程解耦**：`processDecoupleAppSet` 是依附于强制冻结的应用级策略位；`processNeverFreezeSet`
  保存 `<策略目标>|<完整进程名>` 名单，但只有两者同时命中时才让 V4/V9 跳过该进程冻结，
  并允许该进程经同步 Binder 或同应用广播作为可信唤醒来源；即使同时开启「阻止同步 Binder 唤醒」，
  同 UID 且命中名单的该进程仍作为显式例外放行。可信路径仍要求来源 PID 与目标
  同 UID 且命中该策略目标名单；其他进程、其他 UID 继续走原有冻结与唤醒闸门。旧名单在未开启
  应用级开关前不生效，备份会保留名单本身。
- **VP1/VP2**：`com.vivo.pem` 进程内捕获 Context 并连接 system_server 的配置回调通道；
  `FreezeApp#onConfigurationChanged` 之后当 `blockCloudFrozenWhitelist` 开启时清空内存中的
  `white_list`（字段 `a`），关闭时用最近一次插件配置重新加载。配置开关经
  `SystemBinderService` 的 `VivoPem` 客户端回调热推送。
- **VP4/VP5**：`DozeWhiteAppPlugin` 直接增删 AOSP DeviceIdle 白名单的 helper；
  独立的 `blockAddPowerSaveWhitelistApps` 开启时短路，避免绕过 V14 修改用户白名单。
- **电池策略**：`BatteryPolicyApplier` 除 AOSP 白名单/AppOps 外，通过
  `VivoPowerPolicyWriter` 写 ABE `malicelist` 的 `buttonStatus` / `userKill` /
  `isUserChoice`；App 账本记录原始 vivo 模式，清理时恢复。

## 3. 强冻消息模板的适用边界

「强冻消息唤醒」会调用 `FreezerManager.forceFreeze`，绕过 vivo `FrozenImApp.isAllowFrozen()`
对稳定推送 TCP 的前置检查。QQ 等由 MSF/系统推送通道维持心跳的应用可在强制冻结后继续被
`net im` 唤醒；微信依赖自身推送进程心跳，强制冻结后可能没有可用推送连接，直到打开应用才补收。
因此该模板不把微信列为推荐应用；微信建议使用仅含 `MESSAGE` 的「消息保活」模板（或保留
`NOT_FREEZE_FGS` 的聊天保活自定义模板），由 vivo 原生冻结策略在推送连接稳定后处理。

## 4. 跨进程协议

App 通过粘性广播 `VMillet-Binder`（`ActivityManagerService#registerReceiverWithFeature`，S1）获取
`SystemBinderService` Binder。事务覆盖实时状态、system_server + PEM 的 Hook 覆盖账本、进程快照、
墓碑统计、AOSP 电池优化白名单写入、内核冻结证据、单应用未冻结诊断、vivo 后台耗电模式查询与写入。
所有响应字段都按
`Parcel.dataAvail()` 可选读取，缺字段退化为未知。

## 5. 数据与清理

- 日志目录：`/data/system/VMillet/`（`log` / `last.log`）
- 统计文件：`/data/system/VMillet/stats.v1`
- 推送代理去重：`/data/system/VMillet/push_proxy.v1`
- 卸载时由 `ModuleCleanupManager` 监听精确包名卸载广播，释放 Doze、还原 AOSP 电池优化改动并删除数据目录；
  App 侧账本同时保存原 vivo 后台耗电模式，手动清理时逐项恢复。

## 6. 冻结栈核心检测口径

`freezer_core` 能力位用于判断冻结闸门的关键链路是否已注册，不要求 ROM 提供所有重载与增强点位：

- `V9`（`Process#setProcessFrozen`）必须注册，它是所有冻结/解冻路径的最终落点；
- 冻结入口 `V2 / V3 / V4 / V10` 至少注册一个；
- 解冻入口 `V5 / V6 / V7 / V8 / V11` 至少注册一个。

不同 OriginOS 版本可能缺少特定 `thaw` 重载或 `FreezeRecord` 方法签名；`V12`（RMS 查杀跳过）以及
云名单、保活等增强点位不参与核心判定。它们仍会计入「Hook 安装点覆盖」，缺失时在冻结栈缺口行中
给出具体 id，而不是只显示 `coreReg=0`。若缺口全部来自宿主缺失（`unsupported` / `gated`），
热重载无法补齐，界面会改为提示查看 Hook 覆盖明细。
