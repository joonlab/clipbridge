package kr.joonlab.clipbridge

import android.content.Context
import android.util.Log
import kr.joonlab.clipbridge.wire.FileTransfer
import kr.joonlab.clipbridge.wire.MacClient
import kr.joonlab.clipbridge.wire.PhoneApi
import java.io.File
import java.io.IOException

/**
 * 맥이 내보낸 파일을 받아 「다운로드」에 넣는다(폰 수신 서버 POST /fetch, cli/file2phone 이 부른다).
 *
 * 받는 중인 바이트는 앱 캐시의 transfer-parts/<id>.part 에 이어 쓴다. 망이 끊겨 맥이 /fetch 를 다시 부르면
 * 그 자리부터 Range 로 이어 받는다. 다 받으면 SHA-256 이 id 와 같은지 본 뒤에만 MediaStore 로 옮긴다.
 */
object PhoneFetch {
    private const val TAG = "ClipBridge"
    private const val PART_MAX_AGE_MS = 24L * 3600 * 1000

    /** (HTTP 상태, 응답 JSON) */
    fun run(ctx: Context, f: PhoneApi.Fetch): Pair<Int, String> {
        val parts = File(ctx.cacheDir, "transfer-parts").apply { mkdirs() }
        prune(parts)
        val part = File(parts, f.id + ".part")
        return try {
            val mac = MacClient(Config.MAC_BASE)
            val d = FileTransfer.download(mac, Config.TOKEN, f.id, f.size, part)
            val (ok, msg) = part.inputStream().use { PhoneInbox.save(ctx, f.name, f.mime, it, f.size) }
            if (!ok) return 500 to PhoneApi.error(msg)
            part.delete()
            Log.i(TAG, "맥에서 파일 받음 ${f.size}바이트 (${d.resumedFrom}바이트부터 이어 받음)")
            200 to PhoneApi.fetchReply(msg, f.size, d.resumedFrom)
        } catch (e: NotPairedException) {
            409 to PhoneApi.error("not paired")
        } catch (e: FileTransfer.Fatal) {
            // 맥이 파일을 내주지 않았거나(404·410) 해시가 틀렸다. 다시 해도 같다
            502 to PhoneApi.error("mac: ${e.message}")
        } catch (e: IOException) {
            // 망이 끊겼다. 받은 만큼은 part 에 남아 다음 /fetch 가 이어 받는다
            504 to PhoneApi.error("mac unreachable (${part.length()}/${f.size})")
        }
    }

    private fun prune(dir: File) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { if (now - it.lastModified() > PART_MAX_AGE_MS) it.delete() }
    }
}
