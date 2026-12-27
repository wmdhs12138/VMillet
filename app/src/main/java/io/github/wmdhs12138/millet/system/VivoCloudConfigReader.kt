package io.github.wmdhs12138.millet.system

import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.RootHelper
import io.github.wmdhs12138.millet.core.UeppConfigParser
import io.github.wmdhs12138.millet.core.VersionGate
import java.io.File

/**
 * 读取 PEM（PowerEffectManager）的 UEPP 官方配置文件。
 *
 * PEM 的插件配置先查云下发目录 `/data/bbkcore/pem/uepp/unified/<pluginId>/`，按
 * oem model → product model → platform → solution → default 的优先级选文件；没有云下发
 * 覆盖时回退到系统内置的 `/system/etc/uepp/plugins/<pluginId>/default.xml`。
 *
 * 这里只做文件读取；PEM 进程内的 white_list 屏蔽由 `VivoPemHooks` 负责。读取失败的
 * 情况（SELinux 或目录不存在）静默退化为空，界面仍会显示 system_server 运行期捕获的名单。
 */
object VivoCloudConfigReader {

    private const val FREEZE_PLUGIN = "com.ueppp.misc.appstate.FreezeApp"
    private const val DOZE_PLUGIN = "com.ueppp.misc.doze.DozeWhiteAppPlugin"
    private const val SYSTEM_PLUGIN_ROOT = "/system/etc/uepp/plugins"
    private const val UNIFIED_PLUGIN_ROOT = "/data/bbkcore/pem/uepp/unified"
    private const val CACHE_TTL_MS = 15_000L

    data class Snapshot(
        val freezeWhite: Set<String> = emptySet(),
        val freezeUnfreeze: Set<String> = emptySet(),
        val freezeForce: Set<String> = emptySet(),
        val dozeWhite: Set<String> = emptySet(),
        val dozeExempt: Set<String> = emptySet(),
        val source: String = "",
    )

    @Volatile
    private var cached: Snapshot? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    /** 最近一次实际读取配置文件的时间（缓存命中不刷新）。 */
    val lastReadAtMs: Long get() = cachedAtMs

    fun read(force: Boolean = false): Snapshot {
        val now = System.currentTimeMillis()
        val hit = cached
        if (!force && hit != null && now - cachedAtMs < CACHE_TTL_MS) return hit
        val fresh = runCatching { readNow() }.getOrElse { t ->
            Logger.warn("读取 UEPP 云名单配置失败: ${t.javaClass.simpleName}: ${t.message}")
            Snapshot()
        }
        cached = fresh
        cachedAtMs = now
        return fresh
    }

    /**
     * 仅 App 侧在 system_server 未连接时使用：直接读失败或只读到内置文件时，
     * 再通过 Root 读取 `/data/bbkcore` 的云覆盖配置。
     */
    fun readWithRootFallback(force: Boolean = false): Snapshot {
        val direct = read(force)
        if (!RootHelper.isRootGranted || "cloud:" in direct.source) return direct
        val viaRoot = runCatching { readViaRoot() }.getOrNull() ?: return direct
        return if (viaRoot.source.isNotEmpty()) viaRoot else direct
    }

    private fun readNow(): Snapshot {
        val freezeFile = resolvePluginConfig(FREEZE_PLUGIN)
        val dozeFile = resolvePluginConfig(DOZE_PLUGIN)
        val freezeSets = freezeFile?.let { parseFile(it) }.orEmpty()
        val dozeSets = dozeFile?.let { parseFile(it) }.orEmpty()
        val sources = listOfNotNull(freezeFile?.second, dozeFile?.second)
        return Snapshot(
            freezeWhite = freezeSets["white_list"].orEmpty(),
            freezeUnfreeze = freezeSets["unfreeze_list"].orEmpty(),
            freezeForce = freezeSets["force_freeze_list"].orEmpty(),
            dozeWhite = dozeSets["doze_white"].orEmpty(),
            dozeExempt = dozeSets["doze_exempt_list"].orEmpty(),
            source = sources.joinToString(" | "),
        )
    }

    private fun parseFile(file: Pair<File, String>): Map<String, Set<String>> {
        val text = runCatching { file.first.readText() }.getOrNull() ?: return emptyMap()
        return UeppConfigParser.parseSets(text)
    }

    private fun readViaRoot(): Snapshot? {
        val freeze = resolvePluginViaRoot(FREEZE_PLUGIN)
        val doze = resolvePluginViaRoot(DOZE_PLUGIN)
        if (freeze == null && doze == null) return null
        val freezeSets = freeze?.first.orEmpty()
        val dozeSets = doze?.first.orEmpty()
        val sources = listOfNotNull(freeze?.second, doze?.second)
        return Snapshot(
            freezeWhite = freezeSets["white_list"].orEmpty(),
            freezeUnfreeze = freezeSets["unfreeze_list"].orEmpty(),
            freezeForce = freezeSets["force_freeze_list"].orEmpty(),
            dozeWhite = dozeSets["doze_white"].orEmpty(),
            dozeExempt = dozeSets["doze_exempt_list"].orEmpty(),
            source = sources.joinToString(" | "),
        )
    }

    private fun resolvePluginViaRoot(pluginId: String): Pair<Map<String, Set<String>>, String>? {
        val candidates = buildList {
            for (name in preferredFileNames()) {
                add(File(UNIFIED_PLUGIN_ROOT, "$pluginId/$name"))
            }
            add(File(SYSTEM_PLUGIN_ROOT, "$pluginId/default.xml"))
        }
        for (file in candidates) {
            val path = file.absolutePath
            val quoted = "'" + path.replace("'", "'\\''") + "'"
            val lines = runCatching {
                RootHelper.execSu("cat $quoted 2>/dev/null", mountMaster = true)
            }.getOrDefault(emptyList())
            if (lines.isEmpty()) continue
            val sets = UeppConfigParser.parseSets(lines.joinToString("\n"))
            if (sets.isNotEmpty()) {
                val prefix = if (path.startsWith(UNIFIED_PLUGIN_ROOT)) "root-cloud" else "root-builtin"
                return sets to "$prefix:$path"
            }
        }
        return null
    }

    /** 返回 (文件, 显示用来源标签)。 */
    private fun resolvePluginConfig(pluginId: String): Pair<File, String>? {
        val unifiedDir = File(UNIFIED_PLUGIN_ROOT, pluginId)
        if (unifiedDir.isDirectory) {
            for (name in preferredFileNames()) {
                val f = File(unifiedDir, name)
                if (f.isFile && f.length() > 0L) {
                    return f to "cloud:${f.absolutePath}"
                }
            }
            val newest = runCatching {
                unifiedDir.listFiles { f -> f.isFile && f.extension.equals("xml", ignoreCase = true) }
                    ?.maxByOrNull { it.lastModified() }
            }.getOrNull()
            if (newest != null && newest.length() > 0L) {
                return newest to "cloud:${newest.absolutePath}"
            }
        }
        val builtin = File(SYSTEM_PLUGIN_ROOT, "$pluginId/default.xml")
        if (builtin.isFile) {
            return builtin to "builtin:${builtin.absolutePath}"
        }
        return null
    }

    private fun preferredFileNames(): List<String> {
        val props = listOf(
            "ro.vivo.oem.model",
            "ro.vivo.product.model",
            "ro.vivo.product.platform",
            "ro.vivo.product.solution",
        )
        val names = ArrayList<String>(props.size + 1)
        for (prop in props) {
            val value = VersionGate.getSystemProperty(prop).trim()
            if (value.isNotEmpty() && value != "none" && value != "null") {
                names.add("$value.xml")
            }
        }
        names.add("default.xml")
        return names.distinct()
    }
}
