package io.github.wmdhs12138.millet.ipc

/**
 * VMillet（vivo OriginOS 专用版）跨进程 Binder 通道与消息编解码协议定义。
 *
 * 模块只作用于 `system`（system_server）：vivo 的冻结栈
 * `com.vivo.services.freezer.*` 运行在系统服务内，不存在额外的宿主进程。
 */
object VivoIpcContract {

    /** 辅助粘性广播 Action（用于在 registerReceiverWithFeature 中握手传递 Binder） */
    const val ACTION_VMILLET_BINDER = "VMillet-Binder"

    /** Intent Extras 中存放 system_server Binder 的键名 */
    const val BINDER_KEY_SYSTEM = "system"

    /** 客户端注册名称常量（VMillet App 与 PEM 配置回调） */
    const val CLIENT_VMILLET_APP = "VMillet"

    /** PEM（com.vivo.pem）进程的配置热更新回调名 */
    const val CLIENT_VIVO_PEM = "VivoPem"

    /** system_server 侧主服务 AIDL 接口描述符 */
    const val DESCRIPTOR_SYSTEM_SERVICE = "io.github.wmdhs12138.millet.SystemInterface"

    /** App 回调 AIDL 接口描述符 */
    const val DESCRIPTOR_CLIENT_CALLBACK = "io.github.wmdhs12138.millet.ISystemCallback"

    // ==================== SystemBinderService 事务码 ====================
    const val TX_REGISTER_CLIENT = 1          // 注册客户端回调 Binder
    const val TX_UNREGISTER_CLIENT = 2        // 注销客户端回调 Binder
    const val TX_PING_ALIVE = 3               // 存活探测 -> boolean(1)
    const val TX_NOTIFY_PREF_CHANGED = 4      // 配置热更新广播(prefKey)
    const val TX_CHECK_APP_UPDATE = 7         // 检测模块 APK 更新时间
    const val TX_TRIGGER_INIT_CHECK = 8       // 触发启动期全量配置同步
    const val TX_IS_FREEZER_READY = 9         // 查询 vivo FreezerManager 是否就绪 -> boolean(0/1)
    const val TX_GET_RUNTIME_STATUS = 10      // 查询实时状态：就绪位 + 冻结 UID + frameworkApiVersion + Hook 覆盖
    const val TX_THAW_ALL_FROZEN = 11         // 一键解冻当前所有已冻结 UID -> int(count)
    // 事务码 12、13 已停用，保留空编号以兼容历史协议。
    const val TX_GET_PROCESS_SNAPSHOT = 14    // 查询应用进程快照 -> String（ProcessSnapshotProvider 序列化结果）
    const val TX_APPLY_BATTERY_POLICY = 15    // 应用 AOSP 电池优化策略(packageName, noRestrict 0/1) -> int(1=成功)
    const val TX_GET_KERNEL_FREEZER = 16      // 内核冻结器类型 -> String("V2"/"V1"/"NONE"/"UNKNOWN")
    const val TX_GET_FREEZE_STATS = 17        // 查询墓碑统计快照(windowName) -> String (FreezeStatsCodec v1)
    const val TX_RESET_FREEZE_STATS = 18      // 重置墓碑统计计数与持久文件 -> int(1=成功)
    const val TX_GET_DUAL_APPS = 19           // 查询双开空间已安装应用清单 -> String (`pkg|uid|flags`)
    const val TX_QUERY_UID_PACKAGES = 20      // 批量查询完整 UID 的成员包名，只读
    const val TX_CLEANUP_RESIDUE = 21         // 卸载前清理残留（释放 Doze、清理日志统计、还原策略）
    const val TX_DIAGNOSE_APP_FREEZE = 23     // 按需诊断单应用「为什么未冻结」(uid, packageName) -> String
    const val TX_QUERY_VIVO_POWER_MODE = 24   // 查询 vivo 后台耗电管理模式(packageName) -> int(VivoPowerPolicy.*)
    const val TX_GET_CLOUD_LISTS = 25         // 查询 vivo 云名单快照(int force) -> String(VivoCloudListCodec)
    const val TX_SET_VIVO_POWER_MODE = 26     // 设置 vivo 后台耗电管理模式(packageName, mode) -> int(1=成功)
    const val TX_REPORT_AUX_HOOK_COVERAGE = 27 // PEM 等辅助进程上报 Hook 覆盖账本(clientName, wire) -> int(1)

    const val MAX_UID_PACKAGES_QUERY = 512
    const val MAX_CLEANUP_BATTERY_REVERTS = 512

    // TX_QUERY_UID_PACKAGES：请求 int[]（完整 UID，去重后最多 512 个）；响应 int 成功项数，
    // 随后逐项写 int UID + StringList 包名。查询失败的 UID 不写入，成功无成员写空列表。

    // ==================== 尾部扩展字段（向下兼容约定） ====================
    /*
     * TX_GET_RUNTIME_STATUS 回包：
     *   int freezerReady / int supervisorReady / int dozeReady
     *   int[] frozenUids / int frameworkApiVersion
     *   String coverage（HookCoverage.encode()）
     *   String dozeDiagnostics（DozeDiagnostics.encode()）
     *   String liveDoze（DozeLiveState.encode()）
     * 收发两端都必须用 Parcel.dataAvail() 判断剩余长度后再读，缺字段时退化为「未知」而不是 0。
     */

    // ==================== ClientCallback 事务码 ====================
    const val TX_ON_CLIENT_MESSAGE = 1

    const val MSG_IS_UPDATE = "isUpdate"
    const val MSG_REBIND_SYSTEM_BINDER = "__vmillet_rebind_system_binder__"
}
