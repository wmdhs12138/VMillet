# Doze 与唤醒治理

VMillet 在 vivo 官方冻结栈之外，通过 AOSP 公共入口实现唤醒降噪与深睡增强。
所有开关可在设置页关闭；策略判定在 `core/` 内的纯函数对象中实现并可做 JVM 单测。

## 1. Doze 状态机

- S12 `DeviceIdleController#onStart` 捕获实例并建立 Doze 壳层；
- S13 `motionLocked` 在启用「忽略设备移动」时跳过运动打断；
- S14 `moveToStateLocked` 在强制推进时跳过前置传感阶段；
- S34 `isUpcomingAlarmClock` 在强制推进期间短路；
- S41 `AlarmManagerService#adjustIdleUntilTime` 防止深睡被提前裁切；
- S42 `updateActiveConstraintsLocked` 在强制推进前置阶段清零阻塞约束；
- S38/S39/S40 观测 `becomeActiveLocked` / `stepIdleStateLocked` / `addEvent` 统计深睡会话；
- S46 `updateWhitelistAppIdsLocked` 只向 `DeviceIdleController` 的内存 AppId 名单投射活跃消息应用，
  不修改系统持久化电池优化白名单；`com.vivo.pushservice` 作为核心推送通道保留。

## 2. 广播与服务唤醒治理

- S9/S10：冻结态下跳过第三方后台广播，放行核心网络变化、系统关键广播与 vivo 推送 / FCM 投递；
- S49/S50：阻止后台第三方应用通过 `startService` / `bindService` 互拉调用冻结或已配置强冻的应用；
- S4/S5/S15/S16/S19：记录进程状态、ANR 观测与进程退出清理；
- S47/S48：冻结态 OOM 留存覆写与冻结后系统原生内存压缩。

## 3. 周期任务延后

- S51/S52：`AlarmManagerService` 投递侧延迟冻结应用的普通周期闹钟；
- S53/S54：`JobSchedulerService` 延后非加急周期/链式 Job 与自动账号同步；
- 真实闹钟、加急任务、前台交互、系统关键广播始终放行。
