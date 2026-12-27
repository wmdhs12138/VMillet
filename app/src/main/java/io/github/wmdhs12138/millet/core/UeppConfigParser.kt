package io.github.wmdhs12138.millet.core

/**
 * UEPP 插件 XML 配置的最小解析器。
 *
 * 只关心 `<set __name__="...">...</set>`：值用换行或 `;` 分隔，包名按 RT 的写法可能带 `*`
 * 通配符。文件结构很简单（一个根 group 嵌套若干 group/set），不引入 XML 解析器以避免在
 * system_server 热路径上扩大依赖。
 */
object UeppConfigParser {

    private val SET_REGEX = Regex(
        """<set\s+__name__\s*=\s*(?:"([^"]+)"|'([^']+)')\s*>(.*?)</set>""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )

    private val PACKAGE_LIKE = Regex("""^[A-Za-z0-9_.*]+$""")

    /** 解析出 `set 名 -> 包名集合`。同名 set 合并，保持去重。 */
    fun parseSets(xml: String): Map<String, Set<String>> {
        if (xml.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, MutableSet<String>>()
        for (match in SET_REGEX.findAll(xml)) {
            val name = (match.groupValues[1].ifEmpty { match.groupValues[2] }).trim()
            if (name.isEmpty()) continue
            val values = result.getOrPut(name) { LinkedHashSet() }
            val body = match.groupValues[3]
            for (token in body.split(';', '\n', '\r', ' ', '\t')) {
                val pkg = token.trim()
                if (pkg.isNotEmpty() && PACKAGE_LIKE.matches(pkg)) {
                    values.add(pkg)
                }
            }
        }
        return result.mapValues { it.value.toSet() }
    }
}
