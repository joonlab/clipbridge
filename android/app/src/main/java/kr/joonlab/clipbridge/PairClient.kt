package kr.joonlab.clipbridge

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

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
        val body = JSONObject().put("code", info.code).put("name", Build.MODEL ?: "phone").toString()
        return try {
            val c = (URL("http://${info.host}:${info.port}/pair").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 6000; readTimeout = 6000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                info.token?.let { setRequestProperty(Config.TOKEN_HEADER, it) }
            }
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            c.disconnect()
            val j = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            if (code == 200 && j.optBoolean("ok")) {
                val token = info.token ?: j.optString("token")
                if (!PairUri.validToken(token)) return Result.Fail("맥이 준 토큰이 올바르지 않아요.", "bad token in reply")
                Config.savePairing(ctx, info.host, info.port, token)
                Result.Ok
            } else {
                val err = j.optString("error").ifEmpty { "HTTP $code" }
                Result.Fail(PairUri.reason(err), err)
            }
        } catch (e: Exception) {
            val raw = e.javaClass.simpleName + (e.message?.let { " — $it" } ?: "")
            Result.Fail(kr.joonlab.clipbridge.ui.Words.netCause(e.javaClass.simpleName).second, raw)
        }
    }
}
