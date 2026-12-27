package io.github.wmdhs12138.millet.core

/**
 * 钩子里纯判定的集中处。
 * Hook 主体只能在设备上跑（反射、系统字段、无 Android 单测环境），
 * 这里收敛不含副作用的判断，供 JVM 单元测试锁定行为。
 */
object HookDecisions {

    /** DeviceIdleController 的 QUICK_DOZE_DELAY 状态值（Android 15+ 新增）。 */
    const val STATE_QUICK_DOZE_DELAY = 7

    /** DeviceIdleController 的 INACTIVE 状态值（熄屏后进入浅睡前的等待态）。 */
    const val STATE_INACTIVE = 1

    /** DeviceIdleController 的 LOCATING 状态值（进入 IDLE 前的最后前置态）。 */
    const val STATE_LOCATING = 4

    /** DeviceIdleController 的 IDLE_MAINTENANCE 状态值（深睡维护态）。 */
    const val STATE_IDLE_MAINTENANCE = 6

    /** AlarmManagerService 中标记 `DeviceIdleController.deep` 的 `FLAG_IDLE_UNTIL` 位（1 << 4）。 */
    const val ALARM_FLAG_IDLE_UNTIL = 16

    /** 息屏快速冻结钳位阈值。 */
    const val FAST_SCREEN_OFF_FREEZE_MS = 5_000

    /**
     * S14：`moveToStateLocked(IDLE_PENDING)` 的跳过目标状态。
     */
    fun skipIdlePendingTargetState(forceIdle: Boolean?): Int =
        if (forceIdle == true) STATE_LOCATING else STATE_IDLE_MAINTENANCE

    /** S34：强制推进期间短路 `isUpcomingAlarmClock`。 */
    fun bypassUpcomingAlarmWhileForced(forceIdle: Boolean?, state: Int? = null): Boolean =
        forceIdle == true

    /** S41：强制深睡期间跳过 AlarmManager 对 IDLE_UNTIL 的提前裁切。 */
    fun bypassAlarmIdleUntilFuzz(
        forceIdle: Boolean?,
        dozeEnabled: Boolean,
        alarmFlags: Int?,
    ): Boolean = forceIdle == true &&
        dozeEnabled &&
        alarmFlags != null &&
        (alarmFlags and ALARM_FLAG_IDLE_UNTIL) != 0

    /** S42：强制推进经过前置阶段时清零阻塞约束计数。 */
    fun clearBlockingConstraintsWhileForced(
        forceIdle: Boolean?,
        dozeEnabled: Boolean,
        state: Int?,
    ): Boolean = forceIdle == true && dozeEnabled && state != null && state in 1..4

    /** S40：`DeviceIdleController#addEvent` 的事件码折算成深度睡眠状态。 */
    fun dozeEventToState(eventCode: Int): Int? = when (eventCode) {
        4 -> 5
        5 -> 6
        1 -> 0
        else -> null
    }

    /** 深睡网络可达性需保留在 Doze 白名单内的 vivo 系统推送通道包名。 */
    val DOZE_PROTECTED_SYSTEM_PACKAGES: Set<String> = setOf(
        "com.vivo.pushservice",
    )

    /** 计算应保持深睡网络可达（仅投射进 DeviceIdleController 内存白名单）的活跃消息应用包名集合。 */
    fun resolveMessageDozePackages(prefs: PrefsSnapshot): LinkedHashSet<String> {
        val result = LinkedHashSet<String>()
        for (raw in prefs.messageAppSet) {
            if (!AppUidUtils.validPolicyTarget(raw)) continue
            if (raw in prefs.ignoreNetworkWakeSet) continue
            val (pkg, _) = AppUidUtils.decodeQueryTarget(raw)
            result.add(pkg)
        }
        return result
    }

    /**
     * S9 / S10：目标冻结进程是否应豁免「跳过动态广播」。
     */
    fun isFrozenBroadcastExempt(
        packageName: String?,
        uid: Int,
        isSystemApp: Boolean,
        prefs: PrefsSnapshot,
    ): Boolean {
        if (isSystemApp) return true
        if (packageName.isNullOrEmpty()) return false
        if (AppUidUtils.containsPolicyTarget(prefs.whiteAppSet, packageName, uid)) return true
        val muted = AppUidUtils.containsPolicyTarget(prefs.ignoreNetworkWakeSet, packageName, uid)
        return !muted && AppUidUtils.containsPolicyTarget(prefs.messageAppSet, packageName, uid)
    }

    /** 冻结态广播跳过策略中需放行的核心网络状态变更动作。 */
    val NETWORK_STATE_BROADCAST_ACTIONS: Set<String> = setOf(
        "android.net.conn.CONNECTIVITY_CHANGE",
        "android.net.wifi.STATE_CHANGE",
        "android.net.wifi.WIFI_STATE_CHANGED",
        "android.net.conn.INET_CONDITION_ACTION",
    )

    fun isNetworkStateBroadcastAction(action: String?): Boolean =
        !action.isNullOrEmpty() && action in NETWORK_STATE_BROADCAST_ACTIONS

    fun shouldSkipFrozenBroadcast(action: String?): Boolean =
        !isNetworkStateBroadcastAction(action)

    /** 判断进程名是否属于模块实际挂载 Hook 的核心目标进程（system_server）。 */
    fun isCoreTargetProcess(processName: String?): Boolean =
        processName == "system" ||
            processName == "android" ||
            processName == "system_server" ||
            processName == "com.vivo.pem" ||
            processName == "com.pemPieProcess"
}
