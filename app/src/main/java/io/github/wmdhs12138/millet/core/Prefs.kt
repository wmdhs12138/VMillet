package io.github.wmdhs12138.millet.core

/**
 * VMillet 配置键名、UI/Hook 共用默认值表、热更新分组枚举与快照模型。
 */
object PrefsKeys {
    const val MODULE_PACKAGE = "io.github.wmdhs12138.vmillet"
    const val PREFS_FILE_NAME = "Settings"

    // 1. 十一个 Boolean 开关
    const val IS_LOG = "isLog"
    const val SIMPLIFY_LOG = "simplifyLog"
    const val DISABLE_KILL = "disableKill"
    const val DISABLE_CHARGE = "disableCharge"

    /**
     * 亮屏时保持冻结：拦截系统 `screen on` 解冻理由。
     * 默认关闭；前台拉起等正常唤醒路径仍会放行。
     */
    const val DISABLE_SCREEN_ON_THAW = "disableScreenOnThaw"

    /**
     * 拦截 PEM/电量与性能后台自动增删 AOSP 省电白名单（`DozeWhiteAppPlugin`）。
     * 独立于 vivo 云 Doze 名单开关；系统设置里的手动修改仍会保留。
     */
    const val BLOCK_ADD_POWER_SAVE_WHITELIST_APPS = "blockAddPowerSaveWhitelistApps"
    const val BATTERY_CHANGE_OBSERVE = "batteryChangeObserve"
    const val LOG_TO_LOCAL = "logToLocal"
    const val DOZE_LOG = "dozeLog"
    const val ENABLE_DOZE = "enableDoze"
    const val SKIP_STATE_CHECK = "skipStateCheck"
    const val DISABLE_MOTION_LISTENER = "disableMotionListener"
    const val FREEZE_STATS = "freezeStats"
    const val FREEZE_DUAL_APP = "freezeDualApp"

    /** 冻结后触发系统原生内存压缩（事件驱动、单 PID 10 分钟冷却、全局 5 秒限速）。 */
    const val POST_FREEZE_COMPACT = "postFreezeCompact"

    /** 屏蔽 vivo 云 Doze 白名单（DeviceIdleController 的 pem_doze_exempt_list 更新）。 */
    const val BLOCK_CLOUD_DOZE_WHITELIST = "blockCloudDozeWhitelist"

    /** 屏蔽 system_server 收到的云端免冻来源（ABE allow_list / 配置免冻名单）。 */
    const val BLOCK_CLOUD_FROZEN_WHITELIST = "blockCloudFrozenWhitelist"

    /**
     * 拦截后台互拉与冗余广播：
     * - 阻止已确认处于后台的第三方应用通过 `startService`/`bindService` 拉起已冻结托管应用（A13–A17）；
     * - 收窄冻结态消息应用的动态广播豁免（A13–A17）并在 A14+ 跳过被动静态清单广播，保留官方推送、网络切换与前台交互。
     */
    const val BLOCK_BG_WAKE = "blockBgWake"

    /**
     * 息屏未充电且冻结态下延后普通周期/高频自重排 Alarm、非加急周期/链式 Job 与自动账号同步。
     *
     * 单一开关同时控制两条延后链路：Alarm 由 `AlarmManagerService` 投递侧拦截，Job 与自动同步由
     * `JobSchedulerService` 就绪判定拦截，两者语义一致（冻结应用在息屏未充电时不做周期唤醒，解冻或
     * 亮屏后交还系统）。
     */
    const val DEFER_FROZEN_PERIODIC = "deferFrozenPeriodic"

    // 2. 应用策略目标集合：主用户包名或双开包名#999
    const val WHITE_APP_SET = "whiteAppSet"
    const val MESSAGE_APP_SET = "messageAppSet"
    const val FORCE_FREEZE_SET = "forceFreezeSet"
    const val BLOCK_THAW_SET = "blockThawSet"
    const val FORBID_SYNC_BINDER_SET = "forbidSyncBinderSet"
    const val NOT_FREEZE_WHEN_HAS_FGS_SET = "notFreezeWhenHasFgsSet"

    /**
     * 忽略网络唤醒：应用在名单内时，`PACKET` / `Net Change` / `Signal` 等网络类解冻理由
     * 不再命中放行表，冻结会一直保持到用户主动打开应用。
     */
    const val IGNORE_NETWORK_WAKE_SET = "ignoreNetworkWakeSet"

    /**
     * 冻结态后台 OOM 优先级留存映射集合，条目格式 `<policyTarget>=<adj>`（如 `com.tencent.mm=500`）。
     */
    const val OOM_PROTECT_SET = "oomProtectSet"

    /**
     * 按需下载网速防误冻集合：冻结闸门触发时仅对名单内应用按需采样双向吞吐，活跃下载期间暂缓冻结。
     */
    const val DOWNLOAD_PROTECT_SET = "downloadProtectSet"

    /**
     * 进程解耦的应用级开关集合。
     *
     * 只有位于该集合中的应用，才会读取 [PROCESS_NEVER_FREEZE_SET] 中配置的进程名单，
     * 并为其提供冻结豁免与同应用可信唤醒能力。
     */
    const val PROCESS_DECOUPLE_APP_SET = "processDecoupleAppSet"

    /**
     * 进程解耦名单，条目格式 `<策略目标>|<进程名>`（如 `com.tencent.mm|com.tencent.mm:push`）。
     * 仅在应用位于 [PROCESS_DECOUPLE_APP_SET] 时生效；命中的进程跳过冻结，
     * 同应用的其他进程仍按原有策略处理。
     */
    const val PROCESS_NEVER_FREEZE_SET = "processNeverFreezeSet"

    // 3. 两个 String 日志配置项
    const val LOG_TYPE = "logType"
    const val LOG_LEVEL = "logLevel"

    // 4. UI 首启引导辅助键（非 22 核心键，备份/重置时一并管理）
    const val IS_FIRST = "isFirst"

    /** 核心键全集（备份 / 重置 / 迁移共用） */
    val ALL_KEYS: Set<String> = linkedSetOf(
        IS_LOG,
        SIMPLIFY_LOG,
        DISABLE_KILL,
        DISABLE_CHARGE,
        DISABLE_SCREEN_ON_THAW,
        BLOCK_ADD_POWER_SAVE_WHITELIST_APPS,
        BATTERY_CHANGE_OBSERVE,
        LOG_TO_LOCAL,
        DOZE_LOG,
        ENABLE_DOZE,
        SKIP_STATE_CHECK,
        DISABLE_MOTION_LISTENER,
        FREEZE_STATS,
        FREEZE_DUAL_APP,
        POST_FREEZE_COMPACT,
        BLOCK_CLOUD_DOZE_WHITELIST,
        BLOCK_CLOUD_FROZEN_WHITELIST,
        BLOCK_BG_WAKE,
        DEFER_FROZEN_PERIODIC,
        WHITE_APP_SET,
        MESSAGE_APP_SET,
        FORCE_FREEZE_SET,
        BLOCK_THAW_SET,
        FORBID_SYNC_BINDER_SET,
        NOT_FREEZE_WHEN_HAS_FGS_SET,
        IGNORE_NETWORK_WAKE_SET,
        OOM_PROTECT_SET,
        DOWNLOAD_PROTECT_SET,
        PROCESS_DECOUPLE_APP_SET,
        PROCESS_NEVER_FREEZE_SET,
        LOG_TYPE,
        LOG_LEVEL
    )
}

/**
 * UI 与 Hook 共用的唯一默认值常量表（修正缺陷 #6）。
 */
object PrefsDefaults {
    // Boolean 默认值
    const val IS_LOG = false
    const val SIMPLIFY_LOG = false
    const val DISABLE_KILL = true
    const val DISABLE_CHARGE = true
    const val DISABLE_SCREEN_ON_THAW = true
    const val BLOCK_ADD_POWER_SAVE_WHITELIST_APPS = true
    const val BATTERY_CHANGE_OBSERVE = false
    const val LOG_TO_LOCAL = false
    const val DOZE_LOG = false
    const val ENABLE_DOZE = true
    const val SKIP_STATE_CHECK = true
    const val DISABLE_MOTION_LISTENER = true
    const val FREEZE_STATS = true
    const val FREEZE_DUAL_APP = true
    const val POST_FREEZE_COMPACT = false
    const val BLOCK_CLOUD_DOZE_WHITELIST = true
    const val BLOCK_CLOUD_FROZEN_WHITELIST = true
    const val BLOCK_BG_WAKE = true
    const val DEFER_FROZEN_PERIODIC = true

    // Set<String> 默认值（保持 LinkedHashSet 顺序语义）
    val WHITE_APP_SET: Set<String> = emptySet()
    val MESSAGE_APP_SET: Set<String> = emptySet()
    val FORCE_FREEZE_SET: Set<String> = emptySet()
    val BLOCK_THAW_SET: Set<String> = emptySet()
    val FORBID_SYNC_BINDER_SET: Set<String> = emptySet()
    val NOT_FREEZE_WHEN_HAS_FGS_SET: Set<String> = emptySet()
    val IGNORE_NETWORK_WAKE_SET: Set<String> = emptySet()
    val OOM_PROTECT_SET: Set<String> = emptySet()
    val DOWNLOAD_PROTECT_SET: Set<String> = emptySet()
    val PROCESS_DECOUPLE_APP_SET: Set<String> = emptySet()
    val PROCESS_NEVER_FREEZE_SET: Set<String> = emptySet()

    // String 默认值
    const val LOG_TYPE = "xposed"
    const val LOG_LEVEL = "debug"

    /**
     * 按键名查询布尔默认值。
     */
    fun booleanDefault(key: String): Boolean = when (key) {
        PrefsKeys.IS_LOG -> IS_LOG
        PrefsKeys.SIMPLIFY_LOG -> SIMPLIFY_LOG
        PrefsKeys.DISABLE_KILL -> DISABLE_KILL
        PrefsKeys.DISABLE_CHARGE -> DISABLE_CHARGE
        PrefsKeys.DISABLE_SCREEN_ON_THAW -> DISABLE_SCREEN_ON_THAW
        PrefsKeys.BLOCK_ADD_POWER_SAVE_WHITELIST_APPS -> BLOCK_ADD_POWER_SAVE_WHITELIST_APPS
        PrefsKeys.BATTERY_CHANGE_OBSERVE -> BATTERY_CHANGE_OBSERVE
        PrefsKeys.LOG_TO_LOCAL -> LOG_TO_LOCAL
        PrefsKeys.DOZE_LOG -> DOZE_LOG
        PrefsKeys.ENABLE_DOZE -> ENABLE_DOZE
        PrefsKeys.SKIP_STATE_CHECK -> SKIP_STATE_CHECK
        PrefsKeys.DISABLE_MOTION_LISTENER -> DISABLE_MOTION_LISTENER
        PrefsKeys.FREEZE_STATS -> FREEZE_STATS
        PrefsKeys.FREEZE_DUAL_APP -> FREEZE_DUAL_APP
        PrefsKeys.POST_FREEZE_COMPACT -> POST_FREEZE_COMPACT
        PrefsKeys.BLOCK_CLOUD_DOZE_WHITELIST -> BLOCK_CLOUD_DOZE_WHITELIST
        PrefsKeys.BLOCK_CLOUD_FROZEN_WHITELIST -> BLOCK_CLOUD_FROZEN_WHITELIST
        PrefsKeys.BLOCK_BG_WAKE -> BLOCK_BG_WAKE
        PrefsKeys.DEFER_FROZEN_PERIODIC -> DEFER_FROZEN_PERIODIC
        else -> false
    }

    /**
     * 按键名查询字符串集合默认值（返回防御性拷贝）。
     */
    fun stringSetDefault(key: String): LinkedHashSet<String> = when (key) {
        PrefsKeys.MESSAGE_APP_SET -> LinkedHashSet(MESSAGE_APP_SET)
        else -> LinkedHashSet()
    }
}

/**
 * 配置热更新分组枚举（按开关组增量重载）。
 * 当 UI 修改某个键并发送跨进程通知时，目标进程仅重载受影响的那一组键。
 */
enum class PrefGroup(val keys: Set<String>) {
    FREEZE_FLAGS(
        setOf(
            PrefsKeys.IS_LOG,
            PrefsKeys.SIMPLIFY_LOG,
            PrefsKeys.DISABLE_KILL,
            PrefsKeys.DISABLE_CHARGE,
            PrefsKeys.DISABLE_SCREEN_ON_THAW,
            PrefsKeys.BLOCK_ADD_POWER_SAVE_WHITELIST_APPS,
            PrefsKeys.BATTERY_CHANGE_OBSERVE,
            PrefsKeys.LOG_TO_LOCAL,
            PrefsKeys.FREEZE_STATS,
            PrefsKeys.FREEZE_DUAL_APP,
            PrefsKeys.POST_FREEZE_COMPACT,
            PrefsKeys.BLOCK_CLOUD_DOZE_WHITELIST,
            PrefsKeys.BLOCK_CLOUD_FROZEN_WHITELIST,
            PrefsKeys.BLOCK_BG_WAKE,
            PrefsKeys.DEFER_FROZEN_PERIODIC,

        )
    ),
    DOZE_FLAGS(
        setOf(
            PrefsKeys.DOZE_LOG,
            PrefsKeys.ENABLE_DOZE,
            PrefsKeys.SKIP_STATE_CHECK,
            PrefsKeys.DISABLE_MOTION_LISTENER
        )
    ),
    APP_SETS(
        setOf(
            PrefsKeys.WHITE_APP_SET,
            PrefsKeys.MESSAGE_APP_SET,
            PrefsKeys.FORCE_FREEZE_SET,
            PrefsKeys.BLOCK_THAW_SET,
            PrefsKeys.FORBID_SYNC_BINDER_SET,
            PrefsKeys.NOT_FREEZE_WHEN_HAS_FGS_SET,
            PrefsKeys.IGNORE_NETWORK_WAKE_SET,
            PrefsKeys.OOM_PROTECT_SET,
            PrefsKeys.DOWNLOAD_PROTECT_SET,
            PrefsKeys.PROCESS_DECOUPLE_APP_SET,
            PrefsKeys.PROCESS_NEVER_FREEZE_SET
        )
    ),
    LOG_CONFIG(
        setOf(
            PrefsKeys.LOG_LEVEL,
            PrefsKeys.LOG_TYPE
        )
    );

    companion object {
        fun fromKey(key: String): PrefGroup? {
            return entries.firstOrNull { key in it.keys }
        }
    }
}

/**
 * 不可变配置快照（对应原模块 FreezeWhitelist / MemData）。
 */
data class PrefsSnapshot(
    // 布尔开关
    val isLog: Boolean = PrefsDefaults.IS_LOG,
    val simplifyLog: Boolean = PrefsDefaults.SIMPLIFY_LOG,
    val disableKill: Boolean = PrefsDefaults.DISABLE_KILL,
    val disableCharge: Boolean = PrefsDefaults.DISABLE_CHARGE,
    val disableScreenOnThaw: Boolean = PrefsDefaults.DISABLE_SCREEN_ON_THAW,
    val blockAddPowerSaveWhitelistApps: Boolean = PrefsDefaults.BLOCK_ADD_POWER_SAVE_WHITELIST_APPS,
    val batteryChangeObserve: Boolean = PrefsDefaults.BATTERY_CHANGE_OBSERVE,
    val logToLocal: Boolean = PrefsDefaults.LOG_TO_LOCAL,
    val freezeStats: Boolean = PrefsDefaults.FREEZE_STATS,
    val freezeDualApp: Boolean = PrefsDefaults.FREEZE_DUAL_APP,
    val postFreezeCompact: Boolean = PrefsDefaults.POST_FREEZE_COMPACT,
    val blockCloudDozeWhitelist: Boolean = PrefsDefaults.BLOCK_CLOUD_DOZE_WHITELIST,
    val blockCloudFrozenWhitelist: Boolean = PrefsDefaults.BLOCK_CLOUD_FROZEN_WHITELIST,
    val blockBgWake: Boolean = PrefsDefaults.BLOCK_BG_WAKE,
    val deferFrozenPeriodic: Boolean = PrefsDefaults.DEFER_FROZEN_PERIODIC,

    // 4 个 Doze 布尔开关
    val dozeLog: Boolean = PrefsDefaults.DOZE_LOG,
    val enableDoze: Boolean = PrefsDefaults.ENABLE_DOZE,
    val skipStateCheck: Boolean = PrefsDefaults.SKIP_STATE_CHECK,
    val disableMotionListener: Boolean = PrefsDefaults.DISABLE_MOTION_LISTENER,

    // 应用策略集合；无后缀条目仅属于主用户
    val whiteAppSet: Set<String> = PrefsDefaults.WHITE_APP_SET,
    val messageAppSet: Set<String> = PrefsDefaults.MESSAGE_APP_SET,
    val forceFreezeSet: Set<String> = PrefsDefaults.FORCE_FREEZE_SET,
    val blockThawSet: Set<String> = PrefsDefaults.BLOCK_THAW_SET,
    val forbidSyncBinderSet: Set<String> = PrefsDefaults.FORBID_SYNC_BINDER_SET,
    val notFreezeWhenHasFgsSet: Set<String> = PrefsDefaults.NOT_FREEZE_WHEN_HAS_FGS_SET,
    val ignoreNetworkWakeSet: Set<String> = PrefsDefaults.IGNORE_NETWORK_WAKE_SET,
    val oomProtectSet: Set<String> = PrefsDefaults.OOM_PROTECT_SET,
    val downloadProtectSet: Set<String> = PrefsDefaults.DOWNLOAD_PROTECT_SET,
    val processDecoupleAppSet: Set<String> = PrefsDefaults.PROCESS_DECOUPLE_APP_SET,
    val processNeverFreezeSet: Set<String> = PrefsDefaults.PROCESS_NEVER_FREEZE_SET,

    // 2 个日志属性
    val logType: String = PrefsDefaults.LOG_TYPE,
    val logLevel: String = PrefsDefaults.LOG_LEVEL
) {
    /** 由 [oomProtectSet] 预解析的 `policyTarget -> adj` 映射表，供热路径与 UI 直接 O(1) 查询。 */
    val oomProtectMap: Map<String, Int> = OomRetentionPolicy.parseMap(oomProtectSet)
}
