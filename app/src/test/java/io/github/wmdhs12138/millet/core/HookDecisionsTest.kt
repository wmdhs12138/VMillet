package io.github.wmdhs12138.millet.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HookDecisionsTest {

    @Test
    fun `skipIdlePendingTargetState uses LOCATING while forced and MAINTENANCE otherwise`() {
        assertEquals(HookDecisions.STATE_LOCATING, HookDecisions.skipIdlePendingTargetState(true))
        assertEquals(HookDecisions.STATE_IDLE_MAINTENANCE, HookDecisions.skipIdlePendingTargetState(false))
        assertEquals(HookDecisions.STATE_IDLE_MAINTENANCE, HookDecisions.skipIdlePendingTargetState(null))
    }

    @Test
    fun `bypassUpcomingAlarmWhileForced bypasses across all states only when forced`() {
        // 强制推进期间全状态短路，防止 force-idle 循环在中间态被闹钟判定打回并死锁。
        for (state in 0..HookDecisions.STATE_QUICK_DOZE_DELAY) {
            assertTrue(HookDecisions.bypassUpcomingAlarmWhileForced(true, state))
        }
        assertTrue(HookDecisions.bypassUpcomingAlarmWhileForced(true, null))
        // 未强制或读取失败时保持 ROM 原逻辑。
        assertFalse(HookDecisions.bypassUpcomingAlarmWhileForced(false, HookDecisions.STATE_QUICK_DOZE_DELAY))
        assertFalse(HookDecisions.bypassUpcomingAlarmWhileForced(false, HookDecisions.STATE_INACTIVE))
        assertFalse(HookDecisions.bypassUpcomingAlarmWhileForced(null, HookDecisions.STATE_QUICK_DOZE_DELAY))
    }

    @Test
    fun `bypassAlarmIdleUntilFuzz requires forced doze, enabled flag and idle-until alarm bit`() {
        val idleUntilFlag = HookDecisions.ALARM_FLAG_IDLE_UNTIL
        assertTrue(HookDecisions.bypassAlarmIdleUntilFuzz(true, dozeEnabled = true, alarmFlags = idleUntilFlag))
        assertTrue(HookDecisions.bypassAlarmIdleUntilFuzz(true, dozeEnabled = true, alarmFlags = idleUntilFlag or 1))
        // 普通闹钟或系统闹钟（FLAG_STANDALONE=1 | FLAG_WAKE_FROM_IDLE=2）不含 FLAG_IDLE_UNTIL，不干预。
        assertFalse(HookDecisions.bypassAlarmIdleUntilFuzz(true, dozeEnabled = true, alarmFlags = 0x3))
        assertFalse(HookDecisions.bypassAlarmIdleUntilFuzz(true, dozeEnabled = true, alarmFlags = 0x8))
        assertFalse(HookDecisions.bypassAlarmIdleUntilFuzz(true, dozeEnabled = true, alarmFlags = null))
        // 非强制或未启用 Doze 增强时不干预。
        assertFalse(HookDecisions.bypassAlarmIdleUntilFuzz(false, dozeEnabled = true, alarmFlags = idleUntilFlag))
        assertFalse(HookDecisions.bypassAlarmIdleUntilFuzz(null, dozeEnabled = true, alarmFlags = idleUntilFlag))
        assertFalse(HookDecisions.bypassAlarmIdleUntilFuzz(true, dozeEnabled = false, alarmFlags = idleUntilFlag))
    }

    @Test
    fun `clearBlockingConstraintsWhileForced applies only to forced pre-idle states`() {
        for (state in 1..4) {
            assertTrue(HookDecisions.clearBlockingConstraintsWhileForced(true, dozeEnabled = true, state = state))
        }
        // ACTIVE(0)、IDLE(5)、IDLE_MAINTENANCE(6)、QUICK_DOZE_DELAY(7) 与 null 不清零。
        for (state in listOf(0, 5, 6, 7, null)) {
            assertFalse(HookDecisions.clearBlockingConstraintsWhileForced(true, dozeEnabled = true, state = state))
        }
        assertFalse(HookDecisions.clearBlockingConstraintsWhileForced(false, dozeEnabled = true, state = 3))
        assertFalse(HookDecisions.clearBlockingConstraintsWhileForced(null, dozeEnabled = true, state = 3))
        assertFalse(HookDecisions.clearBlockingConstraintsWhileForced(true, dozeEnabled = false, state = 3))
    }

    @Test
    fun `dozeEventToState keeps only deep and normal events`() {
        // ROM 记录的深度事件：4=IDLE(5)、5=IDLE_MAINTENANCE(6)、1=回到活动态(0)。
        assertEquals(5, HookDecisions.dozeEventToState(4))
        assertEquals(6, HookDecisions.dozeEventToState(5))
        assertEquals(0, HookDecisions.dozeEventToState(1))
        // 浅睡事件（2/3）与空事件（0）不参与深度统计。
        assertNull(HookDecisions.dozeEventToState(0))
        assertNull(HookDecisions.dozeEventToState(2))
        assertNull(HookDecisions.dozeEventToState(3))
        assertNull(HookDecisions.dozeEventToState(9))
    }

    @Test
    fun `resolveMessageDozePackages keeps active message apps except muted ones`() {
        val prefs = PrefsSnapshot(
            whiteAppSet = setOf("com.example.white"),
            messageAppSet = setOf(
                "com.tencent.mm",
                "com.tencent.mobileqq#999",
                "com.example.forcedmsg",
                "com.example.blocked",
            ),
            forceFreezeSet = setOf("com.example.forcedmsg"),
            blockThawSet = setOf("com.example.blocked"),
            ignoreNetworkWakeSet = setOf("com.tencent.mobileqq"),
        )
        // 主用户微信、双开 QQ（未被双开压制）、强冻消息与强冻+禁后台解冻消息应用均保留纯内存深睡可达；
        // 仅被「忽略网络唤醒」压制的条目被剔除。
        assertEquals(
            setOf("com.tencent.mm", "com.tencent.mobileqq", "com.example.forcedmsg", "com.example.blocked"),
            HookDecisions.resolveMessageDozePackages(prefs),
        )
    }

    @Test
    fun `isFrozenBroadcastExempt exempts system apps, whiteAppSet, and messageAppSet even with forceFreeze`() {
        val prefs = PrefsSnapshot(
            whiteAppSet = setOf("com.example.white"),
            messageAppSet = setOf("com.tencent.mm", "com.tencent.mm#999", "com.example.blocked", "com.example.muted"),
            forceFreezeSet = setOf("com.tencent.mm"),
            blockThawSet = setOf("com.example.blocked"),
            ignoreNetworkWakeSet = setOf("com.example.muted"),
        )
        assertTrue(HookDecisions.isFrozenBroadcastExempt("com.android.systemui", 1000, isSystemApp = true, prefs = prefs))
        assertTrue(HookDecisions.isFrozenBroadcastExempt("com.example.white", 10200, isSystemApp = false, prefs = prefs))
        assertTrue(HookDecisions.isFrozenBroadcastExempt("com.tencent.mm", 10201, isSystemApp = false, prefs = prefs))
        assertTrue(HookDecisions.isFrozenBroadcastExempt("com.tencent.mm", 99910201, isSystemApp = false, prefs = prefs))
        // 强冻消息唤醒（MESSAGE + BLOCK_THAW，不含 IGNORE_NETWORK_WAKE）仍保留活跃消息广播豁免（交由 blockBgWake 精滤推送）
        assertTrue(HookDecisions.isFrozenBroadcastExempt("com.example.blocked", 10202, isSystemApp = false, prefs = prefs))
        assertFalse(HookDecisions.isFrozenBroadcastExempt("com.example.muted", 10204, isSystemApp = false, prefs = prefs))
        assertFalse(HookDecisions.isFrozenBroadcastExempt("com.example.normal", 10203, isSystemApp = false, prefs = prefs))
    }

    @Test
    fun `shouldSkipFrozenBroadcast allows core network state actions and skips others`() {
        val networkActions = listOf(
            "android.net.conn.CONNECTIVITY_CHANGE",
            "android.net.wifi.STATE_CHANGE",
            "android.net.wifi.WIFI_STATE_CHANGED",
            "android.net.conn.INET_CONDITION_ACTION",
        )
        for (action in networkActions) {
            assertTrue(HookDecisions.isNetworkStateBroadcastAction(action))
            assertFalse(HookDecisions.shouldSkipFrozenBroadcast(action))
        }
        for (action in listOf(
            "android.intent.action.BATTERY_CHANGED",
            "android.intent.action.SCREEN_ON",
            "com.example.CUSTOM_ACTION",
            "",
            null,
        )) {
            assertFalse(HookDecisions.isNetworkStateBroadcastAction(action))
            assertTrue(HookDecisions.shouldSkipFrozenBroadcast(action))
        }
    }
}
