package io.github.wmdhs12138.millet.system

import io.github.wmdhs12138.millet.core.Logger
import java.io.File

/**
 * forceFreezeSet 的软查杀保护安全阀。
 *
 * 正常内存状态下保护已冻结的强冻应用；出现 PSI 内存压力或同一秒内反复拦截时，
 * 暂时放行系统查杀，避免 system_server 在查杀判定上持续打转。
 */
internal object SoftKillProtectionGuard {

    private const val PSI_SAMPLE_INTERVAL_MS = 1_000L
    private const val PSI_HIGH_FULL_AVG10 = 10f
    private const val PSI_HIGH_SOME_AVG10 = 40f
    private const val PSI_LOW_FULL_AVG10 = 5f
    private const val PSI_LOW_SOME_AVG10 = 20f
    private const val BLOCK_WINDOW_MS = 1_000L
    private const val MAX_BLOCKS_PER_WINDOW = 32
    private const val BYPASS_COOLDOWN_MS = 30_000L

    private var lastPressureSampleMs = 0L
    private var pressureHigh = false
    private var lowPressureStreak = 0
    private var windowStartMs = 0L
    private var blockedInWindow = 0
    private var bypassUntilMs = 0L

    /**
     * 返回 true 表示本次继续拦截软保护目标；false 表示本次放行给系统查杀。
     * 调用方只在 SOFT 等级时调用。
     */
    @Synchronized
    fun shouldBlockSoft(nowMs: Long): Boolean {
        if (samplePressureLocked(nowMs)) return false
        if (nowMs < bypassUntilMs) return false
        if (windowStartMs == 0L || nowMs - windowStartMs >= BLOCK_WINDOW_MS) {
            windowStartMs = nowMs
            blockedInWindow = 0
        }
        if (blockedInWindow >= MAX_BLOCKS_PER_WINDOW) {
            bypassUntilMs = nowMs + BYPASS_COOLDOWN_MS
            blockedInWindow = 0
            Logger.alwaysWarn("查杀保护熔断: ${BYPASS_COOLDOWN_MS / 1000} 秒内放行 forceFreezeSet 查杀")
            return false
        }
        blockedInWindow++
        return true
    }

    @Synchronized
    fun onHotReloading() {
        lastPressureSampleMs = 0L
        pressureHigh = false
        lowPressureStreak = 0
        windowStartMs = 0L
        blockedInWindow = 0
        bypassUntilMs = 0L
    }

    private fun samplePressureLocked(nowMs: Long): Boolean {
        if (lastPressureSampleMs != 0L && nowMs - lastPressureSampleMs < PSI_SAMPLE_INTERVAL_MS) {
            return pressureHigh
        }
        lastPressureSampleMs = nowMs
        val (some, full) = readMemoryPressure()
        if (some == null || full == null) return pressureHigh
        if (!pressureHigh) {
            if (full >= PSI_HIGH_FULL_AVG10 || some >= PSI_HIGH_SOME_AVG10) {
                pressureHigh = true
                lowPressureStreak = 0
                Logger.alwaysWarn("内存压力升高: 暂停 forceFreezeSet 的软查杀保护")
            }
        } else if (full < PSI_LOW_FULL_AVG10 && some < PSI_LOW_SOME_AVG10) {
            lowPressureStreak++
            if (lowPressureStreak >= 2) {
                pressureHigh = false
                lowPressureStreak = 0
                Logger.alwaysWarn("内存压力回落: 恢复 forceFreezeSet 的软查杀保护")
            }
        } else {
            lowPressureStreak = 0
        }
        return pressureHigh
    }

    /** 读取 /proc/pressure/memory；老内核或不支持 PSI 时返回 (null, null)。 */
    private fun readMemoryPressure(): Pair<Float?, Float?> {
        return runCatching {
            var some: Float? = null
            var full: Float? = null
            for (line in File("/proc/pressure/memory").readLines()) {
                val value = line.substringAfter("avg10=", "")
                    .substringBefore(' ')
                    .toFloatOrNull()
                when {
                    line.startsWith("some ") -> some = value
                    line.startsWith("full ") -> full = value
                }
            }
            some to full
        }.getOrDefault(null to null)
    }
}
