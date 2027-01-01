# Hook 点位矩阵

所有点位由 `HookSpec` 声明，安装前经 `RomCapabilities` 做类/方法存在性探测；类不存在或同名方法
参数签名不匹配时记为 `SKIPPED_UNSUPPORTED`，门控不满足记为 `SKIPPED_GATED`，安装异常记为 `FAILED`。
冻结栈核心能力只要求最终落点 `V9` 以及冻结/解冻入口各至少一个，判定口径见
[vivo 冻结栈与适配架构](vivo-freezer-stack.md#6-冻结栈核心检测口径)。

## vivo 冻结栈（V*）

| 编号 | 目标 |
| --- | --- |
| V2 | `com.vivo.services.freezer.FreezerManager#freeze(Owner, Params, uid, pkg, timeout, flag)` |
| V3 | `FreezerManager#forceFreeze(Owner, Params, uid, pkg, timeout)` |
| V4 | `FreezerManager#freezeProcess(ProcessInfo)`（FAST 路径） |
| V5 | `FreezerManager#thaw(Owner, uid, pkg, reason)` |
| V6 | `FreezerManager#thaw(Owner, uid, pkg)` |
| V7 | `FreezerManager#forceThaw(Owner, uid, pkg, reason)` |
| V8 | `FreezerManager#thawProcess(ProcessInfo)` |
| V9 | `android.os.Process#setProcessFrozen(pid, uid, frozen)` |
| V10 | `com.vivo.services.freezer.FreezeRecord#doFreeze(FreezeRequest, boolean)` |
| V11 | `FreezeRecord#doThaw(FreezeRequest, boolean)` |
| V12 | `com.vivo.services.rms.RmsKillingSkipServer#isPkgCanBeKilledForRms(...)` |
| V13 | `com.android.server.am.frozen.FrozenConfig#updateNonFreezableList(String[], String, int)` |
| V14 | `com.android.server.DeviceIdleController$LocalService#updateVivoPowerSaveWhitelist(String, Bundle)` |
| V15 | `com.android.server.am.firewall.VivoBackgroundActivityController#getBlackListFromUCS(Uri, String[], ArrayList)` |
| V16 | `com.android.server.am.VivoAmsImpl#forceStopPackageByRms(String, int, String, boolean)`（保护 `disableKill`/已冻结/免冻白名单三方包） |
| V17 | `com.android.server.am.VivoAmsImpl#killProcessByRms(int[], int[], String, boolean)`（批量 PID 强杀按 UID 过滤受保护进程） |
| V18 | `com.android.server.am.frozen.FrozenConfig#setPackageList(String, Bundle)`（外部刷新后重放 `alarm_app` / `job_app` 消息投影） |
| V19 | `com.android.server.am.frozen.policy.FrozenImApp#updateImFrozenPushList(ArrayList)`（外部刷新后重放 `im_push` 消息投影） |

## PEM 云名单（VP*，com.vivo.pem 作用域）

| 编号 | 目标 |
| --- | --- |
| VP1 | `com.vivo.pem.UEPPApplication#onCreate`（捕获 Context，连接 system_server 配置回调） |
| VP2 | `com.ueppp.misc.appstate.FreezeApp#onConfigurationChanged(PluginConfig)`（按开关清空/恢复 white_list 字段 `a`） |
| VP3 | `com.ueppp.misc.appstate.ForceStopUtils#execute(String, E1/i, p1/b)`（仅拦 `force_stop` 后台清理，保留高温/口袋模式） |
| VP4 | `com.ueppp.misc.doze.DozeWhiteAppPlugin#d(String)`（按 `blockAddPowerSaveWhitelistApps` 拦截添加 AOSP 白名单） |
| VP5 | `com.ueppp.misc.doze.DozeWhiteAppPlugin#a(DozeWhiteAppPlugin, String)`（按同开关拦截移除 AOSP 白名单） |

## 系统服务（S*）

| 编号 | 目标 | 作用 |
| --- | --- | --- |
| S1 | `ActivityManagerService#registerReceiverWithFeature` | 粘性广播握手派发 `SystemBinderService` |
| S4 | `ProcessList#addProcessNameLocked` | 进程创建缓存 |
| S5 | `ProcessErrorStateRecord#appNotResponding` | ANR 观测 |
| S9 | `BroadcastSkipPolicy#shouldSkipMessage` | Android 14+ 冻结态广播跳过 |
| S9_STATIC | `BroadcastSkipPolicy#shouldSkipMessage(ResolveInfo)` | 静态广播清单跳过 |
| S10 | `BroadcastQueue#deliverToRegisteredReceiverLocked` | Android 13 动态广播跳过 |
| S11 | `ActivityManagerService#setSystemProcess` | 获取系统 Context / AMS |
| S12 | `DeviceIdleController#onStart` | 捕获 Doze 控制器 |
| S13 | `DeviceIdleController#motionLocked` | 忽略运动打断 |
| S14 | `DeviceIdleController#moveToStateLocked` | 强制深睡状态推进 |
| S15 | `ProcessList#removeProcessNameLocked` | 进程退出清理 |
| S16 | `ProcessList#handleProcessStartedLocked` | 进程启动记账 |
| S19 | `AnrHelper#appNotResponding / deferAppNotResponding` | ANR 延迟与屏蔽 |
| S21_WAKELOCK | `PowerManagerService#acquireWakeLockInternal` | 冻结态唤醒锁观测/治理 |
| S34 | `DeviceIdleController#isUpcomingAlarmClock` | 强制推进期间绕过闹钟阻断 |
| S38_DOZE_BECOME_ACTIVE | `DeviceIdleController#becomeActiveLocked` | 深睡会话观测 |
| S39_DOZE_STEP_IDLE | `DeviceIdleController#stepIdleStateLocked` | 深睡状态观测 |
| S40_DOZE_EVENT | `DeviceIdleController#addEvent` | 深睡事件统计 |
| S41_ALARM_ADJUST_IDLE_UNTIL | `AlarmManagerService#adjustIdleUntilTime` | 跳过 idle-until 提前裁切 |
| S42_DOZE_CONSTRAINTS | `DeviceIdleController#updateActiveConstraintsLocked` | 清零强制推进阻塞约束 |
| S46_DOZE_WHITELIST_APPIDS | `DeviceIdleController#updateWhitelistAppIdsLocked` | 内存 AppId 白名单投射 |
| S47_OOM_ADJUSTER | `OomAdjuster#applyOomAdjLSP` | 冻结态 OOM 留存覆写 |
| S48_CACHED_APP_OPTIMIZER | `CachedAppOptimizer#<init>` | 冻结后原生内存压缩 |
| S49_START_SERVICE | `ActiveServices#startServiceLocked` | 后台服务启动闸门 |
| S50_BIND_SERVICE | `ActiveServices#bindServiceLocked` | 后台绑定闸门 |
| S51_ALARM_DELIVER | `AlarmManagerService$DeliveryTracker#deliverLocked` | 冻结态周期 Alarm 延后 |
| S52_ALARM_SET_IMPL | `AlarmManagerService#setImplLocked` | Alarm 排程延后 |
| S53_JOB_READY | `JobSchedulerService#isReadyToBeExecutedLocked` | 冻结态 Job 延后 |
| S54_JOB_COMPLETED | `JobSchedulerService#onJobCompletedLocked` | 链式 Job 退避 |
| S55_FROZEN_SOCKET_RETENTION | `ConnectivityService#destroySockets` | 冻结态消息应用长连接保留 |
| S56_NOTIFICATION_POSTED | `NotificationManagerService#enqueueNotificationInternal` | 推送到达观测与回冻 |
| S57_AUTOFILL_START | `AutofillManagerServiceImpl#startSessionLocked` | 自动填充会话保护 |
| S58_AUTOFILL_END | `AutofillManagerServiceImpl#removeSessionLocked` | 会话结束恢复 |
| S59_CREDENTIAL_START | `CredentialManagerServiceImpl#initiateProviderSessionForRequestLocked` | 通行密钥会话保护 |
| S60_CREDENTIAL_END | `RequestSession#finishSession` | 会话结束恢复 |
| S61 | `BatteryStatsService#noteStartVideo` | 低延迟视频解码保护 |
| S62 | `BatteryStatsService#noteStopVideo` | 视频保护释放 |
| S63 | `BatteryStatsService#noteResetVideo` | 视频保护复位 |
| S64 | `BatteryStatsService#noteStartSensor` | 活跃硬件传感器观测 |
| S65 | `BatteryStatsService#noteStopSensor` | 活跃硬件传感器释放 |
| S71_BOOT_PHASE | `SystemServiceManager#startBootPhase` | Boot phase 1000 后启用副作用 |
| S72_FINISH_BOOTING | `ActivityManagerService#finishBooting` | 开机完成标记 |
