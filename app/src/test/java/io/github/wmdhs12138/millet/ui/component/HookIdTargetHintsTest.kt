package io.github.wmdhs12138.millet.ui.component

import io.github.wmdhs12138.millet.core.RomCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 校验 vivo 点位对照表覆盖完整、条目均为「类#方法」格式。 */
class HookIdTargetHintsTest {

    @Test
    fun everyHintNamesAHostClassAndMethod() {
        assertTrue("点位对照表过小，可能没跟着新增点位更新", HOOK_ID_TARGET_HINTS.size >= 45)
        HOOK_ID_TARGET_HINTS.forEach { (id, target) ->
            assertTrue("$id 的对照值不应为空", target.isNotBlank())
            assertTrue("$id 的对照值应形如 类#方法，实际为 $target", target.contains('#'))
            assertTrue("$id 的对照值不应重复编号", target != id)
        }
    }

    @Test
    fun deepDozeObservationHooksAllHaveHints() {
        RomCapabilities.DOZE_OBSERVATION_HOOKS.forEach { id ->
            assertTrue("深睡观测点 $id 缺少对照", HOOK_ID_TARGET_HINTS.containsKey(id))
        }
    }

    @Test
    fun vivoFreezerAndFrequentlyCheckedHooksAreDescribed() {
        val expected = mapOf(
            "V2" to "FreezerManager#freeze",
            "V3" to "FreezerManager#forceFreeze",
            "V4" to "FreezerManager#freezeProcess",
            "V6" to "FreezerManager#thaw",
            "V7" to "FreezerManager#forceThaw",
            "V8" to "FreezerManager#thawProcess",
            "V9" to "Process#setProcessFrozen",
            "V10" to "FreezeRecord#doFreeze",
            "V11" to "FreezeRecord#doThaw",
            "V12" to "RmsKillingSkipServer#isPkgCanBeKilledForRms",
            "S41_ALARM_ADJUST_IDLE_UNTIL" to "AlarmManagerService#adjustIdleUntilTime",
            "S42_DOZE_CONSTRAINTS" to "DeviceIdleController#updateActiveConstraintsLocked",
            "S46_DOZE_WHITELIST_APPIDS" to "DeviceIdleController#updateWhitelistAppIdsLocked",
            "S64" to "BatteryStatsService#noteStartSensor",
            "S65" to "BatteryStatsService#noteStopSensor",
            "S71_BOOT_PHASE" to "SystemServiceManager#startBootPhase",
            "S72_FINISH_BOOTING" to "ActivityManagerService#finishBooting",
        )
        expected.forEach { (id, target) ->
            assertEquals(target, HOOK_ID_TARGET_HINTS[id])
        }
    }
}
