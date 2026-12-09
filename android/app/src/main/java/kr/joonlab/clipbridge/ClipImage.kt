package kr.joonlab.clipbridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.core.content.FileProvider
import kr.joonlab.clipbridge.wire.MacApi
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 클립보드 이미지(PNG) 주고받기.
 *
 * 맥 → 폰: 받은 PNG 를 앱 안 파일(files/clip-images)로 두고, FileProvider 의 content:// 주소를 클립보드에 넣는다.
 *   붙여 넣는 앱은 클립보드를 통해 그 주소를 읽을 권한을 잠깐 받는다. 파일은 마지막 3장만 남긴다.
 * 폰 → 맥: 클립보드 첫 항목이 이미지 주소면 읽어서 PNG 로 맞춘다(JPEG 등은 다시 인코딩).
 *   크기 상한은 MacApi.MAX_CLIP_IMAGE_BYTES(맥과 같은 값). 넘으면 가로세로를 반씩 줄여 본다.
 */
object ClipImage {
    private const val TAG = "ClipBridge"
    private const val KEEP = 3
    /** 원본을 읽을 때의 상한. PNG 로 바꾸기 전 파일이 이보다 크면 읽지 않는다 */
    private const val MAX_SOURCE_BYTES = 40 * 1024 * 1024

    fun authority(ctx: Context) = ctx.packageName + ".files"

    /** 맥에서 온 PNG 를 폰 클립보드에 넣는다. 백그라운드에서도 된다(쓰기는 포커스 제약이 없다) */
    fun put(ctx: Context, png: ByteArray): Boolean = try {
        val dir = File(ctx.filesDir, "clip-images").apply { mkdirs() }
        val f = File(dir, "clip-${System.currentTimeMillis()}.png")
        f.writeBytes(png)
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(KEEP)?.forEach { it.delete() }
        val uri = FileProvider.getUriForFile(ctx, authority(ctx), f)
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newUri(ctx.contentResolver, "ClipBridge 이미지", uri))
        Log.i(TAG, "클립보드 이미지 ${png.size / 1024}KB")
        true
    } catch (e: Exception) {
        Log.e(TAG, "클립보드 이미지 실패", e)
        false
    }

    sealed interface Read {
        data class Png(val bytes: ByteArray) : Read
        data object NotImage : Read
        data class Failed(val why: String) : Read
    }

    /** 클립보드 항목이 이미지면 PNG 바이트. 포커스를 가진 화면(ShareActivity)에서 부른다 */
    fun read(ctx: Context, clip: ClipData?): Read {
        val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return Read.NotImage
        val uri = item.uri ?: return Read.NotImage
        val type = ctx.contentResolver.getType(uri) ?: clip.description.getMimeType(0) ?: ""
        if (!type.startsWith("image/")) return Read.NotImage
        return try {
            val raw = ctx.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_SOURCE_BYTES) return Read.Failed("too big")
                }
                out.toByteArray()
            } ?: return Read.Failed("open failed")
            if (MacApi.isPng(raw) && raw.size <= MacApi.MAX_CLIP_IMAGE_BYTES) return Read.Png(raw)
            toPng(raw)?.let { Read.Png(it) } ?: Read.Failed("too big")
        } catch (e: SecurityException) {
            Read.Failed("denied")
        } catch (e: Exception) {
            Read.Failed(e.javaClass.simpleName)
        }
    }

    /** 다른 형식이거나 너무 큰 PNG 를 상한 안의 PNG 로. 네 번 줄여도 크면 null */
    private fun toPng(raw: ByteArray): ByteArray? {
        var bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
        repeat(5) {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            if (out.size() <= MacApi.MAX_CLIP_IMAGE_BYTES) return out.toByteArray()
            if (bmp.width < 64 || bmp.height < 64) return null
            bmp = Bitmap.createScaledBitmap(bmp, bmp.width / 2, bmp.height / 2, true)
        }
        return null
    }
}
