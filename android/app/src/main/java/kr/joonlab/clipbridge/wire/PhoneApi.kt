package kr.joonlab.clipbridge.wire

import kr.joonlab.clipbridge.extras.BatteryState
import kr.joonlab.clipbridge.extras.CallInfo
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.extras.Media
import kr.joonlab.clipbridge.extras.MediaInfo
import kr.joonlab.clipbridge.extras.PhotoAlbum
import kr.joonlab.clipbridge.extras.PhotoItem
import kr.joonlab.clipbridge.extras.Photos
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 폰 수신 서버(ClipServerService, 포트 8788)가 받는 요청을 읽고 응답 본문을 만든다.
 * 맥(clipd 의 push_to_phone 과 cli 폴더의 스크립트)이 보내는 쪽이다.
 *
 * 형식의 기준은 protocol/PROTOCOL.md 와 protocol/fixtures/phone.*.json 이다.
 * Android 의존성이 없어서 ProtocolFixtureTest 가 같은 fixture 로 맞춘다.
 * 응답은 JSONObject 로 만들어 따옴표·줄바꿈이 든 값도 깨지지 않게 한다.
 */
object PhoneApi {
    const val PORT = 8788
    const val SMS_DEFAULT_LIMIT = 30

    // ── 요청 읽기 ─────────────────────────────────────────────────────────

    data class SmsQuery(val limit: Int, val q: String?, val with: String?)

    /** GET /sms?limit=&q=&with= 의 쿼리. limit 은 1..500, 없으면 30 */
    fun parseSmsQuery(path: String): SmsQuery {
        val qs = path.substringAfter('?', "")
        val params = qs.split("&").mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i) to URLDecoder.decode(it.substring(i + 1), "UTF-8")
        }.toMap()
        return SmsQuery(
            params["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: SMS_DEFAULT_LIMIT,
            params["q"], params["with"])
    }

    data class SmsSend(val to: String, val text: String)

    /** POST /sms 본문 {"to":"...","text":"..."} */
    fun parseSmsSend(body: String): SmsSend {
        val j = JSONObject(body)
        return SmsSend(j.optString("to"), j.optString("text"))
    }

    /** 맥 알림에서 한 일. 맥 clipd 가 alerter 결과를 읽고 보낸다. key 는 StatusBarNotification.key */
    sealed class NotifyCommand {
        abstract val key: String
        data class Reply(override val key: String, val text: String) : NotifyCommand()
        data class Action(override val key: String, val index: Int) : NotifyCommand()
        data class Dismiss(override val key: String) : NotifyCommand()
        /** 맥 알림 본문을 눌렀다. 폰 알림을 누른 것처럼 contentIntent 를 보낸다 */
        data class Open(override val key: String) : NotifyCommand()
    }

    const val NOTIFY_REPLY = "/notify/reply"
    const val NOTIFY_ACTION = "/notify/action"
    const val NOTIFY_DISMISS = "/notify/dismiss"
    const val NOTIFY_OPEN = "/notify/open"

    /**
     * POST /notify/reply {"key","text"}, /notify/action {"key","index"}, /notify/dismiss {"key"},
     * /notify/open {"key"} 을 읽는다.
     * 형식이 틀리면 null(400 bad request).
     */
    fun parseNotifyCommand(path: String, body: String): NotifyCommand? {
        val j = try { JSONObject(body) } catch (_: Exception) { return null }
        val key = j.optString("key")
        if (key.isEmpty()) return null
        return when (path) {
            NOTIFY_REPLY -> if (j.opt("text") is String) NotifyCommand.Reply(key, j.getString("text")) else null
            NOTIFY_ACTION -> (j.opt("index") as? Int)?.let { NotifyCommand.Action(key, it) }
            NOTIFY_DISMISS -> NotifyCommand.Dismiss(key)
            NOTIFY_OPEN -> NotifyCommand.Open(key)
            else -> null
        }
    }

    /**
     * 알림 명령 응답의 HTTP 상태. error 가 null 이면 200.
     * gone 404 · no_listener 503 · no_reply/bad_index/empty/no_intent 422 · bad request 400 · 그 밖 500
     */
    fun notifyCommandStatus(failure: String?): Int = when (failure) {
        null -> 200
        "gone" -> 404
        "no_listener" -> 503
        "no_reply", "bad_index", "empty", "no_intent" -> 422
        "bad request" -> 400
        else -> 500
    }

    fun notifyCommandReply(failure: String?): String =
        if (failure == null) JSONObject().put("ok", true).toString() else error(failure)

    /**
     * /notify/open 이 성공했을 때의 응답. contentIntent 를 보냈다는 뜻이지 화면이 열렸다는 뜻은 아니다.
     * locked: 폰이 잠겨 있다(잠금을 풀어야 보이거나, 기기에 따라 열리지 않는다).
     * direct: «다른 앱 위에 표시»가 허용돼 있다. false 면 Android 가 뒤에서 화면 띄우기를 막을 수 있다.
     */
    fun notifyOpenReply(locked: Boolean, direct: Boolean): String =
        JSONObject().put("ok", true).put("locked", locked).put("direct", direct).toString()

    /** POST /media {"action","package"?} — package 를 빼면 재생 중인 앱 */
    data class MediaCommand(val action: Media.Action, val pkg: String?)

    /** 형식이 틀리거나 모르는 action 이면 null(400 bad request) */
    fun parseMediaCommand(body: String): MediaCommand? {
        val j = try { JSONObject(body) } catch (_: Exception) { return null }
        val action = Media.Action.of(j.opt("action") as? String) ?: return null
        val pkg = j.opt("package")
        if (pkg != null && pkg != JSONObject.NULL && (pkg !is String || pkg.isEmpty() || pkg.length > 255)) return null
        return MediaCommand(action, pkg as? String)
    }

    /** 미디어 명령 응답의 HTTP 상태. no_access 503 · no_session 404 · unsupported 422 · bad request 400 */
    fun mediaStatus(failure: String?): Int = when (failure) {
        null -> 200
        Media.Failure.NO_ACCESS.code -> 503
        Media.Failure.NO_SESSION.code -> 404
        Media.Failure.UNSUPPORTED.code -> 422
        "bad request" -> 400
        else -> 500
    }

    /** POST /media 성공 응답. action 은 실제로 보낸 동작(toggle 은 play·pause 로 바뀐다) */
    fun mediaReply(pkg: String, action: Media.Action): String =
        JSONObject().put("ok", true).put("package", pkg).put("action", action.wire).toString()

    /** GET /media. access=false 면 알림 접근이 꺼져 있어 세션을 읽지 못했다(sessions 는 빈 배열) */
    fun mediaList(access: Boolean, sessions: List<MediaInfo>): String = JSONObject()
        .put("ok", true)
        .put("access", access)
        .put("sessions", JSONArray().also { a ->
            sessions.forEach { s ->
                a.put(JSONObject()
                    .put("package", s.pkg)
                    .put("app", s.app)
                    .put("title", s.title)
                    .put("artist", s.artist)
                    .put("state", s.state)
                    .put("can_next", s.canNext)
                    .put("can_previous", s.canPrevious))
            }
        })
        .toString()

    /** POST /ring {"action":"start","seconds"?} 또는 {"action":"stop"}. seconds 는 Ring.seconds 로 5~120 에 맞춘다 */
    data class RingCommand(val start: Boolean, val seconds: Int?)

    /** 형식이 틀리면 null(400 bad request). seconds 가 정수가 아니면 틀린 것으로 본다 */
    fun parseRing(body: String): RingCommand? {
        val j = try { JSONObject(body) } catch (_: Exception) { return null }
        val sec = j.opt("seconds")
        val seconds = when {
            sec == null || sec == JSONObject.NULL -> null
            sec is Int -> sec
            else -> return null
        }
        return when (j.opt("action")) {
            "start" -> RingCommand(true, seconds)
            "stop" -> if (seconds == null) RingCommand(false, null) else null
            else -> null
        }
    }

    /** POST·GET /ring 응답. seconds 는 남은 초(울리지 않으면 0) */
    fun ringReply(ringing: Boolean, seconds: Int): String =
        JSONObject().put("ok", true).put("ringing", ringing).put("seconds", seconds).toString()

    /** POST /fetch — 맥이 내보낸 파일을 받아 가라(cli/file2phone). id 는 내용의 SHA-256 */
    data class Fetch(val id: String, val name: String, val size: Long, val mime: String)

    /** 형식이 틀리면 null(400 bad request). id 는 hex 64자, size 는 0~2GB, name 은 1~255자 */
    fun parseFetch(body: String): Fetch? {
        val j = try { JSONObject(body) } catch (_: Exception) { return null }
        val id = j.optString("id")
        val name = j.optString("name").substringAfterLast('/').trim()
        val size = (j.opt("size") as? Number)?.toLong() ?: return null
        if (!FileTransfer.validId(id) || name.isEmpty() || name.length > 255) return null
        if (size < 0 || size > FileTransfer.MAX_FILE_BYTES) return null
        return Fetch(id, name, size, j.optString("mime").ifEmpty { "application/octet-stream" })
    }

    fun fetchReply(saved: String, bytes: Long, resumedFrom: Long): String =
        JSONObject().put("ok", true).put("saved", saved).put("bytes", bytes).put("resumed_from", resumedFrom).toString()

    /** POST /clip-image 의 응답. bytes 는 받은 PNG 크기 */
    fun clipImageReply(bytes: Int): String = JSONObject().put("ok", true).put("bytes", bytes).toString()

    /** POST /file 의 X-Filename(URL 인코딩). 없으면 mac-file, 디코딩에 실패하면 원문 */
    fun decodeFileName(raw: String?): String {
        if (raw.isNullOrEmpty()) return "mac-file"
        return try { URLDecoder.decode(raw, "UTF-8") } catch (_: Exception) { raw }
    }

    // ── 응답 만들기 ───────────────────────────────────────────────────────

    /** 토큰이 맞을 때의 /health. 토큰이 없으면 서비스가 {"ok":true} 만 보낸다 */
    fun health(device: String, bound: String, canOpenDirectly: Boolean, canSendSms: Boolean, canReadSms: Boolean,
               canCall: Boolean): String =
        JSONObject()
            .put("ok", true)
            .put("device", device)
            .put("bound", bound)
            .put("canOpenDirectly", canOpenDirectly)
            .put("canSendSms", canSendSms)
            .put("canReadSms", canReadSms)
            .put("canCall", canCall)
            .toString()

    fun clipReply(ok: Boolean, chars: Int): String = JSONObject().put("ok", ok).put("chars", chars).toString()

    fun openReply(opened: Boolean, note: String): String =
        JSONObject().put("ok", true).put("opened", opened).put("note", note).toString()

    fun fileReply(ok: Boolean, saved: String): String = JSONObject().put("ok", ok).put("saved", saved).toString()

    fun smsSendReply(ok: Boolean, note: String): String = JSONObject().put("ok", ok).put("note", note).toString()

    /** rows 는 SmsReader.query 가 돌려준 배열 */
    fun smsList(canRead: Boolean, rows: JSONArray): String =
        JSONObject().put("ok", true).put("canRead", canRead).put("messages", rows).toString()

    /** GET /battery — 지금 배터리. 맥 CLI(phone-battery)가 직접 묻는다 */
    fun battery(s: BatteryState): String = batteryJson(s).put("ok", true).toString()

    /** 배터리 상태 JSON(level·charging·plugged·temp_c). 맥 POST /battery 본문도 같은 모양이다 */
    fun batteryJson(s: BatteryState): JSONObject = JSONObject()
        .put("level", s.level)
        .put("charging", s.charging)
        .put("plugged", s.plugged)
        .put("temp_c", s.tempC ?: JSONObject.NULL)

    // ── 사진(GET /photos…) ────────────────────────────────────────────────

    /** 읽을 수 있는 종류를 Kind 순서대로(photo, video) */
    private fun readableJson(readable: Set<Photos.Kind>) =
        JSONArray().also { a -> Photos.Kind.values().filter { it in readable }.forEach { a.put(it.wire) } }

    /** GET /photos/albums. access 가 none 이면 albums 는 빈 배열이다. readable 은 지금 권한으로 읽을 수 있는 종류 */
    fun photoAlbums(access: Photos.Access, readable: Set<Photos.Kind>, albums: List<PhotoAlbum>): String = JSONObject()
        .put("ok", true)
        .put("access", access.wire)
        .put("readable", readableJson(readable))
        .put("albums", JSONArray().also { a ->
            albums.forEach {
                a.put(JSONObject().put("id", it.id).put("name", it.name).put("count", it.count)
                    .put("cover", it.cover ?: JSONObject.NULL))
            }
        })
        .toString()

    /** GET /photos?album=&kind=&cursor=&limit= 한 쪽. next 가 null 이면 끝. kind 는 photo·video, duration_ms 는 동영상 길이 */
    fun photoPage(access: Photos.Access, readable: Set<Photos.Kind>, items: List<PhotoItem>, next: String?): String = JSONObject()
        .put("ok", true)
        .put("access", access.wire)
        .put("readable", readableJson(readable))
        .put("items", JSONArray().also { a ->
            items.forEach {
                a.put(JSONObject().put("id", it.id).put("kind", it.kind.wire).put("name", it.name).put("mime", it.mime)
                    .put("taken_ms", it.takenMs).put("size", it.size).put("width", it.width).put("height", it.height)
                    .put("duration_ms", it.durationMs ?: JSONObject.NULL))
            }
        })
        .put("next", next ?: JSONObject.NULL)
        .toString()

    /**
     * GET /photos/<id> 응답 헤더(본문은 원본 바이트). start 가 0 보다 크면 206 과 Content-Range.
     * 파일 이름은 URLEncoder 로 싣는다(맥은 unquote_plus 로 푼다).
     */
    fun photoOriginalHeaders(name: String, mime: String, size: Long, start: Long): Map<String, String> {
        val h = linkedMapOf(
            "Content-Type" to mime,
            "Content-Length" to (size - start).toString(),
            "Accept-Ranges" to "bytes",
            "X-Filename" to URLEncoder.encode(name, "UTF-8"),
        )
        if (start > 0) h["Content-Range"] = "bytes $start-${size - 1}/$size"
        return h
    }

    // ── 통화(GET /call, POST /call/action·/call/dial) ─────────────────────

    /** POST /call/action {"key","action"} — 형식이 틀리거나 모르는 action 이면 null(400) */
    fun parseCallAction(body: String): Pair<String, Calls.Action>? {
        val j = try { JSONObject(body) } catch (_: Exception) { return null }
        val key = j.opt("key") as? String ?: return null
        if (key.isEmpty() || key.length > 512) return null
        val a = Calls.Action.of(j.opt("action") as? String) ?: return null
        return key to a
    }

    /** POST /call/dial {"number"} — 번호 규칙(Calls.dialNumber)에 맞지 않으면 null(400 bad number) */
    fun parseDial(body: String): String? {
        val j = try { JSONObject(body) } catch (_: Exception) { return null }
        return Calls.dialNumber(j.opt("number") as? String)
    }

    /** 통화 명령 응답의 HTTP 상태. gone 404 · unsupported 422 · no_listener 503 · bad request·bad number 400 */
    fun callStatus(failure: String?): Int = when (failure) {
        null -> 200
        "gone" -> 404
        "unsupported" -> 422
        "no_listener" -> 503
        "bad request", "bad number" -> 400
        else -> 500
    }

    fun callReply(failure: String?): String =
        if (failure == null) JSONObject().put("ok", true).toString() else error(failure)

    /**
     * POST /call/dial 응답. mode 는 call(바로 걸었다)·dial(전화 걸기 권한이 없어 다이얼러에 번호만 채웠다),
     * opened 는 화면을 바로 띄웠는지(false 면 탭하면 열리는 알림을 띄웠다).
     */
    fun dialReply(r: Calls.DialResult): String = JSONObject()
        .put("ok", true)
        .put("opened", r.opened)
        .put("mode", r.mode.wire)
        .put("note", r.note)
        .toString()

    /** GET /call — 지금 폰에 떠 있는 통화. access=false 면 알림 접근이 꺼져 있어 읽지 못했다 */
    fun callList(access: Boolean, calls: List<CallInfo>): String = JSONObject()
        .put("ok", true)
        .put("access", access)
        .put("calls", JSONArray().also { a -> calls.forEach { a.put(callJson(it)) } })
        .toString()

    /** 통화 한 건. 맥 POST /call 본문과 GET /call 의 항목이 같은 모양이다 */
    fun callJson(c: CallInfo): JSONObject = JSONObject()
        .put("key", c.key)
        .put("pkg", c.pkg)
        .put("state", c.state.wire)
        .put("name", c.name ?: JSONObject.NULL)
        .put("number", c.number ?: JSONObject.NULL)
        .put("actions", JSONArray().also { a ->
            Calls.Action.values().filter { it in c.actions }.forEach { a.put(it.wire) }
        })

    fun error(message: String): String = JSONObject().put("ok", false).put("error", message).toString()
}
