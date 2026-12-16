package kr.joonlab.clipbridge.wire

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * MacApi 가 만든 요청을 HttpURLConnection 으로 보낸다. 블로킹이므로 IO 스레드에서 부른다.
 * Android 의존성이 없어서 scripts/e2e.sh 가 JVM 테스트에서 같은 코드로 실제 clipd 와 주고받는다.
 *
 * base 는 "http://<맥 주소>:<포트>". 앱에서는 Config.MAC_BASE 를 넘긴다.
 */
class MacClient(private val base: String) {

    fun send(req: WireRequest, connectMs: Int = 5000, readMs: Int = 5000): WireResponse {
        val c = open(req.method, req.path, req.headers, connectMs, readMs)
        try {
            val body = req.body
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            return read(c)
        } finally {
            c.disconnect()
        }
    }

    /**
     * 큰 본문을 메모리에 다 올리지 않고 흘려 보낸다(POST /file, PUT /files/<id>). length 를 모르면 -1(청크 전송).
     * input 은 닫지 않는다(부르는 쪽이 닫는다).
     */
    fun sendStream(
        method: String,
        path: String,
        headers: Map<String, String>,
        input: InputStream,
        length: Long,
        connectMs: Int = 10_000,
        readMs: Int = 300_000,
    ): WireResponse {
        val c = open(method, path, headers, connectMs, readMs)
        try {
            c.doOutput = true
            if (length >= 0) c.setFixedLengthStreamingMode(length) else c.setChunkedStreamingMode(0)
            c.outputStream.use { out -> input.copyTo(out, 64 * 1024) }
            return read(c)
        } finally {
            c.disconnect()
        }
    }

    /**
     * 본문을 흘려 받는다(GET /files/<id>). 성공(2xx)이면 onBody 에 본문 스트림을 넘기고 그 결과를 돌려준다.
     * 실패면 onBody 를 부르지 않고 오류 본문을 담은 응답을 Failure 로 돌려준다.
     */
    fun <T> receive(
        req: WireRequest,
        connectMs: Int = 10_000,
        readMs: Int = 60_000,
        onBody: (WireResponse, InputStream) -> T,
    ): Received<T> {
        val c = open(req.method, req.path, req.headers, connectMs, readMs)
        try {
            val code = c.responseCode
            if (code !in 200..299) return Received.Failure(read(c))
            val head = WireResponse(code, "", headersOf(c))
            return Received.Ok(c.inputStream.use { onBody(head, it) })
        } finally {
            c.disconnect()
        }
    }

    sealed class Received<out T> {
        data class Ok<T>(val value: T) : Received<T>()
        data class Failure(val response: WireResponse) : Received<Nothing>()
    }

    private fun open(method: String, path: String, headers: Map<String, String>, connectMs: Int, readMs: Int) =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectMs
            readTimeout = readMs
            useCaches = false
            for ((k, v) in headers) setRequestProperty(k, v)
        }

    private fun read(c: HttpURLConnection): WireResponse {
        val code = c.responseCode
        val stream = if (code < 400) c.inputStream else c.errorStream
        val text = if (c.requestMethod == "HEAD") "" else stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        return WireResponse(code, text, headersOf(c))
    }

    private fun headersOf(c: HttpURLConnection): Map<String, String> =
        c.headerFields.filterKeys { it != null }.mapNotNull { (k, v) -> v.lastOrNull()?.let { k.lowercase() to it } }.toMap()
}
