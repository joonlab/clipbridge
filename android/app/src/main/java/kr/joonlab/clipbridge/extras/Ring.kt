package kr.joonlab.clipbridge.extras

/**
 * 폰 찾기(벨) 규칙. Android 의존성이 없어서 JVM 테스트(RingTest)로 검사한다.
 * 소리·손전등·볼륨을 실제로 다루는 곳은 Ringer 다.
 *
 * 구조는 Unison(MIT) Ringer 를 참고했다(NOTICE).
 */
object Ring {
    const val DEFAULT_SECONDS = 30
    const val MIN_SECONDS = 5
    /** 최대 시간. 맥에서 끄는 것을 잊어도 이보다 오래 울리지 않는다 */
    const val MAX_SECONDS = 120
    /** 손전등을 켜고 끄는 간격 */
    const val FLASH_MS = 250L

    /** 요청한 초를 허용 범위로. 없으면 기본 30초 */
    fun seconds(requested: Int?): Int = (requested ?: DEFAULT_SECONDS).coerceIn(MIN_SECONDS, MAX_SECONDS)

    /** 끝난 이유. 로그와 알림에만 쓴다 */
    enum class StopReason { MAC, USER, VOLUME_KEY, TIMEOUT }
}

/**
 * 울리는 중인지와 끝날 시각. 메인 스레드에서만 부른다(Ringer).
 * start 가 true 면 새로 울리기 시작한 것이고, 이미 울리는 중이면 끝날 시각만 늦추고 false 다.
 */
class RingSession {
    var ringing = false
        private set
    private var endsAt = 0L

    fun start(nowMs: Long, seconds: Int): Boolean {
        val until = nowMs + seconds * 1000L
        if (ringing) {
            if (until > endsAt) endsAt = until
            return false
        }
        ringing = true
        endsAt = until
        return true
    }

    /** 울리고 있었으면 true(그때만 볼륨을 되돌린다) */
    fun stop(): Boolean {
        if (!ringing) return false
        ringing = false
        endsAt = 0L
        return true
    }

    /** 남은 초(올림). 울리지 않으면 0 */
    fun remaining(nowMs: Long): Int =
        if (!ringing) 0 else ((endsAt - nowMs).coerceAtLeast(0L) + 999L).div(1000L).toInt()

    /** 끝날 시각까지 남은 ms. 울리지 않으면 0 */
    fun untilEndMs(nowMs: Long): Long = if (!ringing) 0L else (endsAt - nowMs).coerceAtLeast(0L)
}
