package kr.joonlab.clipbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import kr.joonlab.clipbridge.extras.Photos
import kr.joonlab.clipbridge.extras.Ring
import kr.joonlab.clipbridge.wire.FileTransfer
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.PhoneApi
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 맥(clipd)이 보내는 텍스트를 받아 폰 클립보드에 넣는 상주 서버.
 *
 * 왜 서비스인가: adb 는 절전에 자주 끊긴다(연동랩 README). 상시 동작은 앱으로 둔다.
 * 왜 포그라운드인가: 백그라운드 서비스는 Android 가 금방 죽인다.
 *
 * 왜 이게 되는가: Android 10+ 의 "포커스 있는 앱만" 제약은 읽기(OP_READ_CLIPBOARD)에만
 * 걸린다. 쓰기는 포커스를 요구하지 않는다 — 2026-09-21 실측(콜드 백그라운드에서 성공).
 */
class ClipServerService : Service() {

    companion object {
        const val PORT = 8788
        private const val TAG = "ClipBridge"
        private const val CHANNEL = "clipbridge-server"
        private const val NOTI_ID = 1001
        private const val MAX_BYTES = 256 * 1024
        private const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024   // 2GB
        /** Tailscale 주소가 없을 때 다시 보는 간격. 망 변화 콜백이 오면 그 전에 깬다. */
        private const val RETRY_MS = 15_000L
        private const val RETRY_SHORT_MS = 5_000L

        /** 페어링으로 받은 기기 토큰(Keystore 로 암호화해 저장). 페어링 전이면 빈 값이라 모든 요청을 거절한다. */
        val TOKEN: String get() = Config.TOKEN

        @Volatile var running = false
            private set
        @Volatile var boundTo: String = "-"
            private set
        @Volatile var lastReceived: String = "아직 없음"
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, ClipServerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, ClipServerService::class.java))
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var stopping = false
    private val wake = Object()
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var lock: WifiManager.WifiLock? = null
    private var battery: BatteryWatch? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
        // 예전 버전이 쓰던 알림 채널을 치운다(없으면 아무 일 없음)
        try { getSystemService(NotificationManager::class.java).deleteNotificationChannel("clipbridge-parking") } catch (_: Exception) {}
        // Wi-Fi 를 절전으로 재우지 않게 — 안 그러면 화면 끄고 몇 분 뒤 안 닿는다
        try {
            val wm = getSystemService(WifiManager::class.java)
            lock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "clipbridge")
                .apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) {
            Log.w(TAG, "wifi lock 실패: ${e.message}")
        }
        registerNetworkCallback()
        battery = BatteryWatch(applicationContext).also { it.start() }
        thread(name = "clip-server") { serve() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 폰 찾기 알림의 «끄기»·알림 지우기(Ringer.notification)
        if (intent?.action == Ringer.ACTION_STOP) Ringer.stop(Ring.StopReason.USER)
        return START_STICKY
    }

    override fun onDestroy() {
        stopping = true
        running = false
        battery?.stop()
        try { Ringer.stop(Ring.StopReason.USER) } catch (_: Exception) {}
        netCallback?.let { cb ->
            try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        try { server?.close() } catch (_: Exception) {}
        wakeUp()
        try { lock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    // ── 서버 ────────────────────────────────────────────────────────────────

    /**
     * Tailscale(100.64/10) 주소. 없으면 null — 이때는 열지 않고 기다린다.
     * 예전에는 없을 때 모든 인터페이스(0.0.0.0)로 열었다. 그러면 공용 Wi-Fi 의 다른 기기에도
     * 포트가 보여 토큰 하나에만 기대게 된다. 그래서 폴백을 없앴다(BindAddress 참고).
     */
    private fun tailscaleAddress(): InetAddress? = try {
        val all = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
        val pick = BindAddress.pick(all.mapNotNull { it.hostAddress })
        all.firstOrNull { it.hostAddress == pick }
    } catch (e: Exception) { null }

    private fun serve() {
        while (!stopping) {
            val addr = tailscaleAddress()
            if (addr == null) {
                // Tailscale 이 아직 안 올라왔다. 망 변화 콜백이 깨우거나, 주기 재시도로 다시 본다.
                if (running || boundTo != "-") { running = false; boundTo = "-"; notifyState() }
                Log.i(TAG, "Tailscale 주소 없음 — 생길 때까지 기다림")
                waitForNetwork(RETRY_MS)
                continue
            }
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(addr, PORT))
                server = s
                running = true
                boundTo = "${addr.hostAddress}:$PORT"
                Log.i(TAG, "수신 서버 시작 — $boundTo")
                notifyState()
                while (!stopping) handle(s.accept())
            } catch (e: Exception) {
                running = false
                if (stopping) return
                Log.w(TAG, "서버 중단: ${e.message}")
                notifyState()
                // 망이 바뀌었거나 주소가 사라진 경우 — 잠깐 쉬고 다시
                waitForNetwork(RETRY_SHORT_MS)
            }
        }
    }

    private fun waitForNetwork(ms: Long) {
        synchronized(wake) { try { wake.wait(ms) } catch (_: InterruptedException) {} }
    }

    private fun wakeUp() {
        synchronized(wake) { wake.notifyAll() }
    }

    /**
     * 망이 바뀌면 불린다. 아직 못 열었으면 기다리던 루프를 깨우고,
     * 열려 있는데 Tailscale 주소가 사라지거나 바뀌었으면 소켓을 닫아 새 주소로 다시 열게 한다.
     */
    private fun onNetworkChanged() {
        val now = tailscaleAddress()
        val s = server
        val bound = s?.takeIf { !it.isClosed }?.inetAddress
        if (bound != null && bound != now) {
            Log.i(TAG, "Tailscale 주소 변화 — 다시 연다")
            try { s.close() } catch (_: Exception) {}
        }
        wakeUp()
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            // Tailscale 은 VPN 망이다. 기본 요청은 VPN 을 빼므로 NOT_VPN 조건을 지운다.
            val req = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onNetworkChanged()
                override fun onLost(network: Network) = onNetworkChanged()
                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = onNetworkChanged()
            }
            cm.registerNetworkCallback(req, cb)
            netCallback = cb
        } catch (e: Exception) {
            // 콜백이 없어도 주기 재시도로 이어진다
            Log.w(TAG, "망 변화 콜백 등록 실패: ${e.message}")
        }
    }

    private fun handle(sock: Socket) {
        thread {
            sock.use { s ->
                try {
                    s.soTimeout = 10000
                    val input = BufferedInputStream(s.getInputStream())
                    val head = readHeaders(input) ?: return@use
                    val (line, headers) = head
                    val parts = line.split(" ")
                    val method = parts.getOrNull(0) ?: ""
                    val path = parts.getOrNull(1) ?: ""

                    val out = s.getOutputStream()

                    val given = headers["x-clipbridge-token"] ?: ""
                    val authorized = TOKEN.isNotEmpty() && java.security.MessageDigest.isEqual(
                        given.toByteArray(), TOKEN.toByteArray())

                    if (method == "GET" && path == "/health") {
                        // 토큰 없이는 «살아 있다»만 알려 준다. 기기 모델·바인딩 주소·권한 상태는
                        // tailnet 안 다른 기기가 알 필요가 없는 정보라 토큰이 맞을 때만 준다.
                        if (!authorized) {
                            reply(out, 200, """{"ok":true}""")
                            return@use
                        }
                        reply(out, 200, PhoneApi.health(
                            device = Build.MODEL ?: "",
                            bound = boundTo,
                            canOpenDirectly = OpenLink.canLaunchDirectly(applicationContext),
                            canSendSms = SmsSender.canSend(applicationContext),
                            canReadSms = SmsReader.canRead(applicationContext)))
                        return@use
                    }
                    if (!authorized) {
                        Log.w(TAG, "토큰 불일치 — ${s.inetAddress?.hostAddress}")
                        reply(out, 403, PhoneApi.error("forbidden"))
                        return@use
                    }
                    if (method == "GET" && path == "/battery") {
                        val b = BatteryWatch.read(applicationContext)
                        if (b == null) reply(out, 500, PhoneApi.error("battery unavailable"))
                        else reply(out, 200, PhoneApi.battery(b))
                        return@use
                    }
                    if (method == "GET" && path == "/ring") {
                        val (ringing, left) = Ringer.status()
                        reply(out, 200, PhoneApi.ringReply(ringing, left))
                        return@use
                    }
                    if (method == "GET" && path == "/media") {
                        val (access, sessions) = MediaRemote.list(applicationContext)
                        reply(out, 200, PhoneApi.mediaList(access, sessions))
                        return@use
                    }
                    if (method == "GET" && path.startsWith("/sms")) {
                        val sq = PhoneApi.parseSmsQuery(path)
                        val rows = SmsReader.query(applicationContext, sq.limit, sq.q, sq.with)
                        reply(out, 200, PhoneApi.smsList(SmsReader.canRead(applicationContext), rows))
                        return@use
                    }
                    // 사진 둘러보기(cli/phone-photos). 앨범·쪽·썸네일·원본
                    if (method == "GET" && path.startsWith("/photos")) {
                        servePhotos(out, path, headers["range"])
                        return@use
                    }
                    // 지금 폰에 떠 있는 통화(cli/phone-call status)
                    if (method == "GET" && path == "/call") {
                        reply(out, 200, PhoneApi.callList(CallWatch.hasListener(), CallWatch.current()))
                        return@use
                    }
                    if (method != "POST") {
                        reply(out, 404, PhoneApi.error("not found"))
                        return@use
                    }

                    val len = headers["content-length"]?.toLongOrNull() ?: 0L

                    when (path) {
                        // 파일은 통째로 메모리에 올리지 않는다 — 소켓에서 바로 흘려 쓴다
                        "/file" -> {
                            if (len <= 0 || len > MAX_FILE_BYTES) {
                                reply(out, 413, PhoneApi.error("bad length"))
                                return@use
                            }
                            val name = PhoneApi.decodeFileName(headers["x-filename"])
                            val mime = headers["x-mime"] ?: "application/octet-stream"
                            val (ok, msg) = PhoneInbox.save(
                                applicationContext, name, mime, input, len)
                            if (ok) {
                                lastReceived = "📎 $msg"
                                notifyState()
                            }
                            reply(out, if (ok) 200 else 500, PhoneApi.fileReply(ok, msg))
                        }

                        "/open", "/clip" -> {
                            if (len <= 0 || len > MAX_BYTES) {
                                reply(out, 413, PhoneApi.error("bad length"))
                                return@use
                            }
                            val buf = ByteArray(len.toInt())
                            var read = 0
                            while (read < len) {
                                val n = input.read(buf, read, len.toInt() - read)
                                if (n < 0) break
                                read += n
                            }
                            val text = String(buf, 0, read, Charsets.UTF_8)

                            if (path == "/open") {
                                val (direct, msg) = OpenLink.open(applicationContext, text)
                                lastReceived = "🔗 ${text.take(34)}"
                                notifyState()
                                reply(out, 200, PhoneApi.openReply(direct, msg))
                            } else {
                                val ok = ClipReceiver.setClipboard(applicationContext, text)
                                if (ok) {
                                    lastReceived = text.take(40).replace("\n", "⏎")
                                    notifyState()
                                }
                                reply(out, if (ok) 200 else 500, PhoneApi.clipReply(ok, text.length))
                            }
                        }

                        // 맥 클립보드의 이미지(PNG). FileProvider 주소로 폰 클립보드에 넣는다
                        "/clip-image" -> {
                            if (len <= 0 || len > MacApi.MAX_CLIP_IMAGE_BYTES) {
                                reply(out, 413, PhoneApi.error("bad length"))
                                return@use
                            }
                            val png = readBody(input, len.toInt())
                            if (png.size.toLong() != len) {
                                reply(out, 400, PhoneApi.error("incomplete"))
                                return@use
                            }
                            if (!MacApi.isPng(png)) {
                                reply(out, 415, PhoneApi.error("not png"))
                                return@use
                            }
                            val ok = ClipImage.put(applicationContext, png)
                            if (ok) {
                                lastReceived = "🖼 이미지 ${png.size / 1024}KB"
                                notifyState()
                            }
                            reply(out, if (ok) 200 else 500,
                                if (ok) PhoneApi.clipImageReply(png.size) else PhoneApi.error("clipboard failed"))
                        }

                        // 맥이 내보낸 파일을 받아 간다(cli/file2phone). 끊기면 맥이 다시 부르고, 받은 자리부터 이어 받는다
                        "/fetch" -> {
                            if (len <= 0 || len > MAX_BYTES) {
                                reply(out, 413, PhoneApi.error("bad length"))
                                return@use
                            }
                            val f = PhoneApi.parseFetch(String(readBody(input, len.toInt()), Charsets.UTF_8))
                            if (f == null) {
                                reply(out, 400, PhoneApi.error("bad request"))
                                return@use
                            }
                            // 오래 걸릴 수 있다. 응답은 다 받은 뒤에 간다(맥 CLI 가 기다린다)
                            val (status, json) = PhoneFetch.run(applicationContext, f)
                            if (status == 200) {
                                lastReceived = "📎 ${f.name}"
                                notifyState()
                            }
                            reply(out, status, json)
                        }

                        // 맥 알림에서 한 답장·버튼·닫기(clipd 가 alerter 결과를 읽고 보낸다)
                        "/notify/reply", "/notify/action", "/notify/dismiss" -> {
                            if (len <= 0 || len > MAX_BYTES) {
                                reply(out, 413, PhoneApi.error("bad length"))
                                return@use
                            }
                            val buf = ByteArray(len.toInt())
                            var read = 0
                            while (read < len) {
                                val n = input.read(buf, read, len.toInt() - read)
                                if (n < 0) break
                                read += n
                            }
                            val cmd = PhoneApi.parseNotifyCommand(path, String(buf, 0, read, Charsets.UTF_8))
                            val failure = if (cmd == null) "bad request" else NotifyMirror.execute(cmd)
                            // 답장 글은 기록하지 않는다
                            if (failure == null) Log.i(TAG, "맥 알림 명령 ${path.substringAfterLast('/')}")
                            reply(out, PhoneApi.notifyCommandStatus(failure), PhoneApi.notifyCommandReply(failure))
                        }

                        // 재생·일시정지·다음·이전(cli/phone-media). 알림 접근이 있어야 된다
                        "/media" -> {
                            if (len <= 0 || len > MAX_BYTES) {
                                reply(out, 413, PhoneApi.error("bad length"))
                                return@use
                            }
                            val cmd = PhoneApi.parseMediaCommand(String(readBody(input, len.toInt()), Charsets.UTF_8))
                            if (cmd == null) {
                                reply(out, 400, PhoneApi.error("bad request"))
                                return@use
                            }
                            when (val r = MediaRemote.command(applicationContext, cmd.action, cmd.pkg)) {
                                is MediaRemote.Result.Ok -> reply(out, 200, PhoneApi.mediaReply(r.pkg, r.action))
                                is MediaRemote.Result.Fail -> reply(out, PhoneApi.mediaStatus(r.why.code), PhoneApi.error(r.why.code))
                            }
                        }

                        // 폰 찾기(cli/phone-ring). 알람 볼륨 최대·손전등 깜빡임, 최대 120초
                        "/ring" -> {
                            if (len <= 0 || len > MAX_BYTES) {
                                reply(out, 413, PhoneApi.error("bad length"))
                                return@use
                            }
                            val cmd = PhoneApi.parseRing(String(readBody(input, len.toInt()), Charsets.UTF_8))
                            if (cmd == null) {
                                reply(out, 400, PhoneApi.error("bad request"))
                                return@use
                            }
                            if (cmd.start) {
                                val left = Ringer.start(applicationContext, Ring.seconds(cmd.seconds))
                                reply(out, 200, PhoneApi.ringReply(true, left))
                            } else {
                                Ringer.stop(Ring.StopReason.MAC)
                                reply(out, 200, PhoneApi.ringReply(false, 0))
                            }
                        }

                        // 맥 알림의 받기·거절·끊기, 또는 cli/phone-call answer|decline|hangup
                        "/call/action", "/call/dial" -> {
                            if (len <= 0 || len > MAX_BYTES) {
                                reply(out, 413, PhoneApi.error("bad length"))
                                return@use
                            }
                            val body = String(readBody(input, len.toInt()), Charsets.UTF_8)
                            if (path == "/call/action") {
                                val cmd = PhoneApi.parseCallAction(body)
                                val failure = if (cmd == null) "bad request" else CallWatch.fire(cmd.first, cmd.second)
                                if (failure == null) Log.i(TAG, "통화 ${cmd!!.second.wire}")
                                reply(out, PhoneApi.callStatus(failure), PhoneApi.callReply(failure))
                            } else {
                                val number = PhoneApi.parseDial(body)
                                if (number == null) {
                                    reply(out, 400, PhoneApi.error("bad number"))
                                    return@use
                                }
                                // 다이얼러에 번호만 채워 연다(ACTION_DIAL). 통화 버튼은 폰에서 누른다
                                val (opened, note) = CallWatch.dial(applicationContext, number)
                                lastReceived = "📞 다이얼러"
                                notifyState()
                                reply(out, 200, PhoneApi.dialReply(opened, note))
                            }
                        }

                        "/sms" -> {
                            if (len <= 0 || len > MAX_BYTES) {
                                reply(out, 413, PhoneApi.error("bad length"))
                                return@use
                            }
                            val buf = ByteArray(len.toInt())
                            var read = 0
                            while (read < len) {
                                val n = input.read(buf, read, len.toInt() - read)
                                if (n < 0) break
                                read += n
                            }
                            val sms = PhoneApi.parseSmsSend(String(buf, 0, read, Charsets.UTF_8))
                            val (ok, msg) = SmsSender.send(applicationContext, sms.to, sms.text)
                            if (ok) {
                                lastReceived = "✉️ ${sms.to}"
                                notifyState()
                            }
                            reply(out, if (ok) 200 else 500, PhoneApi.smsSendReply(ok, msg))
                        }

                        else -> reply(out, 404, PhoneApi.error("not found"))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "요청 처리 실패: ${e.message}")
                }
            }
        }
    }

    /** GET /photos… 를 처리한다. 규칙은 extras/Photos.kt, 조회는 PhotoLibrary */
    private fun servePhotos(out: OutputStream, path: String, range: String?) {
        val route = Photos.route(path)
        if (route == null) {
            reply(out, 400, PhoneApi.error("bad request"))
            return
        }
        val ctx = applicationContext
        val access = PhotoLibrary.access(ctx)
        val none = access == Photos.Access.NONE
        when (route) {
            is Photos.Route.Albums ->
                reply(out, 200, PhoneApi.photoAlbums(access, if (none) emptyList() else PhotoLibrary.albums(ctx)))
            is Photos.Route.Page -> {
                val items = if (none) emptyList() else PhotoLibrary.page(ctx, route.album, route.cursor, route.limit)
                reply(out, 200, PhoneApi.photoPage(access, items, Photos.nextCursor(items, route.limit)))
            }
            is Photos.Route.Thumb -> {
                if (none) return reply(out, Photos.status("no_access"), PhoneApi.error("no_access"))
                val jpg = PhotoLibrary.thumbnail(ctx, route.id)
                    ?: return reply(out, Photos.status("gone"), PhoneApi.error("gone"))
                replyHead(out, 200, linkedMapOf("Content-Type" to "image/jpeg", "Content-Length" to jpg.size.toString()))
                out.write(jpg)
                out.flush()
            }
            is Photos.Route.Original -> {
                if (none) return reply(out, Photos.status("no_access"), PhoneApi.error("no_access"))
                val o = PhotoLibrary.original(ctx, route.id)
                    ?: return reply(out, Photos.status("gone"), PhoneApi.error("gone"))
                val start = Photos.rangeStart(range) ?: 0L
                if (start > 0 && start >= o.size) return reply(out, Photos.status("bad range"), PhoneApi.error("bad range"))
                val stream = try { o.open() } catch (_: Exception) { null }
                    ?: return reply(out, Photos.status("gone"), PhoneApi.error("gone"))
                stream.use { s ->
                    FileTransfer.skipFully(s, start)
                    replyHead(out, if (start > 0) 206 else 200, PhoneApi.photoOriginalHeaders(o.name, o.mime, o.size, start))
                    val buf = ByteArray(64 * 1024)
                    var left = o.size - start
                    while (left > 0) {
                        val n = s.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) break
                        out.write(buf, 0, n)
                        left -= n
                    }
                    out.flush()
                }
                lastReceived = "🖼 사진 원본 → 맥"
                notifyState()
            }
        }
    }

    private fun replyHead(out: OutputStream, code: Int, headers: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $code OK\r\n")
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    /** 본문을 n 바이트까지 읽는다. 연결이 먼저 끝나면 받은 만큼만 */
    private fun readBody(input: BufferedInputStream, n: Int): ByteArray {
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
    private fun readHeaders(input: BufferedInputStream): Pair<String, Map<String, String>>? {
        val sb = StringBuilder()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            last4 = (last4 shl 8) or b
            if (last4 and 0xFFFFFFFF.toInt() == 0x0D0A0D0A) break
            if (sb.length > 8192) return null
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

    // ── 알림 ────────────────────────────────────────────────────────────────

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "맥 클립보드 수신", NotificationManager.IMPORTANCE_MIN)
                    .apply { setShowBadge(false) })
        }
        val noti = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTI_ID, noti, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTI_ID, noti)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(if (running) "맥에서 받는 중" else "맥 연결을 기다리는 중")
            .setContentText(if (running) "마지막: $lastReceived" else "Tailscale 이 켜지면 저절로 이어져요")
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    private fun notifyState() {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTI_ID, buildNotification())
        } catch (_: Exception) {}
    }
}
