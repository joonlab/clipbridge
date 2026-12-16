package kr.joonlab.clipbridge.extras

/**
 * 통화 한 건. key 는 통화 알림의 StatusBarNotification.key, pkg 는 다이얼러 앱 패키지.
 * actions 는 그 알림에서 실제로 누를 수 있는 동작만 담는다.
 */
data class CallInfo(
    val key: String,
    val pkg: String,
    val state: Calls.State,
    val name: String?,
    val number: String?,
    val actions: Set<Calls.Action>,
)

/**
 * 통화 알림을 읽고 맥에 보낼 상태를 정하는 규칙. Android 의존성이 없어서 JVM 테스트(CallsTest)로 검사한다.
 *
 * CallWatch 가 통화 알림(Notification.CallStyle, 또는 CATEGORY_CALL)을 읽어 여기 규칙대로 상태를 정한다.
 * 받기·거절·끊기는 알림 안의 PendingIntent 를 그대로 보낸다. 그래서 이 세 동작에는 전화 관련 권한이 필요 없다.
 * 맥에서 걸기는 CALL_PHONE(«전화 걸기» 권한)이 있으면 바로 걸고(ACTION_CALL), 없으면 다이얼러에 번호만 채운다(ACTION_DIAL).
 *
 * 다이얼러마다 버튼 이름이 다르다(삼성 «응답»·«거절»·«종료», 구글 «받기»·«거부»·«끊기», 영어 Answer 등).
 * CallStyle 알림은 이름을 볼 필요가 없지만, 예전 방식 알림은 버튼 이름으로 동작을 고른다.
 * 그 규칙이 labelKind 이고, 실기에서 본 적 없는 이름이 있을 수 있어 테스트로 범위를 고정해 둔다.
 *
 * 구조는 Unison(MIT)의 CallReader·CallBridge 를 참고했다(NOTICE).
 */
object Calls {
    enum class Action(val wire: String) {
        ANSWER("answer"), DECLINE("decline"), HANG_UP("hang_up");

        companion object {
            fun of(s: String?): Action? = values().firstOrNull { it.wire == s }
        }
    }

    /** 맥에서 건 전화를 폰이 어떻게 처리했는지. call: 바로 걸었다(ACTION_CALL), dial: 다이얼러에 번호만 채웠다 */
    enum class DialMode(val wire: String) {
        CALL("call"), DIAL("dial");

        companion object {
            fun of(s: String?): DialMode? = values().firstOrNull { it.wire == s }
        }
    }

    /** POST /call/dial 처리 결과. opened: 화면을 바로 띄웠는지(false 면 탭하면 열리는 알림), note: 사람이 읽을 한 줄 */
    data class DialResult(val opened: Boolean, val mode: DialMode, val note: String)

    /** 걸기 방식. «전화 걸기» 권한이 있으면 바로 걸고, 없으면 다이얼러로 폴백한다 */
    fun dialMode(canCall: Boolean): DialMode = if (canCall) DialMode.CALL else DialMode.DIAL

    /** ringing: 수신 중(받기 전), active: 통화 중(거는 중 포함), ended: 알림이 사라짐 */
    enum class State(val wire: String) {
        RINGING("ringing"), ACTIVE("active"), ENDED("ended");

        companion object {
            fun of(s: String?): State? = values().firstOrNull { it.wire == s }
        }
    }

    // Notification.CallStyle.CALL_TYPE_* 값(API 31)
    const val CALL_TYPE_INCOMING = 1
    const val CALL_TYPE_ONGOING = 2
    const val CALL_TYPE_SCREENING = 3

    /** EXTRA_CALL_TYPE → 상태. 0(없음)이나 모르는 값이면 null(예전 방식으로 다시 본다) */
    fun stateOfCallType(type: Int): State? = when (type) {
        CALL_TYPE_INCOMING, CALL_TYPE_SCREENING -> State.RINGING
        CALL_TYPE_ONGOING -> State.ACTIVE
        else -> null
    }

    // 공백·문장부호를 지우고 소문자로 맞춘 뒤 «통째로» 같은지 본다.
    // «메시지로 거절»처럼 다른 동작이 붙은 이름은 거절 버튼이 아니라서 부분 일치는 쓰지 않는다.
    private val ANSWER = setOf("받기", "전화받기", "응답", "수락", "answer", "accept", "pickup")
    private val DECLINE = setOf("거절", "거부", "전화거절", "decline", "reject")
    private val HANG_UP = setOf("종료", "통화종료", "끊기", "전화끊기", "hangup", "endcall", "end")

    /** 비교용으로 이름을 다듬는다: 소문자, 글자·숫자만 남김 */
    fun normalizeLabel(label: String?): String =
        label.orEmpty().lowercase().filter { it.isLetterOrDigit() }

    /** 버튼 이름 → 동작. 모르는 이름이면 null */
    fun labelKind(label: String?): Action? {
        val n = normalizeLabel(label)
        if (n.isEmpty()) return null
        return when (n) {
            in ANSWER -> Action.ANSWER
            in DECLINE -> Action.DECLINE
            in HANG_UP -> Action.HANG_UP
            else -> null
        }
    }

    /**
     * CallStyle 이 아닌(EXTRA_CALL_TYPE 이 없는) CATEGORY_CALL 알림의 상태.
     * 받기 버튼이 있으면 수신 중, 상주 알림이고 끊기 버튼이 있으면 통화 중. 둘 다 아니면 통화 알림으로 보지 않는다.
     */
    fun legacyState(ongoing: Boolean, labels: List<String?>): State? {
        val kinds = labels.mapNotNull { labelKind(it) }.toSet()
        return when {
            Action.ANSWER in kinds -> State.RINGING
            ongoing && Action.HANG_UP in kinds -> State.ACTIVE
            else -> null
        }
    }

    /** 상태별로 맥에 보여 줄 동작(있는 것 중에서). 수신 중은 받기·거절, 통화 중은 끊기 */
    fun offered(state: State, available: Set<Action>): List<Action> = when (state) {
        State.RINGING -> listOf(Action.ANSWER, Action.DECLINE)
        State.ACTIVE -> listOf(Action.HANG_UP)
        State.ENDED -> emptyList()
    }.filter { it in available }

    /** Person.uri "tel:..." 에서 번호. tel: 이 아니면 null */
    fun numberFromUri(uri: String?): String? {
        val u = uri?.trim() ?: return null
        if (!u.startsWith("tel:", ignoreCase = true)) return null
        val raw = try { java.net.URLDecoder.decode(u.substring(4), "UTF-8") } catch (_: Exception) { u.substring(4) }
        return raw.trim().takeIf { it.isNotEmpty() && it.length <= 40 }
    }

    /**
     * 맥에서 건 번호를 다이얼러에 넘길 꼴로 다듬는다. 공백·하이픈·괄호·점은 지운다.
     * 남는 글자는 숫자와 * # , ; 와 맨 앞 + 만 허용, 숫자는 2~20개. 아니면 null(400 bad number).
     */
    fun dialNumber(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s.length > 40) return null
        val cleaned = s.filterNot { it == ' ' || it == '-' || it == '(' || it == ')' || it == '.' }
        if (cleaned.isEmpty()) return null
        for ((i, ch) in cleaned.withIndex()) {
            val ok = ch in '0'..'9' || ch == '*' || ch == '#' || ch == ',' || ch == ';' || (ch == '+' && i == 0)
            if (!ok) return null
        }
        val digits = cleaned.count { it in '0'..'9' }
        if (digits !in 2..20) return null
        return cleaned
    }

    /**
     * 맥에 보낼 통화 변화를 고른다. 같은 상태로 다시 게시된 알림(시간 표시 갱신 등)은 다시 보내지 않고,
     * 알고 있던 통화 알림이 사라지면 ended 를 한 번 보낸다. 스레드 하나에서만 부른다.
     */
    class Tracker {
        private val live = LinkedHashMap<String, CallInfo>()

        /** 알림이 게시됐다. 맥에 보낼 것이 있으면 그 값 */
        fun posted(c: CallInfo): CallInfo? {
            val old = live[c.key]
            live[c.key] = c
            return if (old == c) null else c
        }

        /** 알림이 사라졌다. 알고 있던 통화면 ended 상태로 돌려준다 */
        fun removed(key: String): CallInfo? {
            val old = live.remove(key) ?: return null
            return old.copy(state = State.ENDED, actions = emptySet())
        }

        /** 리스너가 다시 붙었을 때: 지금 떠 있는 key 가 아닌 것은 끝난 것으로 본다 */
        fun sync(activeKeys: Set<String>): List<CallInfo> =
            live.keys.filter { it !in activeKeys }.mapNotNull { removed(it) }

        fun current(): List<CallInfo> = live.values.toList()
    }
}
