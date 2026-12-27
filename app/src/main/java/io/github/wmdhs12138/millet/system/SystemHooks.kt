package io.github.wmdhs12138.millet.system

import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Bundle
import android.os.Process
import io.github.libxposed.api.XposedInterface
import io.github.wmdhs12138.millet.core.ActiveImeTracker
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.HookInstallRegistry
import io.github.wmdhs12138.millet.core.HookMode
import io.github.wmdhs12138.millet.core.HookSpec
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.ModernHookInstaller
import io.github.wmdhs12138.millet.core.PrefGroup
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.PrefsKeys
import io.github.wmdhs12138.millet.core.RomCapabilities
import io.github.wmdhs12138.millet.ipc.VivoIpcContract
import io.github.wmdhs12138.millet.ipc.SystemBinderService

/**
 * system_server 作用域全部安装点总装入口（vivo / OriginOS 版）。
 *
 * 冻结栈：VivoFreezeHooks（V2–V12 + S21 + S71/S72）+ 通用 AOSP Hook（广播/Doze/进程/查杀/OOM/延迟等）。
 * 原平台专属点位在 vivo 上不存在，已整体替换为 vivo 冻结栈适配。
 */
object SystemHooks {

    private const val CLASS_AMS = "com.android.server.am.ActivityManagerService"
    private const val CLASS_IAPPLICATION_THREAD = "android.app.IApplicationThread"
    private const val CLASS_IINTENT_RECEIVER = "android.content.IIntentReceiver"

    private fun registerPrefReloadCallback() {
        PrefReader.onSystemGroupReloaded = { changedKey, group, snapshot ->
            when (group) {
                PrefGroup.FREEZE_FLAGS -> {
                    if (changedKey == PrefsKeys.SIMPLIFY_LOG && !snapshot.simplifyLog) {
                        SystemState.clearAllPidFreezeRecords()
                    }
                    if (changedKey == PrefsKeys.IS_LOG || changedKey == PrefsKeys.BATTERY_CHANGE_OBSERVE) {
                        BroadcastAndDozeHooks.updateBatteryObservation(snapshot.isLog || snapshot.batteryChangeObserve)
                    }
                    if (changedKey == PrefsKeys.FREEZE_STATS) {
                        FreezeStatsRecorder.onEnabledChanged(snapshot.freezeStats)
                    }
                    if (changedKey == PrefsKeys.FREEZE_DUAL_APP) {
                        if (snapshot.freezeDualApp) {
                            ForceFreezeBridge.applyAsync(force = true)
                        }
                    }
                    if (changedKey == PrefsKeys.POST_FREEZE_COMPACT) {
                        PostFreezeCompactor.onEnabledChanged(snapshot.postFreezeCompact)
                    }
                    if (changedKey == PrefsKeys.DEFER_FROZEN_PERIODIC) {
                        FrozenAlarmDeferral.onEnabledChanged(snapshot.deferFrozenPeriodic)
                        FrozenJobAndSyncDeferral.onEnabledChanged(snapshot.deferFrozenPeriodic)
                    }
                    if (changedKey == PrefsKeys.BLOCK_CLOUD_DOZE_WHITELIST ||
                        changedKey == PrefsKeys.BLOCK_CLOUD_FROZEN_WHITELIST
                    ) {
                        runCatching { VivoCloudHooks.syncBlockingState(snapshot) }
                            .onFailure { Logger.error("热同步云名单屏蔽状态失败", it) }
                    }
                    if (changedKey == "*") {
                        PostFreezeCompactor.onEnabledChanged(snapshot.postFreezeCompact)
                        FrozenAlarmDeferral.onEnabledChanged(snapshot.deferFrozenPeriodic)
                        FrozenJobAndSyncDeferral.onEnabledChanged(snapshot.deferFrozenPeriodic)
                        runCatching { VivoCloudHooks.syncBlockingState(snapshot) }
                            .onFailure { Logger.error("热同步云名单屏蔽状态失败", it) }
                    }
                }

                PrefGroup.DOZE_FLAGS -> BroadcastAndDozeHooks.onDozeConfigChanged()

                PrefGroup.APP_SETS -> {
                    if (changedKey == PrefsKeys.MESSAGE_APP_SET ||
                        changedKey == PrefsKeys.IGNORE_NETWORK_WAKE_SET ||
                        changedKey == PrefsKeys.BLOCK_THAW_SET ||
                        changedKey == "*"
                    ) {
                        runCatching { BroadcastAndDozeHooks.scheduleMessageDozeSync() }
                            .onFailure { Logger.error("刷新消息应用 Doze 投射失败", it) }
                        runCatching { VivoKeepAliveSync.scheduleSync() }
                            .onFailure { Logger.error("刷新 vivo 消息保活名单失败", it) }
                    }
                    if (changedKey == PrefsKeys.WHITE_APP_SET || changedKey == "*") {
                        runCatching { SystemState.thawWhitelistedFrozenUids(snapshot.whiteAppSet) }
                            .onFailure { Logger.error("解冻免冻白名单应用失败", it) }
                    }
                    if (changedKey == PrefsKeys.OOM_PROTECT_SET ||
                        changedKey == PrefsKeys.WHITE_APP_SET ||
                        changedKey == "*"
                    ) {
                        OomRetentionController.onConfigReloaded(snapshot)
                    }
                    if (changedKey == PrefsKeys.BLOCK_THAW_SET || changedKey == "*") {
                        FrozenAlarmDeferral.onBlockThawSetChanged()
                    }
                    if (changedKey == PrefsKeys.FORCE_FREEZE_SET) {
                        ForceFreezeBridge.applyAsync()
                    }
                }

                else -> Unit
            }
        }
    }

    /** 原 S1（握手通道）：AMS registerReceiverWithFeature，向模块 App 回传 system Binder。 */
    private fun buildS1RegisterReceiverHook(): HookSpec = HookSpec(
        id = "S1",
        name = "ActivityManagerService#registerReceiverWithFeature",
        targetClass = CLASS_AMS,
        methodName = "registerReceiverWithFeature",
        paramTypes = listOf(
            CLASS_IAPPLICATION_THREAD,
            String::class.java,
            String::class.java,
            String::class.java,
            CLASS_IINTENT_RECEIVER,
            IntentFilter::class.java,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        ),
        paramResolver = { _, clazz ->
            val match = clazz.declaredMethods.firstOrNull {
                it.name == "registerReceiverWithFeature" &&
                    it.parameterTypes.any { pt -> pt == IntentFilter::class.java }
            }
            match?.parameterTypes?.toList()
        },
        mode = HookMode.BEFORE,
        before = { param ->
            val filter = param.args.firstNotNullOfOrNull { it as? IntentFilter } ?: return@HookSpec
            if (filter.hasAction(VivoIpcContract.ACTION_VMILLET_BINDER)) {
                val callingUid = Binder.getCallingUid()
                if (!isAuthorizedBinderHandshakeUid(callingUid)) {
                    Logger.alwaysWarn("S1: 拒绝未授权进程握手请求: uid=$callingUid")
                    return@HookSpec
                }
                val bundle = Bundle()
                for ((key, binder) in SystemBinderService.binderMap) {
                    bundle.putBinder(key, binder)
                }
                val replyIntent = Intent().apply {
                    putExtras(bundle)
                }
                Logger.alwaysInfo("S1: 命中 Binder 注册握手请求, 返回 binders: " + SystemBinderService.binderMap.keys)
                param.result = replyIntent
            }
        }
    )

    private fun isAuthorizedBinderHandshakeUid(callingUid: Int): Boolean {
        if (callingUid == Process.SYSTEM_UID || callingUid == Process.ROOT_UID) return true
        if (AppUidUtils.userIdOf(callingUid) != AppUidUtils.PRIMARY_USER_ID) return false
        val token = Binder.clearCallingIdentity()
        return try {
            val pm = SystemState.systemContext?.packageManager ?: return false
            val pkgs = pm.getPackagesForUid(callingUid) ?: return false
            pkgs.any { it == PrefsKeys.MODULE_PACKAGE }
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun buildAnrSpecs(): List<HookSpec> = listOf(
        AnrAndProcessHooks.buildS4AddProcessNameHook(),
        AnrAndProcessHooks.buildS15RemoveProcessNameHook(),
        AnrAndProcessHooks.buildS16HandleProcessStartedHook(),
        AnrAndProcessHooks.buildS5ProcessErrorAnrHook(),
    )

    private fun buildCommonSpecs(classLoader: ClassLoader): List<HookSpec> = listOf(
        // 广播 / Doze / 省电（AOSP 类，vivo 同样存在）
        BroadcastAndDozeHooks.buildS9BroadcastSkipPolicyHook(),
        BroadcastAndDozeHooks.buildS9StaticBroadcastSkipHook(),
        BroadcastAndDozeHooks.buildS10BroadcastQueueDeliverHook(),
        BroadcastAndDozeHooks.buildS11AmsSetSystemProcessHook(),
        BroadcastAndDozeHooks.buildS12DeviceIdleOnStartHook(),
        BroadcastAndDozeHooks.buildS13DeviceIdleMotionLockedHook(),
        BroadcastAndDozeHooks.buildS14DeviceIdleMoveToStateHook(),
        BroadcastAndDozeHooks.buildS34DeviceIdleUpcomingAlarmHook(),
        BroadcastAndDozeHooks.buildS38DeviceIdleBecomeActiveHook(),
        BroadcastAndDozeHooks.buildS39DeviceIdleStepStateHook(),
        BroadcastAndDozeHooks.buildS40DeviceIdleEventHook(),
        BroadcastAndDozeHooks.buildS41AlarmAdjustIdleUntilHook(),
        BroadcastAndDozeHooks.buildS42DeviceIdleConstraintsHook(),
        BroadcastAndDozeHooks.buildS46DeviceIdleWhitelistAppIdsHook(),
        // OOM / 压缩
        OomRetentionController.buildS47OomAdjusterHook(classLoader),
        PostFreezeCompactor.buildS48CachedAppOptimizerInitHook(),
        // 后台服务唤醒闸门
        BackgroundServiceWakeGate.buildS49StartServiceHook(),
        BackgroundServiceWakeGate.buildS50BindServiceHook(),
        // Alarm / Job 延后
        FrozenAlarmDeferral.buildS51AlarmDeliverHook(),
        FrozenAlarmDeferral.buildS52AlarmSetImplHook(),
        FrozenJobAndSyncDeferral.buildS53JobReadyHook(),
        FrozenJobAndSyncDeferral.buildS54JobCompletedHook(),
        // 自动填充 / 凭据会话保护
        AutofillCredentialShield.buildS57AutofillStartHook(),
        AutofillCredentialShield.buildS58AutofillEndHook(),
        AutofillCredentialShield.buildS59CredentialStartHook(),
        AutofillCredentialShield.buildS60CredentialEndHook(),
        // 硬件编解码与传感器追踪
        HardwareCodecGuard.buildS61NoteStartVideoHook(),
        HardwareCodecGuard.buildS62NoteStopVideoHook(),
        HardwareCodecGuard.buildS63NoteResetVideoHook(),
        FrozenSensorController.buildS64NoteStartSensorHook(),
        FrozenSensorController.buildS65NoteStopSensorHook(),
    )

    /**
     * 在 system_server 中通过 Modern LibXposed (API 102) 安装全部系统侧 Hook。
     */
    fun installAllModern(xposed: XposedInterface, classLoader: ClassLoader) {
        registerPrefReloadCallback()
        VivoKeepAliveSync.init(classLoader)
        BroadcastAndDozeHooks.onStandbyExitedListener = { reason ->
            FrozenAlarmDeferral.onStandbyExited(reason)
            FrozenJobAndSyncDeferral.onStandbyExited(reason)
        }

        // 1. vivo 冻结栈核心 Hook（V2–V12）
        ModernHookInstaller.installAll(
            xposed,
            classLoader,
            RomCapabilities.filterInstallable(VivoFreezeHooks.buildSpecs(), classLoader, "vivo 冻结栈")
        )
        // 立即获取 FreezerManager 单例（不 hook getInstance，避免其被高频调用时产生额外开销）
        VivoFreezer.acquire(classLoader)?.let { SystemState.onVivoFreezerManager(it) }

        // 2. 握手通道 + AOSP 通用 Hook
        ModernHookInstaller.installAll(
            xposed,
            classLoader,
            RomCapabilities.filterInstallable(
                buildAnrSpecs() + buildS1RegisterReceiverHook() + buildCommonSpecs(classLoader),
                classLoader,
                "系统侧"
            )
        )

        // 3. ANR 动态方法扫描
        AnrAndProcessHooks.installS19AnrHelperHooksModern(xposed, classLoader)

        // 4. 冻结态长连接保护（ConnectivityService，AOSP 14+）
        FrozenSocketRetention.install(xposed, classLoader)

        // 5. 消息应用切网短解冻与通知观测
        MessageAppWakeWindow.installNotificationHook(xposed, classLoader)

        VivoFreezeHooks.onFrameworkReadyMaybe()
        Logger.alwaysWarn("Hook 安装结果[系统侧]: ${HookInstallRegistry.summary()}")
    }

    /** 热重载卸载前回收 system_server 侧的资源与回调。 */
    fun onHotReloading() {
        try { ModuleCleanupManager.unregisterUninstallReceiver() } catch (_: Throwable) {}
        try { ForceFreezeBridge.onHotReloading() } catch (_: Throwable) {}
        try { BroadcastAndDozeHooks.onHotReloading() } catch (_: Throwable) {}
        try { FreezeStatsRecorder.onHotReloading() } catch (_: Throwable) {}
        try { VivoFreezeHooks.onHotReloading() } catch (_: Throwable) {}
        try { VivoCloudHooks.onHotReloading() } catch (_: Throwable) {}
        try { ActiveImeTracker.onHotReloading() } catch (_: Throwable) {}
        try { SystemBinderService.onHotReloading() } catch (_: Throwable) {}
        try { ForegroundState.stop() } catch (_: Throwable) {}
        try { FreezeRejectionTracker.clear() } catch (_: Throwable) {}
        try { OomRetentionController.onHotReloading() } catch (_: Throwable) {}
        try { PostFreezeCompactor.onHotReloading() } catch (_: Throwable) {}
        try { FrozenAlarmDeferral.onHotReloading() } catch (_: Throwable) {}
        try { FrozenJobAndSyncDeferral.onHotReloading() } catch (_: Throwable) {}
        try { MessageAppRegistry.onHotReloading() } catch (_: Throwable) {}
        try { FrozenSocketRetention.onHotReloading() } catch (_: Throwable) {}
        try { MessageAppWakeWindow.onHotReloading() } catch (_: Throwable) {}
        try { BackgroundServiceWakeGate.onHotReloading() } catch (_: Throwable) {}
        try { OnDemandDownloadShield.onHotReloading() } catch (_: Throwable) {}
        try { AutofillCredentialShield.onHotReloading() } catch (_: Throwable) {}
        try { HardwareCodecGuard.onHotReloading() } catch (_: Throwable) {}
        try { BackgroundMemoryExecutor.onHotReloading() } catch (_: Throwable) {}
        try { FrozenSensorController.onHotReloading() } catch (_: Throwable) {}
        try { io.github.wmdhs12138.millet.core.ModernInvokerCache.clear() } catch (_: Throwable) {}
        try { io.github.wmdhs12138.millet.core.UidPackageCache.shutdown() } catch (_: Throwable) {}
        try { SystemState.onHotReloading() } catch (_: Throwable) {}
        BroadcastAndDozeHooks.onStandbyExitedListener = null
        PrefReader.onSystemGroupReloaded = null
    }
}
