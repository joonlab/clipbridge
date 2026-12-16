package kr.joonlab.clipbridge.core

import kr.joonlab.clipbridge.NotPairedException
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.extras.Photos
import kr.joonlab.clipbridge.extras.Ring
import kr.joonlab.clipbridge.wire.FileTransfer
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient
import kr.joonlab.clipbridge.wire.PhoneApi
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * 폰 수신 서버의 HTTP 처리(요청줄·헤더 읽기, 토큰 확인, 경로별 처리, 응답 쓰기).
 *
 * 소켓을 어느 주소에 여는지(Tailscale 주소만)와 상주 알림은 ClipServerService 가 맡고, 여기서는 받은 연결 하나를
 * 처리한다. Android 가 있어야 되는 동작은 PhoneBackend 로 받는다. 그래서 JVM 에서 이 클래스를 127.0.0.1 임의 포트에
 * 띄우고 진짜 clipd 가 보내는 요청을 받을 수 있다(scripts/e2e.sh, PhoneCoreE2ETest).
 *
 * token 은 요청마다 다시 읽는다(페어링을 새로 하면 바로 바뀐 토큰으로 확인한다). 빈 값이면 모든 요청을 거절한다.
 */
class PhoneHttpCore(
    private val backend: PhoneBackend,
    private val token: () -> String,
) {
    companion object {
        const val MAX_BYTES = 256 * 1024
        const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024   // 2GB
        const val READ_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 8192
        private const val PART_MAX_AGE_MS = 24L * 3600 * 1000

        /** 본문을 MAX_BYTES 안에서 통째로 읽는 POST 경로 */
        private val SMALL_POSTS = setOf(
            "/clip", "/open", "/fetch", "/notify/reply", "/notify/action", "/notify/dismiss",
            "/notify/open", "/media", "/ring", "/call/action", "/call/dial", "/sms")
    }

    /** 연결 하나를 새 스레드에서 처리한다(서버의 accept 루프가 부른다) */
    fun accept(sock: Socket) {
        thread(name = "clip-request") { handle(sock) }
    }

    /** 연결 하나를 처리하고 닫는다. 예외는 밖으로 내지 않는다 */
    fun handle(sock: Socket) {
        sock.use { s ->
            try {
                s.soTimeout = READ_TIMEOUT_MS
                handle(BufferedInputStream(s.getInputStream()), s.getOutputStream(), s.inetAddress?.hostAddress)
            } catch (e: Exception) {
                backend.warn("요청 처리 실패: ${e.message}")
            }
        }
    }

    /** 요청 하나(요청줄·헤더·본문)를 읽고 응답을 쓴다. remote 는 기록용 주소 */
    fun handle(input: BufferedInputStream, out: OutputStream, remote: String?) {
        val (line, headers) = readHeaders(input) ?: return
        val parts = line.split(" ")
        val method = parts.getOrNull(0) ?: ""
        val path = parts.getOrNull(1) ?: ""

        val expected = token()
        val given = headers["x-clipbridge-token"] ?: ""
        val authorized = expected.isNotEmpty() && MessageDigest.isEqual(
            given.toByteArray(), expected.toByteArray())

        if (method == "GET" && path == "/health") {
            // 토큰 없이는 «살아 있다»만 알려 준다. 기기 모델·바인딩 주소·권한 상태는
            // tailnet 안 다른 기기가 알 필요가 없는 정보라 토큰이 맞을 때만 준다.
            if (!authorized) {
                reply(out, 200, """{"ok":true}""")
                return
            }
            reply(out, 200, PhoneApi.health(
                device = backend.deviceModel(),
                bound = backend.boundTo(),
                canOpenDirectly = backend.canOpenDirectly(),
                canSendSms = backend.canSendSms(),
                canReadSms = backend.canReadSms(),
                canCall = backend.canCall()))
            return
        }
        if (!authorized) {
            backend.warn("토큰 불일치 — $remote")
            reply(out, 403, PhoneApi.error("forbidden"))
            return
        }
        if (method == "GET") {
            get(out, path, headers)
            return
        }
        if (method != "POST") {
            reply(out, 404, PhoneApi.error("not found"))
            return
        }
        post(input, out, path, headers)
    }

    // ── GET ──────────────────────────────────────────────────────────────

    private fun get(out: OutputStream, path: String, headers: Map<String, String>) {
        when {
            path == "/battery" -> {
                val b = backend.battery()
                if (b == null) reply(out, 500, PhoneApi.error("battery unavailable"))
                else reply(out, 200, PhoneApi.battery(b))
            }
            path == "/ring" -> {
                val (ringing, left) = backend.ringStatus()
                reply(out, 200, PhoneApi.ringReply(ringing, left))
            }
            path == "/media" -> {
                val (access, sessions) = backend.mediaList()
                reply(out, 200, PhoneApi.mediaList(access, sessions))
            }
            path.startsWith("/sms") -> {
                val sq = PhoneApi.parseSmsQuery(path)
                reply(out, 200, PhoneApi.smsList(backend.canReadSms(), backend.smsQuery(sq.limit, sq.q, sq.with)))
            }
            // 사진 둘러보기(cli/phone-photos). 앨범·쪽·썸네일·원본
            path.startsWith("/photos") -> servePhotos(out, path, headers["range"])
            // 지금 폰에 떠 있는 통화(cli/phone-call status)
            path == "/call" -> reply(out, 200, PhoneApi.callList(backend.callListener(), backend.currentCalls()))
            else -> reply(out, 404, PhoneApi.error("not found"))
        }
    }

    // ── POST ─────────────────────────────────────────────────────────────

    private fun post(input: BufferedInputStream, out: OutputStream, path: String, headers: Map<String, String>) {
        val len = headers["content-length"]?.toLongOrNull() ?: 0L

        // 파일은 통째로 메모리에 올리지 않는다 — 소켓에서 바로 흘려 쓴다
        if (path == "/file") {
            if (len <= 0 || len > MAX_FILE_BYTES) return reply(out, 413, PhoneApi.error("bad length"))
            val name = PhoneApi.decodeFileName(headers["x-filename"])
            val mime = headers["x-mime"] ?: "application/octet-stream"
            val (ok, msg) = backend.saveDownload(name, mime, input, len)
            if (ok) backend.received("📎 $msg")
            reply(out, if (ok) 200 else 500, PhoneApi.fileReply(ok, msg))
            return
        }

        // 맥 클립보드의 이미지(PNG). 상한이 다른 경로보다 크다
        if (path == "/clip-image") {
            if (len <= 0 || len > MacApi.MAX_CLIP_IMAGE_BYTES) return reply(out, 413, PhoneApi.error("bad length"))
            val png = readBody(input, len.toInt())
            if (png.size.toLong() != len) return reply(out, 400, PhoneApi.error("incomplete"))
            if (!MacApi.isPng(png)) return reply(out, 415, PhoneApi.error("not png"))
            val ok = backend.setClipboardImage(png)
            if (ok) backend.received("🖼 이미지 ${png.size / 1024}KB")
            reply(out, if (ok) 200 else 500,
                if (ok) PhoneApi.clipImageReply(png.size) else PhoneApi.error("clipboard failed"))
            return
        }

        if (path !in SMALL_POSTS) return reply(out, 404, PhoneApi.error("not found"))
        if (len <= 0 || len > MAX_BYTES) return reply(out, 413, PhoneApi.error("bad length"))
        val body = String(readBody(input, len.toInt()), Charsets.UTF_8)

        when (path) {
            "/clip" -> {
                val ok = backend.setClipboard(body)
                if (ok) backend.received(body.take(40).replace("\n", "⏎"))
                reply(out, if (ok) 200 else 500, PhoneApi.clipReply(ok, body.length))
            }

            "/open" -> {
                val (direct, msg) = backend.openLink(body)
                backend.received("🔗 ${body.take(34)}")
                reply(out, 200, PhoneApi.openReply(direct, msg))
            }

            // 맥이 내보낸 파일을 받아 간다(cli/file2phone). 끊기면 맥이 다시 부르고, 받은 자리부터 이어 받는다
            "/fetch" -> {
                val f = PhoneApi.parseFetch(body) ?: return reply(out, 400, PhoneApi.error("bad request"))
                // 오래 걸릴 수 있다. 응답은 다 받은 뒤에 간다(맥 CLI 가 기다린다)
                val (status, json) = fetch(f)
                if (status == 200) backend.received("📎 ${f.name}")
                reply(out, status, json)
            }

            // 맥 알림에서 한 답장·버튼·닫기·본문 누르기(clipd 가 alerter 결과를 읽고 보낸다)
            "/notify/reply", "/notify/action", "/notify/dismiss", "/notify/open" -> {
                val cmd = PhoneApi.parseNotifyCommand(path, body)
                val failure = if (cmd == null) "bad request" else backend.notifyCommand(cmd)
                // 답장 글은 기록하지 않는다
                if (failure == null) backend.info("맥 알림 명령 ${path.substringAfterLast('/')}")
                val json = if (failure == null && cmd is PhoneApi.NotifyCommand.Open)
                    PhoneApi.notifyOpenReply(backend.phoneLocked(), backend.canOpenDirectly())
                else PhoneApi.notifyCommandReply(failure)
                reply(out, PhoneApi.notifyCommandStatus(failure), json)
            }

            // 재생·일시정지·다음·이전(cli/phone-media). 알림 접근이 있어야 된다
            "/media" -> {
                val cmd = PhoneApi.parseMediaCommand(body) ?: return reply(out, 400, PhoneApi.error("bad request"))
                when (val r = backend.mediaCommand(cmd.action, cmd.pkg)) {
                    is MediaOutcome.Ok -> reply(out, 200, PhoneApi.mediaReply(r.pkg, r.action))
                    is MediaOutcome.Fail -> reply(out, PhoneApi.mediaStatus(r.code), PhoneApi.error(r.code))
                }
            }

            // 폰 찾기(cli/phone-ring). 알람 볼륨 최대·손전등 깜빡임, 최대 120초
            "/ring" -> {
                val cmd = PhoneApi.parseRing(body) ?: return reply(out, 400, PhoneApi.error("bad request"))
                if (cmd.start) {
                    val left = backend.ringStart(Ring.seconds(cmd.seconds))
                    reply(out, 200, PhoneApi.ringReply(true, left))
                } else {
                    backend.ringStop()
                    reply(out, 200, PhoneApi.ringReply(false, 0))
                }
            }

            // 맥 알림의 받기·거절·끊기, 또는 cli/phone-call answer|decline|hangup
            "/call/action" -> {
                val cmd = PhoneApi.parseCallAction(body)
                val failure = if (cmd == null) "bad request" else backend.callAction(cmd.first, cmd.second)
                if (failure == null) backend.info("통화 ${cmd!!.second.wire}")
                reply(out, PhoneApi.callStatus(failure), PhoneApi.callReply(failure))
            }

            // 맥에서 건 전화. «전화 걸기» 권한이 있으면 바로 걸고(ACTION_CALL), 없으면 다이얼러에 번호만 채운다(ACTION_DIAL)
            "/call/dial" -> {
                val number = PhoneApi.parseDial(body) ?: return reply(out, 400, PhoneApi.error("bad number"))
                val r = backend.dial(number)
                backend.received(if (r.mode == Calls.DialMode.CALL) "📞 전화 걸기" else "📞 다이얼러")
                reply(out, 200, PhoneApi.dialReply(r))
            }

            "/sms" -> {
                val sms = PhoneApi.parseSmsSend(body)
                val (ok, msg) = backend.smsSend(sms.to, sms.text)
                if (ok) backend.received("✉️ ${sms.to}")
                reply(out, if (ok) 200 else 500, PhoneApi.smsSendReply(ok, msg))
            }
        }
    }

    // ── /fetch: 맥이 내보낸 파일을 이어 받기 ───────────────────────────────

    /**
     * 받는 중인 바이트는 partsDir/<id>.part 에 이어 쓴다. 망이 끊겨 맥이 /fetch 를 다시 부르면 그 자리부터
     * Range 로 이어 받는다. 다 받으면 SHA-256 이 id 와 같은지 본 뒤에만 「다운로드」로 옮긴다.
     * (HTTP 상태, 응답 JSON)
     */
    fun fetch(f: PhoneApi.Fetch): Pair<Int, String> {
        val dir = backend.partsDir().apply { mkdirs() }
        prune(dir)
        val part = File(dir, f.id + ".part")
        return try {
            val mac = MacClient(backend.macBase())
            val d = FileTransfer.download(mac, token(), f.id, f.size, part, stopAfterBytes = backend.fetchBudget(f.id))
            if (!d.done) return 504 to PhoneApi.error("mac unreachable (${part.length()}/${f.size})")
            val (ok, msg) = part.inputStream().use { backend.saveDownload(f.name, f.mime, it, f.size) }
            if (!ok) return 500 to PhoneApi.error(msg)
            part.delete()
            backend.info("맥에서 파일 받음 ${f.size}바이트 (${d.resumedFrom}바이트부터 이어 받음)")
            200 to PhoneApi.fetchReply(msg, f.size, d.resumedFrom)
        } catch (e: NotPairedException) {
            409 to PhoneApi.error("not paired")
        } catch (e: FileTransfer.Fatal) {
            // 맥이 파일을 내주지 않았거나(404·410) 해시가 틀렸다. 다시 해도 같다
            502 to PhoneApi.error("mac: ${e.message}")
        } catch (e: IOException) {
            // 망이 끊겼다. 받은 만큼은 part 에 남아 다음 /fetch 가 이어 받는다
            504 to PhoneApi.error("mac unreachable (${part.length()}/${f.size})")
        }
    }

    private fun prune(dir: File) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { if (now - it.lastModified() > PART_MAX_AGE_MS) it.delete() }
    }

    // ── GET /photos… (규칙은 extras/Photos.kt) ─────────────────────────────

    private fun servePhotos(out: OutputStream, path: String, range: String?) {
        val route = Photos.route(path) ?: return reply(out, 400, PhoneApi.error("bad request"))
        val access = backend.photoAccess()
        val none = access == Photos.Access.NONE
        val readable = if (none) emptySet() else backend.photoReadable()
        when (route) {
            is Photos.Route.Albums ->
                reply(out, 200, PhoneApi.photoAlbums(access, readable,
                    if (none) emptyList() else backend.photoAlbums(route.kinds)))
            is Photos.Route.Page -> {
                val items = if (none) emptyList() else backend.photoPage(route.album, route.cursor, route.limit, route.kinds)
                reply(out, 200, PhoneApi.photoPage(access, readable, items, Photos.nextCursor(items, route.limit)))
            }
            is Photos.Route.Thumb -> {
                if (none) return reply(out, Photos.status("no_access"), PhoneApi.error("no_access"))
                val jpg = backend.photoThumbnail(route.id)
                    ?: return reply(out, Photos.status("gone"), PhoneApi.error("gone"))
                replyHead(out, 200, linkedMapOf("Content-Type" to "image/jpeg", "Content-Length" to jpg.size.toString()))
                out.write(jpg)
                out.flush()
            }
            is Photos.Route.Original -> {
                if (none) return reply(out, Photos.status("no_access"), PhoneApi.error("no_access"))
                val o = backend.photoOriginal(route.id)
                    ?: return reply(out, Photos.status("gone"), PhoneApi.error("gone"))
                val start = Photos.rangeStart(range) ?: 0L
                if (start > 0 && start >= o.size) return reply(out, Photos.status("bad range"), PhoneApi.error("bad range"))
                val stream = try { o.open() } catch (_: Exception) { null }
                    ?: return reply(out, Photos.status("gone"), PhoneApi.error("gone"))
                stream.use { s ->
                    FileTransfer.skipFully(s, start)
                    replyHead(out, if (start > 0) 206 else 200, PhoneApi.photoOriginalHeaders(o.name, o.mime, o.size, start))
                    copy(s, out, o.size - start)
                    out.flush()
                }
                backend.received("🖼 사진 원본 → 맥")
            }
        }
    }

    // ── HTTP 읽기·쓰기 ───────────────────────────────────────────────────

    private fun copy(input: InputStream, out: OutputStream, n: Long) {
        val buf = ByteArray(64 * 1024)
        var left = n
        while (left > 0) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) break
            out.write(buf, 0, r)
            left -= r
        }
    }

    private fun replyHead(out: OutputStream, code: Int, headers: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $code OK\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    /** 본문을 n 바이트까지 읽는다. 연결이 먼저 끝나면 받은 만큼만 */
    private fun readBody(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = input.read(buf, read, n - read)
            if (r < 0) break
            read += r
        }
        return if (read == n) buf else buf.copyOf(read)
    }

    /** 요청줄 + 헤더만 읽는다(바디는 남겨둔다). 헤더 키는 소문자로 정규화. */
    private fun readHeaders(input: InputStream): Pair<String, Map<String, String>>? {
        val sb = StringBuilder()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (sb.length > MAX_HEADER_BYTES) return null
        }
        val lines = sb.toString().split("\r\n")
        val headers = lines.drop(1).mapNotNull { l ->
            val i = l.indexOf(':')
            if (i <= 0) null else l.substring(0, i).trim().lowercase() to l.substring(i + 1).trim()
        }.toMap()
        return lines[0] to headers
    }

    private fun reply(out: OutputStream, code: Int, json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code OK\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }
}
