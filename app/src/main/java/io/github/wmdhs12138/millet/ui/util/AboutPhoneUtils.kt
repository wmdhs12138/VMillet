package io.github.wmdhs12138.millet.ui.util

import android.os.Build

/**
 * vivo 设备与系统环境参数工具类。
 */
object AboutPhoneUtils {

    fun getProp(name: String, def: String = ""): String {
        return runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java, String::class.java)
            method.invoke(null, name, def) as? String ?: def
        }.getOrDefault(def)
    }

    private val cachedDeviceModel: String by lazy {
        val marketName = getProp("ro.vivo.product.model").ifEmpty {
            getProp("ro.product.marketname")
        }
        marketName.ifEmpty { Build.MODEL.ifEmpty { "unknown" } }
    }

    private val cachedAndroidVersion: String by lazy {
        val release = Build.VERSION.RELEASE ?: getProp("ro.build.version.release")
        "$release (API ${Build.VERSION.SDK_INT})"
    }

    private val cachedOsVersion: String by lazy {
        val display = getProp("ro.vivo.os.build.display.id").ifEmpty {
            getProp("ro.vivo.os.name")
        }
        val version = getProp("ro.vivo.os.version")
        val incremental = getProp("ro.build.version.incremental", Build.VERSION.INCREMENTAL)
        when {
            display.isNotEmpty() -> "$display $incremental".trim()
            version.isNotEmpty() -> "OriginOS $version"
            else -> incremental.ifEmpty { "unknown" }
        }
    }

    fun getDeviceModel(): String = cachedDeviceModel

    fun getAndroidVersion(): String = cachedAndroidVersion

    fun getOsVersion(): String = cachedOsVersion
}
