package kr.joonlab.clipbridge.extras

/**
 * 폰 배터리 상태와 «맥에 보낼지» 규칙. Android 의존성이 없어서 JVM 테스트(BatteryTest)로 검사한다.
 *
 * BatteryWatch 가 ACTION_BATTERY_CHANGED 의 값을 여기 함수로 옮겨 담고, shouldSend 가 참일 때만 맥에 보낸다.
 * 이 방송은 온도·전압이 조금만 바뀌어도 자주 오기 때문에, 퍼센트·충전 상태가 바뀔 때만 보낸다.
 *
 * plugged 값: "ac" "usb" "wireless" "dock" "none". tempC 는 모르면 null.
 */
data class BatteryState(val level: Int, val charging: Boolean, val plugged: String, val tempC: Double?)

object Battery {
    /** 같은 상태여도 이 간격마다 한 번은 보낸다(맥이 «마지막 보고가 오래됐다»를 알 수 있게) */
    const val HEARTBEAT_MS = 30 * 60_000L
    /** 맥에 닿지 않았을 때 다시 보내기까지 기다리는 시간 */
    const val RETRY_AFTER_FAIL_MS = 60_000L

    val PLUGGED_NAMES = setOf("ac", "usb", "wireless", "dock", "none")

    /** BatteryManager.EXTRA_PLUGGED(AC=1, USB=2, WIRELESS=4, DOCK=8) → 이름 */
    fun plugged(code: Int): String = when (code) {
        1 -> "ac"
        2 -> "usb"
        4 -> "wireless"
        8 -> "dock"
        else -> "none"
    }

    /** EXTRA_LEVEL / EXTRA_SCALE → 0~100. 값이 없으면(-1) null */
    fun level(raw: Int, scale: Int): Int? =
        if (raw < 0 || scale <= 0) null else (raw * 100 / scale).coerceIn(0, 100)

    /** BatteryManager.EXTRA_STATUS: CHARGING=2, FULL=5 이면 충전 중으로 본다 */
    fun charging(status: Int): Boolean = status == 2 || status == 5

    /** EXTRA_TEMPERATURE(0.1℃ 단위). 값이 없으면 null */
    fun tempC(tenths: Int?): Double? =
        if (tenths == null || tenths == Int.MIN_VALUE || tenths < -400 || tenths > 1000) null else tenths / 10.0

    /**
     * 맥에 보낼지. last 는 마지막으로 맥에 닿은 상태(lastAt 은 그 시각), lastFailAt 은 마지막으로 못 닿은 시각.
     * - 처음이거나 퍼센트·충전·연결 방식이 바뀌면 보낸다. 온도만 바뀐 것은 보내지 않는다.
     * - 같은 상태라도 HEARTBEAT_MS 가 지나면 한 번 보낸다.
     * - 직전 시도가 실패했으면 RETRY_AFTER_FAIL_MS 동안 다시 보내지 않는다(맥이 꺼져 있을 때 방송마다 시도하지 않게).
     */
    fun shouldSend(last: BatteryState?, lastAt: Long, now: BatteryState, nowMs: Long, lastFailAt: Long = 0L): Boolean {
        if (lastFailAt > 0 && nowMs - lastFailAt < RETRY_AFTER_FAIL_MS) return false
        if (last == null) return true
        if (last.level != now.level || last.charging != now.charging || last.plugged != now.plugged) return true
        return nowMs - lastAt >= HEARTBEAT_MS
    }
}
