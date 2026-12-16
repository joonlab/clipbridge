package kr.joonlab.clipbridge

import android.app.KeyguardManager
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
import kr.joonlab.clipbridge.core.MediaOutcome
import kr.joonlab.clipbridge.core.PhoneBackend
import kr.joonlab.clipbridge.core.PhoneHttpCore
import kr.joonlab.clipbridge.core.PhotoOriginal
import kr.joonlab.clipbridge.extras.Calls
import kr.joonlab.clipbridge.extras.Media
import kr.joonlab.clipbridge.extras.Photos
import kr.joonlab.clipbridge.extras.Ring
import kr.joonlab.clipbridge.wire.PhoneApi
import java.io.File
import java.io.InputStream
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
        // 서비스만 다시 뜬 경우에도 울리다 끝나지 못한 벨의 알람 볼륨을 되돌린다(울리는 중이면 아무것도 안 함)
        Ringer.recover(this)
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

    /**
     * HTTP 처리는 PhoneHttpCore(순수 Kotlin)가 하고, Android 가 있어야 되는 일은 여기서 준다.
     * JVM 테스트는 같은 PhoneHttpCore 에 가짜 PhoneBackend 를 준다(PhoneHttpCoreTest·PhoneCoreE2ETest).
     */
    private val core: PhoneHttpCore by lazy { PhoneHttpCore(AndroidBackend(applicationContext)) { TOKEN } }

    private fun handle(sock: Socket) = core.accept(sock)

    private inner class AndroidBackend(private val ctx: Context) : PhoneBackend {
        override fun deviceModel() = Build.MODEL ?: ""
        override fun boundTo() = Companion.boundTo
        override fun canOpenDirectly() = OpenLink.canLaunchDirectly(ctx)
        override fun canSendSms() = SmsSender.canSend(ctx)
        override fun canReadSms() = SmsReader.canRead(ctx)
        override fun canCall() = CallWatch.canCall(ctx)

        override fun setClipboard(text: String) = ClipReceiver.setClipboard(ctx, text)
        override fun setClipboardImage(png: ByteArray) = ClipImage.put(ctx, png)
        override fun openLink(text: String) = OpenLink.open(ctx, text)

        override fun saveDownload(name: String, mime: String, input: InputStream, expected: Long) =
            PhoneInbox.save(ctx, name, mime, input, expected)
        override fun partsDir() = File(ctx.cacheDir, "transfer-parts")
        override fun macBase() = Config.MAC_BASE

        override fun notifyCommand(cmd: PhoneApi.NotifyCommand) = NotifyMirror.execute(cmd)
        override fun phoneLocked() =
            try { ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true } catch (_: Exception) { false }
        override fun callListener() = CallWatch.hasListener()
        override fun currentCalls() = CallWatch.current()
        override fun callAction(key: String, action: Calls.Action) = CallWatch.fire(key, action)
        override fun dial(number: String) = CallWatch.dial(ctx, number)

        override fun battery() = BatteryWatch.read(ctx)
        override fun ringStatus() = Ringer.status()
        override fun ringStart(seconds: Int) = Ringer.start(ctx, seconds)
        override fun ringStop() { Ringer.stop(Ring.StopReason.MAC) }
        override fun mediaList() = MediaRemote.list(ctx)
        override fun mediaCommand(action: Media.Action, pkg: String?): MediaOutcome =
            when (val r = MediaRemote.command(ctx, action, pkg)) {
                is MediaRemote.Result.Ok -> MediaOutcome.Ok(r.pkg, r.action)
                is MediaRemote.Result.Fail -> MediaOutcome.Fail(r.why.code)
            }
        override fun smsQuery(limit: Int, q: String?, with: String?) = SmsReader.query(ctx, limit, q, with)
        override fun smsSend(to: String, text: String) = SmsSender.send(ctx, to, text)
        override fun photoAccess() = PhotoLibrary.access(ctx)
        override fun photoReadable() = PhotoLibrary.readable(ctx)
        override fun photoAlbums(kinds: Set<Photos.Kind>) = PhotoLibrary.albums(ctx, kinds)
        override fun photoPage(album: String, cursor: Photos.Cursor?, limit: Int, kinds: Set<Photos.Kind>) =
            PhotoLibrary.page(ctx, album, cursor, limit, kinds)
        override fun photoThumbnail(id: String) = PhotoLibrary.thumbnail(ctx, id)
        override fun photoOriginal(id: String) =
            PhotoLibrary.original(ctx, id)?.let { PhotoOriginal(it.name, it.mime, it.size, it.open) }

        override fun received(summary: String) {
            lastReceived = summary
            notifyState()
        }
        override fun info(msg: String) { Log.i(TAG, msg) }
        override fun warn(msg: String) { Log.w(TAG, msg) }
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
