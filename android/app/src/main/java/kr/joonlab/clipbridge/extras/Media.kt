package kr.joonlab.clipbridge.extras

/**
 * 폰에서 재생 중인 미디어를 맥에서 보고 다루는 규칙. Android 의존성이 없어서 JVM 테스트(MediaTest)로 검사한다.
 *
 * MediaRemote 가 MediaSessionManager.getActiveSessions 의 MediaController 를 MediaInfo 로 옮겨 담고,
 * 여기서 고른 대상·동작대로 transportControls 를 부른다.
 * 활성 세션을 읽으려면 앱의 알림 접근(NotifyMirror)이 켜져 있어야 한다.
 *
 * 구조는 Unison(MIT)의 MediaWatcher 를 참고했다(NOTICE). 이 앱은 변화를 맥에 밀어 보내지 않고
 * 맥이 물을 때(GET /media) 읽는다.
 */
data class MediaInfo(
    val pkg: String,
    val app: String,
    val title: String,
    val artist: String,
    /** "playing" "paused" "stopped" "other" */
    val state: String,
    val canNext: Boolean,
    val canPrevious: Boolean,
    val positionMs: Long = 0L,
    val canSeek: Boolean = false,
)

object Media {
    enum class Action(val wire: String) {
        PLAY("play"), PAUSE("pause"), TOGGLE("toggle"), NEXT("next"), PREVIOUS("previous");

        companion object {
            fun of(s: String?): Action? = values().firstOrNull { it.wire == s }
        }
    }

    /** 실패 이유. code 는 응답의 error 값이다. 상태 코드는 PhoneApi.mediaStatus */
    enum class Failure(val code: String) {
        NO_ACCESS("no_access"), NO_SESSION("no_session"), UNSUPPORTED("unsupported")
    }

    /** «이전 곡»을 누를 때 이 위치보다 뒤면 처음으로 먼저 돌린다(많은 앱이 «이전»을 «처음부터»로 받는다) */
    const val REWIND_FIRST_AFTER_MS = 3_000L

    /** PlaybackState.state → 이름. PLAYING=3, BUFFERING=6 은 재생 중, PAUSED=2, STOPPED=1·NONE=0 */
    fun stateName(code: Int): String = when (code) {
        3, 6 -> "playing"
        2 -> "paused"
        0, 1 -> "stopped"
        else -> "other"
    }

    /**
     * 명령을 받을 세션. pkg 를 주면 그 앱, 없으면 재생 중인 첫 세션, 그것도 없으면 첫 세션
     * (getActiveSessions 는 최근에 쓴 앱이 앞에 온다).
     */
    fun pick(sessions: List<MediaInfo>, pkg: String?): MediaInfo? =
        if (!pkg.isNullOrEmpty()) sessions.firstOrNull { it.pkg == pkg }
        else sessions.firstOrNull { it.state == "playing" } ?: sessions.firstOrNull()

    /** toggle 은 지금 상태에 따라 play·pause 로 바꾼다. 나머지는 그대로 */
    fun resolve(action: Action, s: MediaInfo): Action = when (action) {
        Action.TOGGLE -> if (s.state == "playing") Action.PAUSE else Action.PLAY
        else -> action
    }

    sealed class Plan {
        /** 보낼 동작. rewindFirst 면 skipToPrevious 앞에 seekTo(0) 을 부른다 */
        data class Run(val pkg: String, val action: Action, val rewindFirst: Boolean = false) : Plan()
        data class Fail(val why: Failure) : Plan()
    }

    /** 세션 목록(null 이면 알림 접근이 꺼져 있음)과 요청으로 할 일을 정한다 */
    fun plan(sessions: List<MediaInfo>?, action: Action, pkg: String?): Plan {
        if (sessions == null) return Plan.Fail(Failure.NO_ACCESS)
        val s = pick(sessions, pkg) ?: return Plan.Fail(Failure.NO_SESSION)
        val a = resolve(action, s)
        if (a == Action.NEXT && !s.canNext) return Plan.Fail(Failure.UNSUPPORTED)
        if (a == Action.PREVIOUS && !s.canPrevious) return Plan.Fail(Failure.UNSUPPORTED)
        val rewind = a == Action.PREVIOUS && s.canSeek && s.positionMs > REWIND_FIRST_AFTER_MS
        return Plan.Run(s.pkg, a, rewind)
    }
}
