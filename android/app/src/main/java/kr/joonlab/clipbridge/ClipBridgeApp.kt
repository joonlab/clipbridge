package kr.joonlab.clipbridge

import android.app.Application

/** 어느 화면·서비스·리시버가 먼저 뜨든 그 전에 페어링 정보를 읽어 둔다. */
class ClipBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Config.load(this)
    }
}
