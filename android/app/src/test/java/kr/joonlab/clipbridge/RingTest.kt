package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.extras.Ring
import kr.joonlab.clipbridge.extras.RingSession
import kr.joonlab.clipbridge.extras.RingVolume
import kr.joonlab.clipbridge.wire.PhoneApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RingTest {
    @Test fun secondsAreClamped() {
        assertEquals(30, Ring.seconds(null))
        assertEquals(5, Ring.seconds(0))
        assertEquals(5, Ring.seconds(-10))
        assertEquals(45, Ring.seconds(45))
        assertEquals(120, Ring.seconds(Int.MAX_VALUE))
    }

    @Test fun sessionStartsOnceAndExtends() {
        val s = RingSession()
        assertEquals(0, s.remaining(0))
        assertTrue(s.start(0, 30))
        assertEquals(30, s.remaining(0))
        assertEquals("올림", 21, s.remaining(9_500))
        assertFalse("울리는 중에 다시 시작하면 소리를 새로 켜지 않는다", s.start(10_000, 30))
        assertEquals("끝날 시각은 늦춘다", 30, s.remaining(10_000))
        assertFalse("더 짧은 요청은 끝날 시각을 당기지 않는다", s.start(11_000, 5))
        assertEquals(29, s.remaining(11_000))
        assertEquals(0, s.remaining(100_000))
        assertTrue(s.stop())
        assertFalse("두 번 끄면 볼륨을 두 번 되돌리지 않는다", s.stop())
        assertEquals(0L, s.untilEndMs(0))
        assertTrue(s.start(200_000, 5))
    }

    @Test fun parseRing() {
        assertEquals(PhoneApi.RingCommand(true, 10), PhoneApi.parseRing("""{"action":"start","seconds":10}"""))
        assertEquals(PhoneApi.RingCommand(true, null), PhoneApi.parseRing("""{"action":"start"}"""))
        assertEquals(PhoneApi.RingCommand(false, null), PhoneApi.parseRing("""{"action":"stop"}"""))
        for (bad in listOf("", "x", "{}", """{"action":"loud"}""", """{"action":"start","seconds":1.5}""",
                """{"action":"start","seconds":"9"}""", """{"action":"stop","seconds":3}"""))
            assertNull(bad, PhoneApi.parseRing(bad))
    }

    /** 끝날 때 볼륨·손전등을 되돌리고, 최대 시간 타이머와 서비스 종료 때 끄는 코드가 남아 있는지 */
    @Test fun ringerRestoresAndHasTimeout() {
        val src = File("src/main/java/kr/joonlab/clipbridge/Ringer.kt").readText()
        val stop = src.substringAfter("private fun stopOnMain(").substringBefore("private fun backTorch(")
        assertTrue("볼륨 복원(저장값으로)", "RingVolume.afterRing(volumeStore(ctx))" in stop)
        val begin = src.substringAfter("private fun begin(").substringBefore("private fun stopOnMain(")
        assertTrue("올리기 전에 원래 볼륨을 남긴다",
            begin.indexOf("RingVolume.beforeRing(") in 0 until begin.indexOf("getStreamMaxVolume"))
        assertTrue("울리다 죽어도 남도록 동기 쓰기", ".commit()" in src && ".apply()" !in src.substringAfter("fun volumeStore("))
        assertTrue("앱이 뜰 때 되돌린다", "Ringer.recover(this)" in File("src/main/java/kr/joonlab/clipbridge/ClipBridgeApp.kt").readText())
        assertTrue("손전등 끄기", "setTorchMode(id, false)" in stop)
        assertTrue("타이머 취소", "removeCallbacks(timeout)" in stop)
        assertTrue("최대 시간 타이머", "postDelayed(timeout" in src)
        val svc = File("src/main/java/kr/joonlab/clipbridge/ClipServerService.kt").readText()
        assertTrue("서비스가 뜰 때 되돌린다",
            "Ringer.recover(this)" in svc.substringAfter("override fun onCreate()").substringBefore("override fun "))
        val destroy = svc.substringAfter("override fun onDestroy()").substringBefore("super.onDestroy()")
        assertTrue("수신 서버가 내려가면 벨도 끈다", "Ringer.stop(" in destroy)
        val core = File("src/main/java/kr/joonlab/clipbridge/core/PhoneHttpCore.kt").readText()
        assertTrue("요청한 초는 Ring.seconds 로 맞춘다", "backend.ringStart(Ring.seconds(" in core)
        assertTrue("서비스가 벨 시작을 Ringer 로 넘기지 않는다", "Ringer.start(ctx, seconds)" in svc)
    }

    /** 메모리 저장소. commit 이 디스크에 남기는 것처럼, 프로세스가 죽은 뒤에도 같은 객체를 다시 쓴다 */
    private class MemStore(var value: Int? = null) : RingVolume.Store {
        var writes = 0
        override fun read() = value
        override fun write(volume: Int) { value = volume; writes++ }
        override fun clear() { value = null }
    }

    @Test fun volumeSavedBeforeAndRestoredAfterRing() {
        val store = MemStore()
        assertEquals(4, RingVolume.beforeRing(store, current = 4))
        assertEquals("울리기 전에 디스크에 남긴다", 4, store.value)
        val restored = mutableListOf<Int>()
        assertEquals(4, RingVolume.afterRing(store) { restored += it; true })
        assertEquals(listOf(4), restored)
        assertNull("정상 종료면 지운다", store.value)
        assertNull("두 번째 종료는 아무것도 하지 않는다", RingVolume.afterRing(store) { restored += it; true })
        assertEquals(1, restored.size)
    }

    @Test fun crashDuringRingIsRecoveredOnRestart() {
        val store = MemStore()
        RingVolume.beforeRing(store, current = 3)
        // 여기서 앱이 죽었다(볼륨은 최대 7). 앱이 다시 뜬다
        val restored = mutableListOf<Int>()
        assertNull("울리는 중이면 되돌리지 않는다", RingVolume.recover(store, ringing = true) { restored += it; true })
        assertEquals(3, store.value)
        assertEquals(3, RingVolume.recover(store, ringing = false) { restored += it; true })
        assertEquals(listOf(3), restored)
        assertNull(store.value)
        assertNull("남은 값이 없으면 아무것도 하지 않는다", RingVolume.recover(store, ringing = false) { restored += it; true })
    }

    @Test fun leftoverWinsOverCurrentMaxVolume() {
        // 앞서 울리다 죽어 3 이 남았고, 지금 볼륨은 벨이 올려 둔 7 이다. 다시 울려도 끝나면 3 으로 돌아가야 한다
        val store = MemStore(3)
        assertEquals(3, RingVolume.beforeRing(store, current = 7))
        assertEquals(0, store.writes)
        val restored = mutableListOf<Int>()
        RingVolume.afterRing(store) { restored += it; true }
        assertEquals(listOf(3), restored)
    }

    @Test fun failedRestoreKeepsValueForNextStart() {
        val store = MemStore()
        RingVolume.beforeRing(store, current = 5)
        assertEquals(5, RingVolume.afterRing(store) { false })
        assertEquals("되돌리지 못하면 남겨 두었다가 다음 시작 때 다시", 5, store.value)
        assertEquals(5, RingVolume.recover(store, ringing = false) { true })
        assertNull(store.value)
    }

    @Test fun ringFailedClearsOnlyNewValue() {
        val fresh = MemStore()
        RingVolume.beforeRing(fresh, current = 2)
        RingVolume.ringFailed(fresh, hadLeftover = false)
        assertNull("볼륨을 못 올렸으면 이번에 남긴 값은 지운다", fresh.value)
        val left = MemStore(6)
        RingVolume.beforeRing(left, current = 9)
        RingVolume.ringFailed(left, hadLeftover = true)
        assertEquals("앞서 남은 값은 지우지 않는다", 6, left.value)
        val bad = MemStore(-1)
        assertNull("이상한 값은 버린다", RingVolume.afterRing(bad) { true })
        assertNull(bad.value)
    }
}
