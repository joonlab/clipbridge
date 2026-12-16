package kr.joonlab.clipbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kr.joonlab.clipbridge.extras.Ring
import kr.joonlab.clipbridge.extras.RingSession
import kr.joonlab.clipbridge.extras.RingVolume
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 폰 찾기. 맥(cli/phone-ring)이 시키면 알람 볼륨을 최대로 올려 알람음을 반복 재생하고, 뒤쪽 손전등을 깜빡인다.
 *
 * 끝나는 경우: 맥의 stop, 알림의 «끄기»·알림 지우기, 볼륨 버튼, 최대 시간(기본 30초, 최대 120초).
 * 끝나면 알람 볼륨을 원래 값으로 되돌리고 손전등을 끈다. 수신 서버가 내려갈 때도 끈다.
 * 원래 볼륨은 울리기 전에 SharedPreferences 에 남긴다(extras/RingVolume). 울리는 도중 앱이 죽어도
 * 앱·서비스가 다시 뜰 때 recover 가 되돌린다.
 *
 * 모든 상태 변경은 메인 스레드에서 한다. 수신 서버 스레드는 onMain 으로 넘겨 결과를 기다린다.
 * 구조는 Unison(MIT) Ringer 를 참고했다(NOTICE). 규칙(시간 범위·연장)은 extras/Ring.kt.
 */
object Ringer {
    const val ACTION_STOP = "kr.joonlab.clipbridge.STOP_RING"
    private const val TAG = "ClipBridge"
    private const val CHANNEL = "clipbridge-ring"
    private const val NOTI_ID = 1040

    private val main = Handler(Looper.getMainLooper())
    private val session = RingSession()
    private var app: Context? = null
    private var ringtone: Ringtone? = null
    private var torchId: String? = null
    private var torchOn = false
    private var volumeKeys: MediaSession? = null

    private val flash = object : Runnable {
        override fun run() {
            val id = torchId ?: return
            val cam = app?.getSystemService(CameraManager::class.java) ?: return
            torchOn = !torchOn
            try {
                cam.setTorchMode(id, torchOn)
            } catch (e: Exception) {
                // 카메라를 다른 앱이 쓰는 중이면 손전등 없이 소리만 낸다
                torchId = null
                return
            }
            main.postDelayed(this, Ring.FLASH_MS)
        }
    }

    private val timeout = Runnable { stopOnMain(Ring.StopReason.TIMEOUT) }

    /** 울린다. 이미 울리는 중이면 끝날 시각만 늦춘다. 돌려주는 값은 남은 초 */
    fun start(ctx: Context, seconds: Int): Int = onMain {
        app = ctx.applicationContext
        val now = SystemClock.elapsedRealtime()
        if (session.start(now, seconds)) begin(ctx.applicationContext)
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, session.untilEndMs(now))
        session.remaining(now)
    }

    /**
     * 앱·서비스가 뜰 때 부른다. 울리는 중이 아닌데 저장된 원래 볼륨이 남아 있으면(울리다 앱이 죽음) 되돌린다.
     */
    fun recover(ctx: Context) {
        val app = ctx.applicationContext
        try {
            onMain {
                RingVolume.recover(volumeStore(app), session.ringing) { v -> setAlarmVolume(app, v) }
                    ?.let { Log.i(TAG, "앞서 울리다 끝나지 못한 벨의 알람 볼륨을 되돌렸다") }
            }
        } catch (e: Exception) {
            Log.w(TAG, "알람 볼륨 되돌리기 실패: ${e.message}")
        }
    }

    /** 끈다. 울리고 있었으면 true */
    fun stop(reason: Ring.StopReason): Boolean = onMain { stopOnMain(reason) }

    /** (울리는 중인지, 남은 초) */
    fun status(): Pair<Boolean, Int> = onMain { session.ringing to session.remaining(SystemClock.elapsedRealtime()) }

    private fun begin(ctx: Context) {
        val audio = ctx.getSystemService(AudioManager::class.java)
        // 원래 볼륨을 먼저 디스크에 남기고 올린다. 방해 금지 모드에서 볼륨을 못 바꾸면(SecurityException) 지금 볼륨으로 울린다
        val store = volumeStore(ctx)
        val leftover = try { store.read() != null } catch (_: Exception) { false }
        try {
            RingVolume.beforeRing(store, audio.getStreamVolume(AudioManager.STREAM_ALARM))
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: Exception) {
            Log.w(TAG, "알람 볼륨을 못 바꿨다: ${e.message}")
            try { RingVolume.ringFailed(store, leftover) } catch (_: Exception) {}
        }
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        ringtone = try {
            uri?.let { RingtoneManager.getRingtone(ctx, it) }?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                isLooping = true
                play()
            }
        } catch (e: Exception) {
            Log.w(TAG, "벨소리 재생 실패: ${e.message}")
            null
        }
        // 볼륨 버튼으로 끈다. 울리는 동안만 볼륨 버튼을 이 세션이 받는다
        volumeKeys = try {
            MediaSession(ctx, "ClipBridgeRing").apply {
                setPlaybackToRemote(object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 1, 0) {
                    override fun onAdjustVolume(direction: Int) { stopOnMain(Ring.StopReason.VOLUME_KEY) }
                })
                setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0, 1f).build())
                isActive = true
            }
        } catch (e: Exception) { null }
        torchId = backTorch(ctx)
        torchOn = false
        main.post(flash)
        try {
            ctx.getSystemService(NotificationManager::class.java).notify(NOTI_ID, notification(ctx))
        } catch (_: Exception) {}
        Log.i(TAG, "폰 찾기 벨 시작")
    }

    private fun stopOnMain(reason: Ring.StopReason): Boolean {
        if (!session.stop()) return false
        main.removeCallbacks(timeout)
        main.removeCallbacks(flash)
        try { ringtone?.stop() } catch (_: Exception) {}
        ringtone = null
        volumeKeys?.let { s -> try { s.isActive = false; s.release() } catch (_: Exception) {} }
        volumeKeys = null
        val ctx = app
        if (ctx != null) {
            torchId?.let { id ->
                try { ctx.getSystemService(CameraManager::class.java).setTorchMode(id, false) } catch (_: Exception) {}
            }
            try {
                RingVolume.afterRing(volumeStore(ctx)) { v -> setAlarmVolume(ctx, v) }
            } catch (_: Exception) {}
            try { ctx.getSystemService(NotificationManager::class.java).cancel(NOTI_ID) } catch (_: Exception) {}
        }
        torchId = null
        torchOn = false
        Log.i(TAG, "폰 찾기 벨 끝(${reason.name.lowercase()})")
        return true
    }

    /** 알람 볼륨을 v 로. 성공하면 true(실패하면 저장값을 남겨 다음에 다시 되돌린다) */
    private fun setAlarmVolume(ctx: Context, v: Int): Boolean = try {
        val audio = ctx.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_ALARM, v.coerceIn(0, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)), 0)
        true
    } catch (e: Exception) {
        Log.w(TAG, "알람 볼륨 복원 실패: ${e.message}")
        false
    }

    /** 원래 알람 볼륨을 남기는 곳. 울리다 죽어도 남도록 commit(동기 쓰기)한다 */
    private fun volumeStore(ctx: Context): RingVolume.Store {
        val prefs = ctx.applicationContext.getSharedPreferences(RingVolume.PREFS, Context.MODE_PRIVATE)
        return object : RingVolume.Store {
            override fun read(): Int? = if (prefs.contains(RingVolume.KEY)) prefs.getInt(RingVolume.KEY, -1) else null
            override fun write(volume: Int) { prefs.edit().putInt(RingVolume.KEY, volume).commit() }
            override fun clear() { prefs.edit().remove(RingVolume.KEY).commit() }
        }
    }

    private fun backTorch(ctx: Context): String? = try {
        val cam = ctx.getSystemService(CameraManager::class.java)
        cam.cameraIdList.firstOrNull { id ->
            val c = cam.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
    } catch (_: Exception) { null }

    private fun notification(ctx: Context): Notification {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "폰 찾기", NotificationManager.IMPORTANCE_HIGH))
        val stop = PendingIntent.getService(ctx, 7,
            Intent(ctx, ClipServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("맥에서 폰을 찾는 중")
            .setContentText("눌러서 끄기. 볼륨 버튼을 눌러도 꺼집니다")
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .setContentIntent(stop)
            .setDeleteIntent(stop)
            .addAction(Notification.Action.Builder(null, "끄기", stop).build())
            .build()
    }

    /** 메인 스레드에서 돌리고 결과를 기다린다. 이미 메인이면 바로 돌린다 */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val done = CountDownLatch(1)
        var result: Result<T>? = null
        main.post {
            result = runCatching(block)
            done.countDown()
        }
        if (!done.await(3, TimeUnit.SECONDS)) throw IllegalStateException("메인 스레드 응답 없음")
        return result!!.getOrThrow()
    }
}
