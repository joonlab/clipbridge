package kr.joonlab.clipbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import kr.joonlab.clipbridge.extras.Battery
import kr.joonlab.clipbridge.extras.BatteryState
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient
import kotlin.concurrent.thread

/**
 * 폰 배터리가 바뀌면 맥(clipd POST /battery)에 알린다. ClipServerService 가 켜고 끈다.
 *
 * ACTION_BATTERY_CHANGED 는 앱이 떠 있는 동안 동적 등록으로만 받을 수 있다(매니페스트 등록 불가).
 * 수신 서버가 포그라운드 서비스로 상주하므로 그 수명에 맞춘다. 보낼지는 Battery.shouldSend 가 정한다.
 */
class BatteryWatch(private val ctx: Context) {

    companion object {
        private const val TAG = "ClipBridge"

        /** 지금 배터리(방송을 기다리지 않고 마지막 sticky 값을 읽는다). 못 읽으면 null */
        fun read(ctx: Context): BatteryState? {
            val i = try {
                ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            } catch (_: Exception) { null } ?: return null
            return fromIntent(i)
        }

        fun fromIntent(i: Intent): BatteryState? {
            val level = Battery.level(
                i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
                i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)) ?: return null
            val temp = if (i.hasExtra(BatteryManager.EXTRA_TEMPERATURE))
                i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) else null
            return BatteryState(
                level = level,
                charging = Battery.charging(i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)),
                plugged = Battery.plugged(i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)),
                tempC = Battery.tempC(temp))
        }
    }

    private val lock = Any()
    private var last: BatteryState? = null
    private var lastAt = 0L
    private var lastFailAt = 0L
    @Volatile private var sending = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            fromIntent(i)?.let { maybeSend(it) }
        }
    }

    fun start() {
        try {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            // 시스템 방송이라 다른 앱이 보낼 수 없다. Android 13+ 는 플래그를 적어야 해서 NOT_EXPORTED 로 둔다
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(receiver, filter)
            }
        } catch (e: Exception) {
            Log.w(TAG, "배터리 방송 등록 실패: ${e.message}")
        }
    }

    fun stop() {
        try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
    }

    private fun maybeSend(now: BatteryState) {
        val t = System.currentTimeMillis()
        synchronized(lock) {
            if (sending || !Config.paired) return
            if (!Battery.shouldSend(last, lastAt, now, t, lastFailAt)) return
            sending = true
        }
        thread(name = "battery-report") {
            try {
                // 예전 clipd(404)도 «닿았다»로 본다. 못 닿은 것만 잠시 쉬었다 다시 보낸다
                MacClient(Config.MAC_BASE).send(MacApi.batteryPost(Config.TOKEN, now), 4000, 4000)
                synchronized(lock) { last = now; lastAt = t; lastFailAt = 0L }
            } catch (e: Exception) {
                synchronized(lock) { lastFailAt = t }
                Log.i(TAG, "배터리 보고 실패: ${e.message}")
            } finally {
                sending = false
            }
        }
    }
}
