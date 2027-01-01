# vivo 侧补齐 XMillet 私有策略调查

本文调查 XMillet 的小米私有能力在 vivo 上的对应实现，重点覆盖：

> 本文保留调查过程；最终落地状态、验证结果与未实现项见
> [整体适配报告](vivo-xmillet-parity-report.md)。
>
> 后续调整：全局 `disableKill`（禁止查杀）开关及 PEM `VP3`（ForceStopUtils `force_stop`）拦截已移除；
> 查杀保护：`whiteAppSet` 为硬保护，`forceFreezeSet` 中当前已冻结应用为软保护，并有内存压力/查杀风暴熔断。
> 本文中的相关方案与验证项仅作历史记录。

1. 具体查杀（RMS / PEM / 后台清理）
2. 充电策略（`disableCharge` 的真实落点）
3. 保活名单同步（消息应用、Alarm/Job、Doze、AOSP 白名单保护、电池策略真值）

> 本轮已落地：`V16`（RMS 包级强杀）、`VP3`（PEM ForceStopUtils 后台清理）、
> `V18` + `VivoKeepAliveSync`（`messageAppSet` → `alarm_app` / `job_app` 投影）、
> `V19`（`FrozenImApp` 的 `im_push` 投影）、
> `V17`（RMS 批量 PID 查杀过滤）、`VP4/VP5`（阻止 PEM 直接改 AOSP Doze 白名单）、
> 消息应用变更触发 DeviceIdle 投射；独立恢复 `blockAddPowerSaveWhitelistApps` 开关。
> 电池策略通过 `VivoPowerPolicyWriter` 写入 ABE `malicelist` 并由
> `VivoPowerPolicyJournal` 回滚；补充单应用诊断区分 vivo 原生 persistent 名单、
> AOSP 电池优化白名单与 vivo 后台耗电模式。
> `type_request_dpms_persistent` 属于 DPM/企业策略链路，不作为普通用户开关的自动镜像；
> 已在诊断中展示。

结论先行：

- **查杀**：`V12` 已覆盖 vivo RMS 的策略判定入口，但 PEM 的 `ForceStopUtils` 和
  `VivoAmsImpl.forceStopPackageByRms` 是绕过判定层的执行入口，需补两道守卫。
- **充电**：`V5–V7` 已能拦截 `reason="charging"` 的解冻；vivo 的
  `FrozenConfig.updatePackageChargingState()` 只改变豁免判定，不会像小米那样停止新冻结，
  因此不需要照搬 `P33_CHARGE_STRATEGY`，只需补观测和验证。
- **保活名单**：vivo 的原生对应物是 `FrozenConfig.mConfigList` 的 `alarm_app` / `job_app`、
  `FrozenImApp` 的 `im_push`、以及 `DeviceIdleController` 白名单。当前 VMillet 只做了 Doze
  AppId 投射，缺少 `alarm_app` 同步、配置变更触发，以及阻止 PEM 直接改 AOSP 白名单。
- **电池策略真值**：vivo 设置页的「智能控制 / 允许后台耗电 / 限制后台耗电」真值来自
  ABE `highpower.provider` 的 `malicelist`（`buttonStatus` / `userKill` / `isUserChoice`），
  PEM 会读取该表参与冻结策略；VMillet 现在由 `VivoPowerPolicyWriter` 写入并由账本回滚。
  `type_request_dpms_persistent` 是 DPM/企业限制的另一条链路，不作为普通用户开关自动写入，
  仅保留诊断展示。

---

## 1. 查杀

### 1.1 当前已有

- `V12`：`com.vivo.services.rms.RmsKillingSkipServer#isPkgCanBeKilledForRms(String, int)`
  - 调用链：`RmsInjectorImpl.procCanBeKilledForRms(ProcessRecord, int)` →
    `RmsKillingSkipServer.isPkgCanBeKilledForRms(pkg, reason)`。
  - VMillet 在返回前注入 `param.result = false`，条件为
    `disableKill || SystemState.isUidFrozen(uid)`。
- `V9/V10/V11` 覆盖冻结状态本身的执行，不属于查杀。
- `S47`（OOM adj）、`S48`（压缩）等 AOSP 路径。

### 1.2 RMS 执行层

vivo 的 RMS 执行入口在 `VivoAmsImpl`：

- `com.android.server.am.VivoAmsImpl#forceStopPackageByRms(String pkg, int userId, String reason, boolean secure)`
  - 调用方：`com.vivo.services.rms.RMAms$2`（强制停止路径）。
  - 该入口位于 RMS 策略层之后；一键清理、异常清理等路径若直接调用它，理论上可绕过
    `RmsKillingSkipServer` 的包名判定。
- `com.android.server.am.VivoAmsImpl#killProcessByRms(int[] pids, int[] uids, String reason, boolean secure)`
  - 调用方：`RMAms$1`（普通查杀/内存回收路径）。
  - 参数是 `pids`/`uids` 数组，适合做兜底过滤，但需要保持两个数组对齐。
- `com.vivo.services.rms.RMServer#killProcess` → `RMAms#killProcess` 是再上一层代理，
  最终仍会走 `VivoAmsImpl`。

**建议**

- `V16`（system 侧，BEFORE）：
  `VivoAmsImpl#forceStopPackageByRms(String, int, String, boolean)`
  - 目标包 UID `< 10000` 或不符合策略目标时放行。
  - `disableKill` 开启时直接短路（`HookMode.BEFORE` 返回 void 即可）。
  - 如要保留白名单/输入法等硬保护，可复用
    `GateDecision.isFreezeOrKillExempt(AppGateContext, prefs)`，但该判定要避免在
    AMS 锁内做过多查询；先使用 `disableKill`，V12 继续负责逐进程判定。
- `V17`（可选，BEFORE）：
  `VivoAmsImpl#killProcessByRms(int[], int[], String, boolean)`
  - 过滤掉受保护的 `(pid, uid)` 对；
  - 若过滤后为空，按方法返回值语义短路。
  - 该点位风险高于 V16，建议先用 `V12` + `V16` 验证，再决定是否加。

### 1.3 PEM 的 ForceStopUtils（关键绕过路径）

PEM 内存在独立的强制停止实现：

- `com.ueppp.misc.appstate.ForceStopUtils#forceStopPackageByUid(String, int)`
  - 通过反射调用 `android.app.ActivityManager#forceStopPackageAsUser(pkg, userId)`。
  - 该调用直接进入 AMS，不经过 RMS 的 `isPkgCanBeKilledForRms`。
- `ForceStopUtils#execute(String action, E1/i data, p1/b callback)`
  - `action == "force_stop"`：异步构造 uid→包名映射后逐个 `forceStopPackageByUid`。
  - `action == "force_stop_with_check"`：先检查 `high_temp_protect` / `pack_mode` 等高风险场景。
  - 另有 `high_temp_protect`、`pack_mode`、`pre_load_stopped_app` 等分支。
  - 默认配置 `com.ueppp.misc.appstate.ForceStopUtils/default.xml` 里存在
    `high_temp_force_stop_app_white_list` 与 `pack_mode_force_stop_app_list`，说明这里
    同时承担温度保护/口袋模式等系统级强制停止，不能无差别拦截。

**建议**

- `VP3`（PEM 侧，BEFORE）：
  `ForceStopUtils#execute(String, E1/i, p1/b)`
  - 仅当 `action == "force_stop"` 且 `disableKill` 开启时短路。
  - 返回 `true` 表示该事件已处理，避免上层再次投递。
  - `force_stop_with_check` 默认放行；若确认其用于高耗电后台查杀，可在
    `data.a[0]` 不是 `high_temp_protect` / `pack_mode` 时再拦截。
- 不建议在 `forceStopPackageByUid` 一刀切：它也会被高温保护/口袋模式调用，误拦会造成
  设备过热或异常场景下的清理失效。

### 1.4 不应拦截的查杀路径

- `com.vivo.services.rms.EventNotifier` 里的 `Process.killProcess` 是 RMS 自身事件线程的
  自杀重启，不涉及用户应用。
- `ActivityManager` 的用户主动强制停止、系统升级/卸载清理、低内存 LMK 不在 `disableKill`
  的语义范围内；XMillet 也只拦 PowerKeeper 的自动清理。
- `high_temp_protect`、`pack_mode`、关机/恢复模式清理。

### 1.5 准入条件一致性

当前 `V12` 在 `disableKill = false` 时只保护“已冻结应用”，不保护白名单/输入法；
XMillet 的 `guardKill` 则保护 `disableKill || isFreezeOrKillExempt`。建议统一为：

- 查杀闸门：`disableKill || GateDecision.isFreezeOrKillExempt(...)`；
- 冻结闸门仍按各自规则；
- 避免在 AMS 锁内新增 PackageManager/UID 查询，能读取缓存就读取缓存。

---

## 2. 充电策略

### 2.1 XMillet 的功能

- 在解冻闸门按 `charge` 原因拦截（`disableCharge`）。
- 拦截 PowerKeeper 的 `notifyForCharging` 广播。
- `P33_CHARGE_STRATEGY`：阻止 `FrozenAppController` 因插电置位 `CHARGING` 标志后停止产生新冻结。
- 对冻结态 Alarm/Job 延迟按原因 `charging` 判断是否跳过。

### 2.2 vivo 的真实行为

1. PEM 的 `FreezeApp` 会把充电状态通过
   `FrozenPackageManager.reportEventToFrozen(event=22, Bundle("enter"=Z))` 传给 system_server。
2. `FrozenInjectorImpl.reportEventToFrozen` 收到后调用
   `FrozenConfig.updatePackageChargingState(boolean)`，最终只写
   `mPackageChargingState` 字段。
3. `mPackageChargingState` 在 `FrozenAppRecord.canFreezeExemptedApps()` 中的用途是：
   充电时忽略 `HIGH_POWER`、`SPEED_LIST` 等豁免原因，从而允许冻结更多应用；
   它不是“充电停止新冻结”的开关。
4. 充电真正触发的解冻在 `FrozenQuicker.unfreezeAppWhenCharging()`；它只对
   快速冻结系统应用和 `freezeForStationary` 目标调用 `FrozenAppRecord.handleThaw("charging")`，
   后者经 `FreezerHandle.forceThaw` → `FreezerManager.forceThaw(reason="charging")`。
5. 未发现 Xiaomi `setChangeFrozenStrategy` / `CHARGING` 位类似的“插电后停止新冻结”字段。

### 2.3 结论与实现建议

- 当前 `V5–V7` 已经把 `reason="charging"` 的 `FreezerManager.thaw/forceThaw` 路径纳入
  `disableCharge` 判定；第三方应用若经由该路径被充电解冻，已经被拦。
- **不要**阻断 `FrozenConfig.updatePackageChargingState()`：阻断会让 `mPackageChargingState`
  永远为 false，从而保留 `HIGH_POWER`/`SPEED_LIST` 豁免，反而冻结得更少。
- 不需要补 Xiaomi 式 `P33`；vivo 侧没有对应的“充电停止新冻结”语义。
- 可选 `V18`（AFTER）：
  仅记录 `updatePackageChargingState(boolean)` 的当前值，用于诊断页显示“充电态 /
  native 充电策略”，不改写参数。
- 若实测发现某些三方应用确实经 `FrozenQuicker.unfreezeAppWhenCharging` 被解冻，再评估：
  - 在该私有方法前拦截 `disableCharge` 开启时的非系统目标；
  - 但会同时影响系统应用的快速冻结策略，优先级低于先验证 `V5–V7`。

验证方法：

- 冻结一个三方应用 → 切充电状态 → 观察日志中 `charging` 原因是否被 `V5–V7` 拦截；
- 对照 `FrozenConfig.getPackageChargingState()`（由 `V18` 记录）；
- 观察插电后是否仍然出现新的 `doFreeze`（确认 vivo 不会因充电停止冻结）。

---

## 3. 保活名单同步

### 3.1 XMillet 的同步模型

1. `messageAppSet` 去掉 `ignoreNetworkWakeSet` / 需要压制的 `blockThawSet` 后，投影到：
   - Greeze `mMessageApp`
   - `mBroadcastTargetWhiteList`
   - `mAurogonAlarmAllowList`
2. 同一个消息应用集合以纯内存 AppId 方式投射到
   `DeviceIdleController.mPowerSaveWhitelistAllAppIds` /
   `mPowerSaveWhitelistAllAppIdArray`，不写持久化用户白名单。
3. 用 `blockAddPowerSaveWhitelistApps` 防止 PowerKeeper 自动增删 AOSP 电池优化白名单，
   同时放行用户在系统设置里的手动修改。

### 3.2 vivo 的对应物

#### A. Alarm / Job 名单（最直接的对应）

- `com.android.server.am.frozen.FrozenConfig` 持有静态
  `mConfigList: HashMap<String, HashSet<String>>`。
- 关键列表类型：
  - `alarm_app`：`FreezeStateHelperImpl.isInAlarmAppList(pkg)` 查询；
    `FreezeResourceManager` 在闹钟唤醒路径调用，并进一步调用
    `AlarmManager.onFrozenPackage()` 做冻结态代理/放行。
  - `job_app`：`FreezeStateHelperImpl.isInJobAppList(pkg)` 查询；
    `FreezeResourceManager` 的 Job 入口调用。
- 公共写入 API：
  `FrozenConfig.setPackageList(String type, Bundle data)`，`Bundle` 的 `"list"` 为
  `ArrayList<String>`；写入后会通知 `mListeners`。
- 读取 API：`FrozenConfig.getConfigListWithType(type)`。

**方案：`VivoKeepAliveSync`**

- 新增 system 侧同步器（建议文件 `system/VivoKeepAliveSync.kt`）：
  - 输入：`PrefReader.systemPrefs`，按
    `HookDecisions.resolveMessageDozePackages(prefs)` 或同源的
    “messageAppSet − ignoreNetworkWakeSet” 生成主用户包名集合。
  - 读取 `alarm_app` 当前集合；保存模块上次投影的 `projectedAdded`；
    计算 `native = current - projectedAdded`；
    `desired = native + messageApps`；
    `newProjected = desired - native`。
  - 通过 `FrozenConfig.setPackageList("alarm_app", bundle)` 写入完整 `desired`；
    同步更新 `projectedAdded`。
  - `job_app` 可按同样方式处理；先只启用 `alarm_app`，验证消息到达/闹钟唤醒后再开 `job_app`。
  - 只处理主用户包名，不投影双开包名（与 XMillet 的 alarm 列表一致）。
- 触发点：
  - `SystemHooks` 的 `PrefGroup.APP_SETS` 分支：`MESSAGE_APP_SET`、
    `IGNORE_NETWORK_WAKE_SET`、`BLOCK_THAW_SET`、`"*"` 时异步重算；
  - 启动完成后的 `VivoFreezeHooks.onFrameworkReadyMaybe`；
  - 热重载后重放；
  - `FrozenConfig.setPackageList` 的 AFTER Hook（仅 `type in {"alarm_app","job_app"}`）
    重新应用模块投影，防止 PEM 云配置刷新把模块新增项冲掉。
- 注意：`setPackageList` 对 `"list"` 是“替换”语义（先 `retainAll` 再 `addAll`），
  所以必须传入完整 `desired`，不能只传消息应用子集，否则会删掉原生名单。
- 热重载/进程重启：
  - 用户态重启后 `FrozenConfig` 由 PEM 重新初始化，模块投影随重启重做；
  - system_server 热重载需要把 `projectedAdded` 放入 `ModernHookEntry` 的 saved state
    （现有第 2~5 项之外再加一项），否则旧投影会被误当成原生列表保留。

#### B. DeviceIdle 深睡 AppId 投射

- 现有实现：`BroadcastAndDozeHooks.syncMessageAppsToDeviceIdle()` 写入
  `mPowerSaveWhitelistAllAppIds` / `mPowerSaveWhitelistAllAppIdArray`，不写持久化白名单。
- 缺口：`SystemHooks` 的 `APP_SETS` 分支没有在 `MESSAGE_APP_SET` 变化时调用
  `scheduleMessageDozeSync()`；只有启动期调用一次。结果是消息应用列表修改后，
  DeviceIdle 运行态投射要等重启才更新。
- 修复：在 `APP_SETS` 监听 `MESSAGE_APP_SET` / `IGNORE_NETWORK_WAKE_SET` /
  `BLOCK_THAW_SET` / `"*"` 时调用 `BroadcastAndDozeHooks.scheduleMessageDozeSync()`；
  和 `VivoKeepAliveSync` 使用同一份目标集合。

#### C. FrozenImApp 的 `im_push`

- `FrozenImApp.updateImFrozenPushList(ArrayList<String>)` 会替换
  `mImAppPackageSet`，`FrozenImApp.isImApp(pkg)` 据此判断 IM 策略；
  `FrozenConfig` 的 `im_push` 配置还会填充每个包的 push 进程映射。
- 该能力由 `FrozenPlugin` 的 `im_frozen_enable`（默认 true）控制；
  当前 `im_push` / push 进程映射来自云配置，模块没有对应数据。
- 风险：只调用 `updateImFrozenPushList` 只改包名集合，不会补齐
  push 进程映射，可能导致 IM/TCP 策略不完整。
- 建议：**第一阶段不写 `im_push`**，优先用 `alarm_app` + DeviceIdle 投射；
  若后续确认某个消息应用仍因 `shouldUseImStrategy()` 被跳过冻结/收不到推送，
  再同步 `im_push` 并补 push 进程映射。

#### D. 保护 AOSP Doze 用户白名单（对应 `blockAddPowerSaveWhitelistApps`）

- PEM 的 `DozeWhiteAppPlugin` 除了调用 `updateVivoPowerSaveWhitelist("pem_doze_exempt_list")`
  （已被 `V14` 拦截/记录）外，还会直接调用：
  - `IDeviceIdleController.addPowerSaveWhitelistApp(String)`（`d(String)`，添加 doze_white）
  - `IDeviceIdleController.removePowerSaveWhitelistApp(String)`（静态 `a(DozeWhiteAppPlugin, String)`，移除）
- 这两个调用绕过了 `V14`，会修改 AOSP 用户白名单（“电池优化 / 无限制”），
  也会把用户手动设置的状态冲掉。这正是 XMillet `P7/P8/P37` 在 vivo 上缺失的对应能力。
- 建议（PEM 侧）：
  - `VP4`（BEFORE）：`DozeWhiteAppPlugin#d(String)`；
  - `VP5`（BEFORE）：`DozeWhiteAppPlugin#a(DozeWhiteAppPlugin, String)`（静态移除 helper）；
  - 当现有 `blockCloudDozeWhitelist` 开启时跳过这两个 helper；
    `blockCloudDozeWhitelist` 已经是云 Doze 名单总开关，不需要再新增一个
    `blockAddPowerSaveWhitelistApps` 偏好，也避免影响用户手动设置。
  - 必须保留模块自身 `BatteryPolicyApplier` 的写入通道：它走内部
    `addPowerSaveWhitelistAppsInternal` / `removePowerSaveWhitelistAppInternal`，
    不经过 PEM helper，因此不会被 VP4/VP5 误拦。
- 可选 system 侧兜底：捕获
  `DeviceIdleController$BinderService#addPowerSaveWhitelistApp` /
  `removePowerSaveWhitelistApp`；但无法可靠区分 PEM、系统设置和用户操作，
  只适合作为日志观测，不建议作为主拦截点。

#### E. 电池策略真值（更深一层）

> 后续实现说明：实际用户设置真值已通过 ABE `highpower.provider/malicelist` 写入
> （`VivoPowerPolicyWriter` + `VivoPowerPolicyJournal`）；下面的
> `type_request_dpms_persistent` 属于 DPM 企业限制链路，未自动镜像，避免越权改写企业策略。

- `BatteryPolicyApplier` 现在只写：
  - `DeviceIdleController` 白名单；
  - `AppOpsManager.RUN_ANY_IN_BACKGROUND`。
- 在 vivo 冻结栈中未发现对 AOSP `mPowerSaveWhitelistAllAppIds` 的读取；
  原生“允许后台高耗电/无限制”的真值链路是：
  - DPM 个性化限制列表
    `VIVO_RESTRICTION_LIST_APP_PERSISTENT_APP`（`VivoDpmUtils` 值 `0x5df`）
    → `VivoPolicyConfigManager` 下发
    → `FrozenConfig.setPackageList("type_request_dpms_persistent", ...)`
    → `FrozenConfig.isInConfigList("type_request_dpms_persistent", pkg)`
    → `FrozenAppRecord` 记录 non-freezable 原因位 `0x4e`。
  - `FrozenConfig` 还有 `alarm_app` / `job_app` 等内部列表。
- 因此，AppProfile 里把应用设为“无限制”时，仅写 AOSP 白名单可能无法阻止 vivo
  原生冻结。建议作为下一阶段：
  1. 先验证：设置应用“无限制”后，vivo 原生冻结是否仍发生；检查
     `type_request_dpms_persistent` 是否包含该包。
  2. 若不生效，新增受控镜像：
     - 在 `AppProfile` 应用/回滚“无限制”策略时，通过 DPM 的
       `getRestrictionInfoList` / `setRestrictionInfoList`（或
       `FrozenConfig.setPackageList("type_request_dpms_persistent")`）维护**模块自己的投影**；
     - 只增加/移除模块曾添加的包，保留用户/系统原生项；
     - 使用与 XMillet `PowerKeeperState` 相同的租约/账本机制，防止与系统设置互相覆盖。
  3. 不建议直接把 `VIVO_RESTRICTION_LIST_APP_PERSISTENT_APP` 当成消息应用白名单自动填写：
     它是用户在系统设置中可见的持久化列表，消息应用应优先走 `alarm_app` 和
     DeviceIdle 运行态投射。

---

## 4. 落地顺序

1. **P0**：`V16` 保护 `VivoAmsImpl.forceStopPackageByRms`；`VP3` 保护 PEM
   `ForceStopUtils#execute("force_stop")`，避开高温/口袋模式分支。
2. **P0**：修复消息应用配置变更触发 `scheduleMessageDozeSync()`。
3. **P1**：新增 `VivoKeepAliveSync`，同步 `alarm_app`；验证后扩展 `job_app`。
4. **P1**：`VP4/VP5` 用 `blockCloudDozeWhitelist` 保护 AOSP Doze 白名单。
5. **P2**：验证并实现 DPM `type_request_dpms_persistent` 的“无限制”策略投影。
6. **P2**：再评估 `im_push` / push 进程映射同步。

## 5. 测试清单

- 强制停止保护：
  - 开启 `disableKill`，通过后台清理/一键清理/HighApp 触发，受保护应用进程不应被杀；
  - 高温保护、口袋模式仍能正常强制停止；
  - 关闭 `disableKill` 后行为恢复。
- 充电：
  - 冻结三方应用后插电，确认 `V5–V7` 对 `charging` 原因的拦截日志；
  - 确认插电后仍持续出现新的冻结；
  - 确认 `V18`（若加）记录 native 充电状态与实际一致。
- 保活：
  - 修改 `messageAppSet` 后不重启，检查 `FrozenConfig.getConfigListWithType("alarm_app")`
    立即包含新应用，且原来手动添加的白名单项没有丢失；
  - `DeviceIdleController.mPowerSaveWhitelistAllAppIds` 运行态投射立即更新；
  - PEM 刷新 `alarm_app` 云配置后模块投影被重新加回；
  - 热重载后投影不重复、不丢失、可回滚；
  - 卸载模块/关闭开关后，新增项能被清理，不污染用户持久化白名单。
- 白名单保护：
  - `blockCloudDozeWhitelist` 开启时，PEM `doze_white` 增删不改变用户 AOSP 白名单；
  - `BatteryPolicyApplier` 的“无限制/恢复”仍能写入，不被 VP4/VP5 误拦。
