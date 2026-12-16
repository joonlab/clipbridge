package kr.joonlab.clipbridge

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kr.joonlab.clipbridge.extras.CallInfo
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient
import java.util.concurrent.Executors

/**
 * 폰 통화를 맥에서 보고 받기·거절·끊기를 누른다. 맥에서 건 전화는 «전화 걸기» 권한이 있으면 바로 걸고,
 * 없으면 다이얼러에 번호를 채워 연다.
 *
 * - 통화 알림은 NotifyMirror(알림 접근)가 받아 여기로 넘긴다. 일반 알림 미러링으로는 보내지 않는다.
 * - 상태(수신 중·통화 중·끝남)가 바뀔 때만 맥 POST /call 로 보낸다(Calls.Tracker).
 * - 맥이 누른 동작은 통화 알림 자신의 PendingIntent 를 보낸다. 그래서 ANSWER_PHONE_CALLS 같은 권한이 없어도 된다.
 *   CallStyle(API 31+) 알림은 EXTRA_ANSWER_INTENT 등을, 예전 방식은 버튼 이름(Calls.labelKind)을 쓴다.
 * - 걸기는 CALL_PHONE 이 허용돼 있으면 ACTION_CALL(바로 걸기), 아니면 ACTION_DIAL(번호만 채움, 통화 버튼은 폰에서).
 *   응답의 mode 가 call·dial 로 어느 쪽이었는지 알려 준다.
 *
 * 삼성 다이얼러 알림에서 실제로 받기·거절이 되는지는 아직 실기에서 확인하지 않았다(README 알려진 한계).
 * 구조는 Unison(MIT)의 CallReader·CallBridge 를 참고했다(NOTICE).
 */
object CallWatch {
    private const val TAG = "ClipBridge"
    private val tracker = Calls.Tracker()
    /** 트래커는 이 스레드 하나에서만 만진다 */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "clipbridge-calls") }

    fun hasListener(): Boolean = NotifyMirror.instance != null

    /** GET /call 용. 지금 떠 있는 통화 알림을 새로 읽는다(트래커 기록과 달리 항상 최신) */
    fun current(): List<CallInfo> {
        val svc = NotifyMirror.instance ?: return emptyList()
        val active = try { svc.activeNotifications } catch (_: Exception) { null } ?: return emptyList()
        return active.mapNotNull { read(it) }
    }

    /** 통화 알림이면 맥에 보내고 true. NotifyMirror.onNotificationPosted 가 맨 앞에서 부른다 */
    fun posted(sbn: StatusBarNotification): Boolean {
        val call = try { read(sbn) } catch (_: Exception) { null } ?: return false
        worker.execute { tracker.posted(call)?.let(::send) }
        return true
    }

    fun removed(key: String) {
        worker.execute { tracker.removed(key)?.let(::send) }
    }

    /** 리스너가 (다시) 붙었다. 떠 있는 통화를 다시 읽고, 그 사이 끝난 통화는 ended 로 보낸다 */
    fun listenerConnected(svc: NotificationListenerService) {
        val active = try { svc.activeNotifications } catch (_: Exception) { null } ?: return
        worker.execute {
            active.forEach { sbn -> read(sbn)?.let { c -> tracker.posted(c)?.let(::send) } }
            tracker.sync(active.map { it.key }.toSet()).forEach(::send)
        }
    }

    /** 맥이 누른 동작. 성공이면 null, 아니면 error 코드(PhoneApi.callStatus 참고) */
    fun fire(key: String, action: Calls.Action): String? {
        val svc = NotifyMirror.instance ?: return "no_listener"
        val sbn = try { svc.activeNotifications?.firstOrNull { it.key == key } } catch (_: Exception) { null }
            ?: return "gone"
        val pi = intent(sbn.notification, action) ?: return "unsupported"
        return try {
            pi.send()
            null
        } catch (_: PendingIntent.CanceledException) {
            "gone"
        } catch (e: RuntimeException) {
            Log.w(TAG, "통화 동작 실패: ${e.javaClass.simpleName}")
            "failed"
        }
    }

    /** «전화 걸기»(CALL_PHONE) 권한이 있는지. 앱 권한 카드와 /health 의 canCall 도 이 값을 쓴다 */
    fun canCall(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED

    /**
     * 맥에서 건 전화. 권한이 있으면 바로 걸고(ACTION_CALL), 없으면 다이얼러에 번호를 채운다(ACTION_DIAL).
     * 백그라운드 실행이 막히면 탭하면 열리는 알림을 띄운다(OpenLink 와 같은 방식). ACTION_CALL 알림은 탭하면 바로 걸린다.
     */
    fun dial(ctx: Context, number: String): Calls.DialResult {
        val tel = Uri.fromParts("tel", number, null)
        if (Calls.dialMode(canCall(ctx)) == Calls.DialMode.CALL) {
            val i = Intent(Intent.ACTION_CALL, tel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                val (opened, note) = OpenLink.launch(ctx, i, "맥에서 건 전화", "탭하면 바로 전화를 걸어요", "전화를 걸었다")
                return Calls.DialResult(opened, Calls.DialMode.CALL, note)
            } catch (e: SecurityException) {
                // 확인과 실행 사이에 권한이 꺼졌다. 다이얼러로 내려간다
                Log.w(TAG, "바로 걸기 거절 → 다이얼러: ${e.javaClass.simpleName}")
            }
        }
        val i = Intent(Intent.ACTION_DIAL, tel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val (opened, note) = OpenLink.launch(ctx, i, "맥에서 건 전화", "탭하면 다이얼러에 번호가 채워져요", "다이얼러를 열었다")
        return Calls.DialResult(opened, Calls.DialMode.DIAL, "전화 걸기 권한이 없어 번호만 채움 · $note")
    }

    // ── 알림 읽기 ──────────────────────────────────────────────────────────

    /** 통화 알림이면 CallInfo, 아니면 null */
    fun read(sbn: StatusBarNotification): CallInfo? {
        val n = sbn.notification ?: return null
        val state = state(n) ?: return null
        val person = person(n)
        val name = person?.name?.toString()?.takeIf { it.isNotBlank() }
            ?: n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() }
        val available = Calls.Action.values().filter { intent(n, it) != null }.toSet()
        return CallInfo(sbn.key, sbn.packageName, state, name?.take(80), Calls.numberFromUri(person?.uri),
            Calls.offered(state, available).toSet())
    }

    private fun state(n: Notification): Calls.State? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Calls.stateOfCallType(n.extras.getInt(Notification.EXTRA_CALL_TYPE, 0))?.let { return it }
        }
        if (n.category != Notification.CATEGORY_CALL) return null
        val ongoing = (n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE)) != 0
        return Calls.legacyState(ongoing, n.actions.orEmpty().map { it.title?.toString() })
    }

    /** 동작에 맞는 PendingIntent. CallStyle extra 가 먼저, 없으면 버튼 이름으로 고른다 */
    private fun intent(n: Notification, a: Calls.Action): PendingIntent? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val key = when (a) {
                Calls.Action.ANSWER -> Notification.EXTRA_ANSWER_INTENT
                Calls.Action.DECLINE -> Notification.EXTRA_DECLINE_INTENT
                Calls.Action.HANG_UP -> Notification.EXTRA_HANG_UP_INTENT
            }
            pendingIntent(n, key)?.let { return it }
        }
        return n.actions?.firstOrNull { Calls.labelKind(it.title?.toString()) == a }?.actionIntent
    }

    @Suppress("DEPRECATION")
    private fun person(n: Notification): Person? = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, Person::class.java)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> n.extras.getParcelable(Notification.EXTRA_CALL_PERSON)
        else -> null
    }

    @Suppress("DEPRECATION")
    private fun pendingIntent(n: Notification, key: String): PendingIntent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) n.extras.getParcelable(key, PendingIntent::class.java)
        else n.extras.getParcelable(key)

    // ── 맥으로 보내기 ──────────────────────────────────────────────────────

    private fun send(c: CallInfo) {
        try {
            MacClient(Config.MAC_BASE).send(MacApi.callPost(Config.TOKEN, c), 4000, 4000)
        } catch (e: Exception) {
            // 맥이 꺼져 있을 수 있다. 번호·이름은 기록하지 않는다
            Log.d(TAG, "통화 상태 전달 실패(무시): ${e.javaClass.simpleName}")
        }
    }
}
