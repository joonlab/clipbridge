package kr.joonlab.clipbridge

import android.content.Context

/** 페어링 전에 맥으로 보내려 하면 나는 예외. 화면 문구는 Words.netCause 가 고른다. */
class NotPairedException : IllegalStateException("not paired")

/**
 * 맥(clipd) 주소와 기기 토큰. APK 에는 넣지 않고 «맥과 페어링»으로 받는다(PairStore, Keystore 로 암호화).
 * 앱 프로세스가 뜰 때 ClipBridgeApp 이 load() 를 부른다.
 */
object Config {
    const val TOKEN_HEADER = kr.joonlab.clipbridge.wire.MacApi.TOKEN_HEADER

    @Volatile private var pair: PairStore.Paired? = null

    fun load(ctx: Context) { pair = PairStore(ctx).load() }

    /** 페어링을 마쳤을 때 저장하고 바로 쓰게 한다. */
    fun savePairing(ctx: Context, host: String, port: Int, token: String) {
        pair = PairStore(ctx).save(host, port, token)
    }

    fun forget(ctx: Context) {
        PairStore(ctx).clear()
        pair = null
    }

    val paired: Boolean get() = pair != null
    val pairedAt: Long get() = pair?.at ?: 0L

    /** 맥의 Tailscale 주소. 페어링 전이면 빈 값 */
    val MAC_HOST: String get() = pair?.host ?: ""
    val MAC_PORT: Int get() = pair?.port ?: PairUri.DEFAULT_PORT
    /** 페어링 전에 부르면 NotPairedException — 엉뚱한 주소로 보내지 않는다. */
    val MAC_BASE: String get() = pair?.let { "http://${it.host}:${it.port}" } ?: throw NotPairedException()

    /** 이 기기의 토큰. 맥으로 보낼 때 헤더에 싣고, 맥에서 오는 요청(수신 서버)도 이 값으로 확인한다. 페어링 전이면 빈 값 */
    val TOKEN: String get() = pair?.token ?: ""
}
