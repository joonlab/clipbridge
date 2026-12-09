package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.extras.Battery
import kr.joonlab.clipbridge.extras.BatteryState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryTest {
    private val s57 = BatteryState(57, false, "none", 31.5)

    @Test fun readsBatteryManagerValues() {
        assertEquals(57, Battery.level(57, 100))
        assertEquals(50, Battery.level(128, 256))
        assertNull(Battery.level(-1, 100))
        assertNull(Battery.level(10, 0))
        assertEquals(100, Battery.level(120, 100))
        assertTrue(Battery.charging(2))
        assertTrue("가득 찼어도 꽂혀 있으면 충전 중으로 본다", Battery.charging(5))
        assertFalse(Battery.charging(3))
        assertEquals(listOf("ac", "usb", "wireless", "dock", "none", "none"), listOf(1, 2, 4, 8, 0, 99).map(Battery::plugged))
        assertTrue(listOf(1, 2, 4, 8, 0).map(Battery::plugged).all { it in Battery.PLUGGED_NAMES })
        assertEquals(31.5, Battery.tempC(315)!!, 0.0)
        assertNull(Battery.tempC(null))
        assertNull(Battery.tempC(Int.MIN_VALUE))
        assertNull("말이 안 되는 값은 버린다", Battery.tempC(5000))
    }

    @Test fun sendsOnlyOnMeaningfulChange() {
        assertTrue("처음은 보낸다", Battery.shouldSend(null, 0, s57, 1000))
        assertFalse("온도만 바뀐 것은 보내지 않는다", Battery.shouldSend(s57, 1000, s57.copy(tempC = 33.0), 2000))
        assertTrue(Battery.shouldSend(s57, 1000, s57.copy(level = 56), 2000))
        assertTrue(Battery.shouldSend(s57, 1000, s57.copy(charging = true, plugged = "usb"), 2000))
        assertTrue(Battery.shouldSend(s57, 1000, s57.copy(plugged = "ac"), 2000))
        assertTrue("같은 값이어도 30분마다 한 번", Battery.shouldSend(s57, 0, s57, Battery.HEARTBEAT_MS))
        assertFalse(Battery.shouldSend(s57, 0, s57, Battery.HEARTBEAT_MS - 1))
    }

    @Test fun backsOffAfterFailure() {
        val fail = 10_000L
        assertFalse(Battery.shouldSend(null, 0, s57, fail + 1, lastFailAt = fail))
        assertFalse(Battery.shouldSend(s57, 0, s57.copy(level = 3), fail + Battery.RETRY_AFTER_FAIL_MS - 1, fail))
        assertTrue(Battery.shouldSend(null, 0, s57, fail + Battery.RETRY_AFTER_FAIL_MS, fail))
    }
}
