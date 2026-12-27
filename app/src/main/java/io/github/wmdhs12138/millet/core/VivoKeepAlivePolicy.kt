package io.github.wmdhs12138.millet.core

/**
 * vivo 保活名单的纯策略计算。
 *
 * 把模块的 `messageAppSet` 投影到 `FrozenConfig.mConfigList["alarm_app"]` 时，
 * 必须保留系统/PEM 原生表达式，只增删模块自己投进去的包；这里不依赖 Android，
 * 便于单测覆盖“原生项不被删、撤销时只回滚自己”的边界。
 */
object VivoKeepAlivePolicy {

    /**
     * 需要同步到原生 alarm 名单的包名。
     * 只取主用户；双开目标不投影到包名级原生名单，避免把主用户实例也放开。
     * `ignoreNetworkWakeSet` 明确要求不接收网络唤醒的应用不再进入 alarm 白名单。
     */
    fun resolveAlarmPackages(prefs: PrefsSnapshot): Set<String> {
        val message = AppUidUtils.policyPackagesForUser(
            prefs.messageAppSet,
            AppUidUtils.PRIMARY_USER_ID,
        )
        if (message.isEmpty()) return emptySet()
        val ignoreNetwork = AppUidUtils.policyPackagesForUser(
            prefs.ignoreNetworkWakeSet,
            AppUidUtils.PRIMARY_USER_ID,
        )
        return message.asSequence()
            .filter { it !in ignoreNetwork }
            .toCollection(LinkedHashSet())
    }

    data class Projection(
        val target: Set<String>,
        val projectedAdded: Set<String>,
    )

    /**
     * 计算本次写回原生列表的完整内容。
     *
     * @param current 原生列表当前值（可能已经包含上一轮模块投影）
     * @param previouslyAdded 上一轮模块实际新增的包
     * @param desired 本轮希望模块保留的包
     */
    fun project(
        current: Set<String>,
        previouslyAdded: Set<String>,
        desired: Set<String>,
    ): Projection {
        val native = current - previouslyAdded
        val target = LinkedHashSet<String>(native.size + desired.size).apply {
            addAll(native)
            addAll(desired)
        }
        // 只把“原生列表里没有、确实由模块新增”的项记进投影账本；
        // 原本就是原生项的应用即使同时也是消息应用，也不能在撤销时被误删。
        val projectedAdded = desired.filterTo(LinkedHashSet()) { it !in native }
        return Projection(target, projectedAdded)
    }
}
