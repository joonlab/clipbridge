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

/**
 * 벨을 울리기 전 알람 볼륨을 디스크(SharedPreferences)에 남겨 두는 규칙. 앱이 울리는 도중 죽어도
 * 다음에 앱·서비스가 뜰 때 원래 볼륨으로 되돌린다. 저장소를 Store 로 받아 JVM 테스트(RingTest)로 검사한다.
 * 실제 볼륨을 바꾸는 곳은 Ringer 다(restore 콜백, 성공하면 true).
 */
object RingVolume {
    const val PREFS = "ring"
    const val KEY = "saved_alarm_volume"

    /** 저장된 원래 볼륨 하나. 앱에서는 SharedPreferences(commit), 테스트에서는 메모리 */
    interface Store {
        fun read(): Int?
        fun write(volume: Int)
        fun clear()
    }

    /**
     * 울리기 직전. 끝나고 되돌릴 볼륨을 돌려준다.
     * 앞서 울리다 죽어 남은 값이 있으면 그것을 쓴다(지금 볼륨은 벨이 올려 둔 최대 볼륨일 수 있다). 없으면 지금 값을 남긴다.
     */
    fun beforeRing(store: Store, current: Int): Int {
        store.read()?.let { if (it >= 0) return it }
        store.write(current)
        return current
    }

    /** 볼륨을 올리지 못했다(방해 금지 등). 이번에 새로 남긴 값이면 지운다. 앞서 남은 값은 그대로 둔다 */
    fun ringFailed(store: Store, hadLeftover: Boolean) {
        if (!hadLeftover) store.clear()
    }

    /** 정상 종료. 남긴 값으로 되돌리고, 되돌리기에 성공하면 지운다. 되돌린 값(없으면 null) */
    fun afterRing(store: Store, restore: (Int) -> Boolean): Int? {
        val v = store.read() ?: return null
        if (v < 0) { store.clear(); return null }
        if (restore(v)) store.clear()
        return v
    }

    /**
     * 앱·서비스가 다시 뜰 때. 지금 울리는 중이 아닌데 남은 값이 있으면 앞서 울리다 죽은 것이므로 되돌리고 지운다.
     * 되돌린 값(없으면 null)
     */
    fun recover(store: Store, ringing: Boolean, restore: (Int) -> Boolean): Int? =
        if (ringing) null else afterRing(store, restore)
}
