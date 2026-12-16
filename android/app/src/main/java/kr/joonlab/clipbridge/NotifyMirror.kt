package kr.joonlab.clipbridge

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kr.joonlab.clipbridge.notify.NotifyActions
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient
import kr.joonlab.clipbridge.wire.PhoneApi
import kotlin.concurrent.thread

/**
 * 폰 알림을 맥으로 미러링하고, 맥에서 한 답장·버튼·닫기를 폰 알림에 그대로 시킨다.
 *
 * 이건 클립보드와 달리 **사용자가 설정에서 직접 허용**해야 한다(알림 접근 권한).
 * adb 로도 줄 수 있지만(`cmd notification allow_listener`), 정식 경로는 설정 화면이다.
 *
 * 1차 필터는 여기서 한다 — 폰에는 상주·진행률 알림이 끊임없이 흐르고, 그걸 다 보내면
 * 맥이 알림 폭탄을 맞는다. 앱별 허용/차단 같은 2차 필터는 맥(clipd)에서 한다.
 *
 * 흐름
 * - 알림이 오면 버튼(최대 3개)과 답장 칸 유무를 같이 보낸다(POST /notify). 고르는 규칙은 NotifyActions.
 * - 맥으로 보낸 알림이 폰에서 지워지면 맥에 알린다(POST /notify-removed).
 * - 맥에서 온 명령(폰 수신 서버 /notify/reply·action·dismiss·open)은 execute 가 처리한다.
 *   답장은 RemoteInput.addResultsToIntent 로 글을 붙여 action 의 PendingIntent 를 보낸다(Unison 구조 참고, NOTICE).
 */
class NotifyMirror : NotificationListenerService() {

    companion object {
        private const val TAG = "ClipBridge"
        /** 맥에서 답장·버튼을 누른 뒤, 그 알림이 갱신돼도 맥에 다시 띄우지 않는 시간 */
        private const val QUIET_AFTER_COMMAND_MS = 10_000L

        /** 지금 연결된 리스너. 알림 접근이 꺼져 있으면 null 이다. */
        @Volatile var instance: NotifyMirror? = null
            private set

        /** 최근 보낸 것 — 같은 알림이 갱신될 때마다 다시 보내지 않게 */
        private val recent = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 200
        }

        /** 맥으로 보낸 알림 key. 이것만 지워질 때 맥에 알린다(다른 알림 삭제로 맥을 깨우지 않게). */
        private val forwarded = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 300
        }

        /** key → 이 시각까지 다시 보내지 않음(맥에서 답장한 직후의 갱신) */
        private val quietUntil = HashMap<String, Long>()

        /**
         * 맥에서 온 명령을 처리한다. 성공이면 null, 실패면 error 코드(PhoneApi.notifyCommandStatus 참고).
         * 폰 수신 서버(ClipServerService)가 부른다.
         */
        fun execute(cmd: PhoneApi.NotifyCommand): String? {
            val svc = instance ?: return "no_listener"
            return svc.run(cmd)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        CallWatch.listenerConnected(this)
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try {
            if (sbn.packageName == packageName) return              // 자기 알림
            // 통화 알림은 상주 알림이라 아래에서 걸러진다. 먼저 통화로 따로 보낸다(CallWatch → 맥 POST /call)
            if (CallWatch.posted(sbn)) return
            val n = sbn.notification ?: return
            if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return   // 상주(음악·다운로드)
            if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return   // 묶음 머리글

            val e = n.extras
            val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = (e.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: e.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
            if (title.isBlank() && text.isBlank()) return

            val now = System.currentTimeMillis()
            synchronized(quietUntil) {
                val until = quietUntil[sbn.key]
                if (until != null) {
                    if (now < until) return
                    quietUntil.remove(sbn.key)
                }
            }

            // 같은 내용이 30초 안에 또 오면 버린다(진행률·재게시)
            val sig = "${sbn.packageName}|$title|$text"
            synchronized(recent) {
                val last = recent[sig]
                if (last != null && now - last < 30_000) return
                recent[sig] = now
            }

            val appName = try {
                packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
            } catch (ex: Exception) { sbn.packageName }

            val summary = NotifyActions.summarize(infos(n.actions))
            synchronized(forwarded) { forwarded[sbn.key] = now }

            post(MacApi.notifyPost(Config.TOKEN, MacApi.Notice(
                pkg = sbn.packageName,
                app = appName,
                title = title,
                text = text,
                category = n.category ?: "",
                `when` = n.`when`,
                key = sbn.key,
                actions = summary.buttons.map { MacApi.NoticeAction(it.index, it.title) },
                reply = summary.replyIndex != null,
            )))
        } catch (ex: Exception) {
            Log.w(TAG, "알림 처리 실패: ${ex.message}")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        try {
            CallWatch.removed(sbn.key)
            val sent = synchronized(forwarded) { forwarded.remove(sbn.key) != null }
            if (!sent) return
            synchronized(quietUntil) { quietUntil.remove(sbn.key) }
            post(MacApi.notifyRemovedPost(Config.TOKEN, sbn.key))
        } catch (ex: Exception) {
            Log.w(TAG, "알림 삭제 처리 실패: ${ex.message}")
        }
    }

    private fun post(req: kr.joonlab.clipbridge.wire.WireRequest) {
        thread {
            try {
                MacClient(Config.MAC_BASE).send(req, 4000, 4000)
            } catch (e: Exception) {
                // 맥이 꺼져 있는 게 정상 상태일 수 있다 — 조용히 넘어간다
                Log.d(TAG, "알림 전달 실패(무시): ${e.javaClass.simpleName}")
            }
        }
    }

    // ── 맥에서 온 명령 ──────────────────────────────────────────────────────

    private fun infos(actions: Array<Notification.Action>?): List<NotifyActions.ActionInfo> =
        actions.orEmpty().map { a ->
            NotifyActions.ActionInfo(
                title = a.title?.toString().orEmpty(),
                inputs = a.remoteInputs.orEmpty().map { NotifyActions.InputInfo(it.resultKey, it.allowFreeFormInput) },
                contextual = a.isContextual,
            )
        }

    private fun find(key: String): StatusBarNotification? =
        try { activeNotifications?.firstOrNull { it.key == key } } catch (_: Exception) { null }

    private fun run(cmd: PhoneApi.NotifyCommand): String? {
        val sbn = find(cmd.key)
        if (cmd is PhoneApi.NotifyCommand.Dismiss) {
            // 이미 없으면 할 일이 없다(성공으로 본다)
            if (sbn != null) try { cancelNotification(cmd.key) } catch (_: Exception) { return "failed" }
            return null
        }
        if (cmd is PhoneApi.NotifyCommand.Open) return open(cmd.key, sbn)
        val actions = sbn?.notification?.actions
        val infos = if (sbn == null) null else infos(actions)
        return try {
            when (cmd) {
                is PhoneApi.NotifyCommand.Reply -> when (val p = NotifyActions.planReply(infos, cmd.text)) {
                    is NotifyActions.Outcome.Fail -> p.why.code
                    is NotifyActions.Outcome.Ok -> {
                        val action = actions!![p.value.actionIndex]
                        val results = Bundle().apply { p.value.results.forEach { (k, v) -> putCharSequence(k, v) } }
                        val fillIn = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        RemoteInput.addResultsToIntent(action.remoteInputs, fillIn, results)
                        quiet(cmd.key)
                        action.actionIntent.send(this, 0, fillIn)
                        null
                    }
                }
                is PhoneApi.NotifyCommand.Action -> when (val p = NotifyActions.planAction(infos, cmd.index)) {
                    is NotifyActions.Outcome.Fail -> p.why.code
                    is NotifyActions.Outcome.Ok -> {
                        quiet(cmd.key)
                        actions!![p.value].actionIntent.send()
                        null
                    }
                }
                is PhoneApi.NotifyCommand.Dismiss, is PhoneApi.NotifyCommand.Open -> null
            }
        } catch (e: PendingIntent.CanceledException) {
            "gone"
        } catch (e: RuntimeException) {
            // 예상 못 한 오류로 앱 프로세스가 죽지 않게 한다
            Log.w(TAG, "알림 명령 실패: ${e.javaClass.simpleName}")
            "failed"
        }
    }

    /**
     * 맥 알림 본문을 눌렀다. 폰 알림을 누른 것처럼 contentIntent 를 보낸다.
     * Android 는 뒤에 있는 앱이 화면을 띄우는 것을 막는다. «다른 앱 위에 표시»가 허용돼 있으면
     * 그 권한으로 띄우도록 ActivityOptions 로 허락한다(Android 14 부터 보내는 쪽이 밝혀야 한다).
     * 폰이 잠겨 있으면 잠금을 풀어야 보이거나 열리지 않을 수 있다. 응답의 locked 로 맥에 알린다(PhoneHttpCore).
     * 알림이 «누르면 지워짐»(FLAG_AUTO_CANCEL)이면 폰에서 누를 때처럼 지운다.
     */
    private fun open(key: String, sbn: StatusBarNotification?): String? {
        val n = sbn?.notification
        val pi = n?.contentIntent
        NotifyActions.planOpen(sbn != null, pi != null)?.let { return it.code }
        return try {
            val opts = if (android.os.Build.VERSION.SDK_INT >= 34)
                android.app.ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                    .toBundle()
            else null
            pi!!.send(this, 0, null, null, null, null, opts)
            if (n.flags and Notification.FLAG_AUTO_CANCEL != 0) {
                try { cancelNotification(key) } catch (_: Exception) {}
            }
            null
        } catch (e: PendingIntent.CanceledException) {
            "gone"
        } catch (e: RuntimeException) {
            Log.w(TAG, "알림 열기 실패: ${e.javaClass.simpleName}")
            "failed"
        }
    }

    private fun quiet(key: String) {
        synchronized(quietUntil) { quietUntil[key] = System.currentTimeMillis() + QUIET_AFTER_COMMAND_MS }
    }
}
