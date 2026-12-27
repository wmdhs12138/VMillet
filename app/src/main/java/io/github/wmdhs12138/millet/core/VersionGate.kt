package io.github.wmdhs12138.millet.core

import android.annotation.SuppressLint
import android.os.Build

/**
 * vivo OriginOS 版本与系统属性门控集中管理。
 */
object VersionGate {

    val sdkInt: Int
        get() = Build.VERSION.SDK_INT

    /**
     * 广播拦截管线二选一门控：
     * Android 14 (API 34, SDK_INT > 33) 走 BroadcastSkipPolicy#shouldSkipMessage；
     * Android 13 及以下 (SDK_INT <= 33) 走 BroadcastQueue#deliverToRegisteredReceiverLocked。
     */
    val isSdkAfter33: Boolean
        get() = Build.VERSION.SDK_INT > 33

    /** Android 发行版字符串（如 "13"、"14"） */
    val androidRelease: String
        get() = Build.VERSION.RELEASE ?: "unknown"

    /** vivo OriginOS 版本号（ro.vivo.os.version） */
    val vivoOsVersionName: String by lazy {
        getSystemProperty("ro.vivo.os.version", "")
    }

    /** vivo OriginOS 显示版本（ro.vivo.os.build.display.id，如 "OriginOS 7"） */
    val vivoDisplayId: String by lazy {
        getSystemProperty("ro.vivo.os.build.display.id", "")
    }

    val isVivo: Boolean by lazy {
        Build.MANUFACTURER.equals("vivo", ignoreCase = true) ||
            vivoDisplayId.contains("OriginOS", ignoreCase = true) ||
            getSystemProperty("ro.vivo.os.name", "").isNotEmpty()
    }

    enum class RomTier(val major: Int) {
        VIVO(0)
    }

    /** 仅识别 vivo OriginOS；其他 ROM 返回 null。 */
    val romTier: RomTier?
        get() = if (isVivo) RomTier.VIVO else null

    /** 形如 `OriginOS 7 (Android 17 · SDK 37)` 的一行环境描述。 */
    fun describeRom(): String {
        val version = vivoDisplayId.removePrefix("OriginOS").trim()
            .ifEmpty { vivoOsVersionName.trim() }
            .ifEmpty { "?" }
        val label = "OriginOS $version"
        return Tx.of("hookcheck_rom_description", label, androidRelease, sdkInt)
    }

    /** 读取系统属性，失败时返回默认值。 */
    @SuppressLint("PrivateApi")
    fun getSystemProperty(key: String, defaultValue: String = ""): String {
        return try {
            val clazz = Class.forName("android.os.SystemProperties")
            val getMethod = clazz.getDeclaredMethod("get", String::class.java, String::class.java)
            (getMethod.invoke(null, key, defaultValue) as? String) ?: defaultValue
        } catch (_: Throwable) {
            defaultValue
        }
    }

    /** 启动期环境摘要（写入日志）。 */
    fun buildDeviceEnvSummary(): String {
        val incremental = Build.VERSION.INCREMENTAL ?: "unknown"
        val kernel = try {
            System.getProperty("os.version") ?: "unknown"
        } catch (_: Throwable) {
            "unknown"
        }
        return "vivo 冻结栈启动,系统版本:$incremental,Android:$androidRelease,SDK:$sdkInt," +
            "内核:$kernel,机型:${Build.MODEL ?: "unknown"},厂商:${Build.MANUFACTURER ?: "unknown"}"
    }
}
