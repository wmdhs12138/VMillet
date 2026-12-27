package io.github.wmdhs12138.millet.system

import android.os.Binder
import android.os.IBinder
import android.os.ResultReceiver
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.FrozenSensorState
import io.github.wmdhs12138.millet.core.HookMode
import io.github.wmdhs12138.millet.core.HookSpec
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.XReflect
import java.io.FileDescriptor

/**
 * 冻结应用的硬件传感器联动控制器（vivo 版）。
 *
 * 模块在冻结成功后通过 vivo Android 17 sensorservice 的
 * `set-uid-state <package> idle --user <userId>` / `reset-uid-state` 命令暂停/恢复
 * 应用传感器（旧版 `sensorsControl stop/resume` 在 vivo 上不存在），全部在
 * BackgroundMemoryExecutor 上异步串行执行（零轮询），
 * 并在解冻、进程退出与热重载/卸载时保证恢复。
 */
object FrozenSensorController {

    private const val CLASS_BATTERY_STATS_SERVICE = "com.android.server.am.BatteryStatsService"

    private val SENSOR_TOKEN = Any()
    private val serviceLock = Any()
    private val dispatchLock = Any()
    private val state = FrozenSensorState()

    @Volatile
    private var hotReloading: Boolean = false

    @Volatile
    private var sensorServiceBinder: IBinder? = null

    @Volatile
    private var sensorControlUnsupported: Boolean = false

    @Volatile
    private var shellCommandLogged: Boolean = false

    /**
     * S64: BatteryStatsService#noteStartSensor(int uid, int sensor)
     * Passively tracks active hardware sensor handles per managed UID for on-demand diagnosis.
     */
    fun buildS64NoteStartSensorHook(): HookSpec = HookSpec(
        id = "S64",
        name = "BatteryStatsService#noteStartSensor",
        targetClass = CLASS_BATTERY_STATS_SERVICE,
        methodName = "noteStartSensor",
        paramTypes = listOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
        mode = HookMode.AFTER,
        after = { param ->
            if (hotReloading || param.throwable != null || param.isSkipped) return@HookSpec
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val sensor = param.args.getOrNull(1) as? Int ?: return@HookSpec
            if (AppUidUtils.isManagedAppUid(uid)) {
                state.onSensorStarted(uid, sensor)
            }
        },
    )

    /**
     * S65: BatteryStatsService#noteStopSensor(int uid, int sensor)
     */
    fun buildS65NoteStopSensorHook(): HookSpec = HookSpec(
        id = "S65",
        name = "BatteryStatsService#noteStopSensor",
        targetClass = CLASS_BATTERY_STATS_SERVICE,
        methodName = "noteStopSensor",
        paramTypes = listOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
        mode = HookMode.AFTER,
        after = { param ->
            if (hotReloading || param.throwable != null || param.isSkipped) return@HookSpec
            val uid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val sensor = param.args.getOrNull(1) as? Int ?: return@HookSpec
            if (AppUidUtils.isManagedAppUid(uid)) {
                state.onSensorStopped(uid, sensor)
            }
        },
    )

    fun onUidsFrozen(
        uids: Collection<Int>,
        fromVmilletBridge: Boolean = false,
        reason: String = "",
    ) {
        if (hotReloading || sensorControlUnsupported || uids.isEmpty()) return
        for (uid in uids) {
            if (!AppUidUtils.isManagedAppUid(uid)) continue
            val shouldLink = FrozenSensorState.shouldLinkSensorFreeze(
                fromVmilletBridge = fromVmilletBridge,
                isDualApp = AppUidUtils.isDualAppUid(uid),
                reason = reason,
            )
            if (!shouldLink) continue
            val gen = state.onFreezeQueued(uid) ?: continue
            BackgroundMemoryExecutor.post(SENSOR_TOKEN) {
                if (hotReloading || sensorControlUnsupported) return@post
                if (SystemState.isSystemAppUid(uid)) return@post
                val stillFrozen = SystemState.isUidFrozen(uid)
                val dispatched = synchronized(dispatchLock) {
                    if (hotReloading || sensorControlUnsupported) return@post
                    if (!state.shouldApplyStop(uid, gen, stillFrozen)) return@post
                    dispatchSensorsControl(uid, allow = false)
                }
                if (!dispatched) {
                    state.onStopDispatchFailed(uid)
                } else if (PrefReader.systemPrefs.isLog) {
                    Logger.info("传感器冻结联动已暂停: uid=$uid reason=$reason")
                }
            }
        }
    }

    fun onUidThawed(uid: Int) {
        if (hotReloading || !AppUidUtils.isManagedAppUid(uid)) return
        if (!state.onThaw(uid)) return
        BackgroundMemoryExecutor.post(SENSOR_TOKEN) {
            if (state.consumeStoppedForResume(uid)) {
                dispatchSensorsControl(uid, allow = true)
            }
        }
    }

    fun onUidsThawed(uids: Collection<Int>) {
        if (hotReloading || uids.isEmpty()) return
        for (uid in uids) {
            onUidThawed(uid)
        }
    }

    fun onAllThawed() {
        if (hotReloading) return
        val toResume = state.onAllThawed()
        if (toResume.isEmpty()) return
        BackgroundMemoryExecutor.post(SENSOR_TOKEN) {
            for (uid in toResume) {
                if (state.consumeStoppedForResume(uid)) {
                    dispatchSensorsControl(uid, allow = true)
                }
            }
        }
    }

    fun onProcessRemoved(uid: Int) {
        if (hotReloading || !AppUidUtils.isManagedAppUid(uid)) return
        if (!state.isStopped(uid) && state.activeSensorCount(uid) == 0) return
        BackgroundMemoryExecutor.post(SENSOR_TOKEN) {
            if (hotReloading) return@post
            if (!SystemState.isUidFrozen(uid)) {
                val shouldResume = state.onThaw(uid) && state.consumeStoppedForResume(uid)
                if (shouldResume) {
                    synchronized(dispatchLock) {
                        dispatchSensorsControl(uid, allow = true)
                    }
                }
                state.clearUidSensors(uid)
            }
        }
    }

    fun isControlledByModule(uid: Int): Boolean = state.isStopped(uid)

    fun activeSensorCount(uid: Int): Int = state.activeSensorCount(uid)

    fun onHotReloading() {
        val toResume = synchronized(dispatchLock) {
            hotReloading = true
            try {
                BackgroundMemoryExecutor.removeCallbacksAndMessages(SENSOR_TOKEN)
            } catch (_: Throwable) {
            }
            state.drainAllStoppedForCleanup()
        }
        for (uid in toResume) {
            try { dispatchSensorsControl(uid, allow = true) } catch (_: Throwable) {}
        }
        synchronized(serviceLock) {
            sensorServiceBinder = null
        }
    }

    private fun resolveSensorServiceBinder(): IBinder? {
        val cached = sensorServiceBinder
        if (cached != null && cached.isBinderAlive) return cached
        synchronized(serviceLock) {
            val existing = sensorServiceBinder
            if (existing != null && existing.isBinderAlive) return existing
            val resolved = runCatching {
                Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String::class.java)
                    .invoke(null, "sensorservice") as? IBinder
            }.getOrNull()
            sensorServiceBinder = resolved
            return resolved
        }
    }

    private fun dispatchSensorsControl(uid: Int, allow: Boolean): Boolean {
        if (sensorControlUnsupported) return false
        val token = Binder.clearCallingIdentity()
        return try {
            val binder = resolveSensorServiceBinder() ?: return false
            val packageName = resolvePackageForUid(uid) ?: run {
                Logger.warn("sensorservice 联动无法解析包名: uid=$uid allow=$allow")
                return false
            }
            val userId = AppUidUtils.userIdOf(uid)
            val args = if (allow) {
                arrayOf("reset-uid-state", packageName, "--user", userId.toString())
            } else {
                arrayOf("set-uid-state", packageName, "idle", "--user", userId.toString())
            }
            val method = shellCommandMethod ?: run {
                sensorControlUnsupported = true
                Logger.alwaysWarn("sensorservice 联动不可用: IBinder.shellCommand 不存在")
                return false
            }
            method.invoke(
                binder,
                FileDescriptor.out,
                FileDescriptor.out,
                FileDescriptor.out,
                args,
                null,
                ResultReceiver(null),
            )
            if (!shellCommandLogged) {
                shellCommandLogged = true
                Logger.alwaysInfo("sensorservice UID 状态联动已启用: package=$packageName user=$userId")
            }
            true
        } catch (e: SecurityException) {
            sensorControlUnsupported = true
            Logger.alwaysWarn("sensorservice 联动不可用(SecurityException): ${e.message}")
            false
        } catch (e: UnsupportedOperationException) {
            sensorControlUnsupported = true
            Logger.alwaysWarn("sensorservice 联动不可用(UnsupportedOperationException): ${e.message}")
            false
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            if (cause is SecurityException || cause is UnsupportedOperationException) {
                sensorControlUnsupported = true
                Logger.alwaysWarn("sensorservice 联动不可用: ${cause.javaClass.simpleName}")
            } else if (cause is NoSuchMethodException) {
                sensorControlUnsupported = true
                Logger.alwaysWarn("sensorservice 联动不可用: ${cause.javaClass.simpleName}")
            } else {
                Logger.warn("sensorservice 联动调用失败(uid=$uid, allow=$allow): ${cause.javaClass.simpleName}")
            }
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun resolvePackageForUid(uid: Int): String? =
        SystemState.getPackagesForUidBlocking(uid).firstOrNull()
            ?: SystemState.getPackageNameForUid(uid)

    private val shellCommandMethod: java.lang.reflect.Method? by lazy {
        runCatching {
            val shellCallbackClass = Class.forName("android.os.ShellCallback")
            Class.forName("android.os.IBinder").getMethod(
                "shellCommand",
                FileDescriptor::class.java,
                FileDescriptor::class.java,
                FileDescriptor::class.java,
                Array<String>::class.java,
                shellCallbackClass,
                ResultReceiver::class.java,
            )
        }.getOrNull()
    }
}
