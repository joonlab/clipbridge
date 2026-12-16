package kr.joonlab.clipbridge

import android.app.Application

/** 어느 화면·서비스·리시버가 먼저 뜨든 그 전에 페어링 정보를 읽어 둔다. */
class ClipBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Config.load(this)
        // 폰 찾기 벨이 울리던 중 앱이 죽었으면 알람 볼륨을 원래 값으로 되돌린다
        Ringer.recover(this)
    }
}
