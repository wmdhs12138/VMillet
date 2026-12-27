package io.github.wmdhs12138.millet.system

import android.os.Binder
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.PrefsSnapshot
import java.util.concurrent.ConcurrentHashMap

/**
 * 「消息应用」策略的 UID 解析与缓存。
 *
 * vivo 冻结栈不提供内核网络关注表；这里只负责把主用户/双开策略条目解析为受管 UID，
 * 供 FrozenSocketRetention（ConnectivityService Socket 保留）、推送宽限与网络唤醒分支无锁读取。
 */
object MessageAppRegistry {

    private data class Cache(
        val messageAppSet: Set<String>,
        val ignoreNetworkWakeSet: Set<String>,
        val freezeDualApp: Boolean,
        val uids: Set<Int>,
    ) {
        fun matches(prefs: PrefsSnapshot): Boolean =
            freezeDualApp == prefs.freezeDualApp &&
                messageAppSet == prefs.messageAppSet &&
                ignoreNetworkWakeSet == prefs.ignoreNetworkWakeSet
    }

    @Volatile
    private var cache: Cache? = null

    @Volatile
    private var hotReloading: Boolean = false

    /**
     * 供 ConnectivityService 热路径无锁读取活跃消息应用 UID 集合。
     */
    fun getCachedActiveMessageAppUids(prefs: PrefsSnapshot): Set<Int> {
        if (prefs.messageAppSet.isEmpty()) return emptySet()
        cache?.takeIf { it.matches(prefs) }?.let { return it.uids }
        val resolved = resolveActiveMessageAppUids(prefs).toHashSet()
        cache = Cache(
            messageAppSet = prefs.messageAppSet,
            ignoreNetworkWakeSet = prefs.ignoreNetworkWakeSet,
            freezeDualApp = prefs.freezeDualApp,
            uids = resolved,
        )
        return resolved
    }

    /**
     * 解析当前活跃消息应用（未被 `ignoreNetworkWakeSet` 压制）的受管 UID 列表。
     * 主用户条目映射到主用户 UID，双开条目仅在 `freezeDualApp == true` 时映射到双开 UID。
     */
    internal fun resolveActiveMessageAppUids(prefs: PrefsSnapshot): List<Int> {
        val ctx = SystemState.systemContext ?: return emptyList()
        val uids = LinkedHashSet<Int>()
        for (target in prefs.messageAppSet) {
            if (!AppUidUtils.validPolicyTarget(target)) continue
            if (target in prefs.ignoreNetworkWakeSet) continue
            val (packageName, targetUser) = AppUidUtils.decodeQueryTarget(target)
            if (targetUser == AppUidUtils.DUAL_APP_USER_ID && !prefs.freezeDualApp) continue
            val token = Binder.clearCallingIdentity()
            val baseUid = try {
                @Suppress("DEPRECATION")
                ctx.packageManager.getApplicationInfo(packageName, 0).uid
            } catch (_: Throwable) {
                -1
            } finally {
                Binder.restoreCallingIdentity(token)
            }
            if (baseUid <= 0) continue
            if (targetUser == AppUidUtils.DUAL_APP_USER_ID) {
                val dual = AppUidUtils.dualUidOf(baseUid)
                if (dual > 0) uids += dual
            } else {
                uids += baseUid
            }
        }
        return uids.toList()
    }

    fun onHotReloading() {
        hotReloading = true
        cache = null
    }
}
