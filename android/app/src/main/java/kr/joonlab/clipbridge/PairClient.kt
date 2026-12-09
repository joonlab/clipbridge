package kr.joonlab.clipbridge

import android.content.Context
import android.os.Build
import kr.joonlab.clipbridge.wire.MacApi
import kr.joonlab.clipbridge.wire.MacClient

/**
 * 맥 clipd 에 페어링을 확정하는 요청을 한 번 보낸다(POST /pair).
 * QR 로 받은 토큰은 헤더에 싣고, 코드만 입력한 경우에는 맥이 응답으로 토큰을 준다.
 * 성공하면 Keystore 로 암호화해 저장한다. 블로킹이므로 IO 스레드에서 부른다.
 */
object PairClient {
    sealed interface Result {
        data object Ok : Result
        data class Fail(val message: String, val raw: String) : Result
    }

    fun confirm(ctx: Context, info: PairInfo): Result {
        // QR 로 받은 토큰은 헤더(X-ClipBridge-Token)에 싣는다. 주소에 쿼리를 붙이지 않는다.
        val req = MacApi.pairPost(info.token, info.code, Build.MODEL ?: "phone")
        return try {
            val r = MacClient("http://${info.host}:${info.port}").send(req, 6000, 6000)
            val j = MacApi.parsePair(r.body)
            if (r.status == 200 && j.ok) {
                val token = info.token ?: j.token ?: ""
                if (!PairUri.validToken(token)) return Result.Fail("맥이 준 토큰이 올바르지 않아요.", "bad token in reply")
                Config.savePairing(ctx, info.host, info.port, token)
                Result.Ok
            } else {
                val err = j.error?.ifEmpty { null } ?: "HTTP ${r.status}"
                Result.Fail(PairUri.reason(err), err)
            }
        } catch (e: Exception) {
            val raw = e.javaClass.simpleName + (e.message?.let { " — $it" } ?: "")
            Result.Fail(kr.joonlab.clipbridge.ui.Words.netCause(e.javaClass.simpleName).second, raw)
        }
    }
}
