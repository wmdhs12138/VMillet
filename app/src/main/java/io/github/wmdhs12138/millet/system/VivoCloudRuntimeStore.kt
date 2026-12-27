package io.github.wmdhs12138.millet.system

import io.github.wmdhs12138.millet.core.VivoCloudLists

/**
 * system_server 作用域内的 vivo 云名单收集器。
 *
 * 运行期部分由 Hook 捕获（FrozenConfig / DeviceIdleController），PEM 配置文件部分由
 * [VivoCloudConfigReader] 读取，查询时合并成一份 [VivoCloudLists]。
 */
object VivoCloudRuntimeStore {

    private const val MAX_PACKAGES_PER_LIST = 4096

    private val lock = Any()

    private var nonFreezableByType: Map<String, Set<String>> = emptyMap()
    private var runtimeDozeExempt: Set<String> = emptySet()
    private var backgroundWhite: Set<String> = emptySet()
    private var backgroundBlack: Set<String> = emptySet()
    private var runtimeUpdatedAtMs: Long = 0L

    fun recordNonFreezable(listType: String, packages: Collection<String>) {
        val type = listType.trim()
        if (type.isEmpty()) return
        val clean = sanitize(packages)
        synchronized(lock) {
            val next = LinkedHashMap<String, Set<String>>(nonFreezableByType.size + 1)
            for ((k, v) in nonFreezableByType) {
                if (k != type) next[k] = v
            }
            if (clean.isNotEmpty()) next[type] = clean
            nonFreezableByType = next
            runtimeUpdatedAtMs = System.currentTimeMillis()
        }
    }

    fun recordDozeExempt(packages: Collection<String>) {
        val clean = sanitize(packages)
        synchronized(lock) {
            runtimeDozeExempt = clean
            runtimeUpdatedAtMs = System.currentTimeMillis()
        }
    }

    fun recordBackgroundWhite(packages: Collection<String>) {
        val clean = sanitize(packages)
        synchronized(lock) {
            backgroundWhite = clean
            runtimeUpdatedAtMs = System.currentTimeMillis()
        }
    }

    fun recordBackgroundBlack(packages: Collection<String>) {
        val clean = sanitize(packages)
        synchronized(lock) {
            backgroundBlack = clean
            runtimeUpdatedAtMs = System.currentTimeMillis()
        }
    }

    fun snapshot(forceConfigRead: Boolean = false): VivoCloudLists {
        val config = VivoCloudConfigReader.read(force = forceConfigRead)
        val runtime: Map<String, Set<String>>
        val runtimeDoze: Set<String>
        val bgWhite: Set<String>
        val bgBlack: Set<String>
        val runtimeAt: Long
        synchronized(lock) {
            runtime = nonFreezableByType
            runtimeDoze = runtimeDozeExempt
            bgWhite = backgroundWhite
            bgBlack = backgroundBlack
            runtimeAt = runtimeUpdatedAtMs
        }
        return VivoCloudLists(
            freezeWhite = config.freezeWhite,
            freezeUnfreeze = config.freezeUnfreeze,
            freezeForce = config.freezeForce,
            dozeWhite = config.dozeWhite,
            dozeExempt = config.dozeExempt,
            runtimeNonFreezable = runtime,
            runtimeDozeExempt = runtimeDoze,
            backgroundWhite = bgWhite,
            backgroundBlack = bgBlack,
            configSource = config.source,
            updatedAtMs = maxOf(runtimeAt, VivoCloudConfigReader.lastReadAtMs),
        )
    }

    fun latestNonFreezable(): Map<String, Set<String>> = synchronized(lock) {
        nonFreezableByType
    }

    fun latestDozeExempt(): List<String> = synchronized(lock) {
        runtimeDozeExempt.toList()
    }

    fun onHotReloading() = synchronized(lock) {
        nonFreezableByType = emptyMap()
        runtimeDozeExempt = emptySet()
        backgroundWhite = emptySet()
        backgroundBlack = emptySet()
        runtimeUpdatedAtMs = 0L
    }

    private fun sanitize(packages: Collection<String>): Set<String> {
        if (packages.isEmpty()) return emptySet()
        val result = LinkedHashSet<String>(minOf(packages.size, MAX_PACKAGES_PER_LIST))
        for (raw in packages) {
            if (result.size >= MAX_PACKAGES_PER_LIST) break
            val pkg = raw.trim()
            if (pkg.isNotEmpty()) result.add(pkg)
        }
        return result
    }
}
