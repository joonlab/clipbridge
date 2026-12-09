package kr.joonlab.clipbridge

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import kr.joonlab.clipbridge.extras.PhotoAlbum
import kr.joonlab.clipbridge.extras.PhotoItem
import kr.joonlab.clipbridge.extras.Photos
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 폰 사진(MediaStore 이미지)을 맥에서 둘러보게 읽는다. 폰 수신 서버 스레드에서 부른다(막히는 호출).
 *
 * 권한: Android 13+ READ_MEDIA_IMAGES, Android 14+ 에서 «선택한 사진만»을 고르면
 * READ_MEDIA_VISUAL_USER_SELECTED 로 고른 사진만 보인다(MediaStore 가 알아서 거른다). Android 12 이하는 READ_EXTERNAL_STORAGE.
 * 권한이 없으면 조회가 SecurityException 을 내거나 빈 결과를 준다. 둘 다 «없음»으로 다룬다.
 *
 * 정렬·커서·앨범 규칙은 extras/Photos.kt 에 있다. 구조는 Unison(MIT) PhotoLibrary 를 참고했다(NOTICE).
 */
object PhotoLibrary {
    private val IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI

    fun access(ctx: Context): Photos.Access {
        fun has(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val api = Build.VERSION.SDK_INT
        return Photos.access(
            api = api,
            images = api >= 33 && has("android.permission.READ_MEDIA_IMAGES"),
            selected = api >= 34 && has("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"),
            legacy = api < 33 && has("android.permission.READ_EXTERNAL_STORAGE"),
        )
    }

    /** 맨 앞은 «모든 사진», 그다음은 최근에 사진이 들어온 앨범 순 */
    fun albums(ctx: Context): List<PhotoAlbum> {
        data class Bucket(val name: String, var count: Int, val cover: String)
        val buckets = LinkedHashMap<String, Bucket>()
        var total = 0
        var cover: String? = null
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.BUCKET_ID,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
        query(ctx, projection, "", emptyArray(), null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0).toString()
                total++
                if (cover == null) cover = id
                if (c.isNull(1)) continue
                val bucket = c.getLong(1).toString()
                buckets.getOrPut(bucket) { Bucket(c.getString(2) ?: "기타", 0, id) }.count++
            }
        }
        return listOf(PhotoAlbum(Photos.ALL, Photos.ALL_NAME, total, cover)) +
            buckets.map { (id, b) -> PhotoAlbum(id, b.name, b.count, b.cover) }
    }

    fun page(ctx: Context, album: String, cursor: Photos.Cursor?, limit: Int): List<PhotoItem> {
        val (selection, args) = Photos.selection(album, cursor)
        val projection = arrayOf(
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.SIZE, MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT, MediaStore.Images.Media.DATE_ADDED,
        )
        val out = ArrayList<PhotoItem>()
        query(ctx, projection, selection, args, limit)?.use { c ->
            // 예전 MediaProvider 는 QUERY_ARG_LIMIT 을 무시할 수 있어 여기서도 자른다
            while (out.size < limit && c.moveToNext()) {
                val id = c.getLong(0)
                val added = c.getLong(7)
                val taken = c.getLong(3).takeIf { it > 0 } ?: (added * 1000)
                out += PhotoItem(id.toString(), c.getString(1) ?: "$id.jpg", c.getString(2) ?: "image/jpeg",
                    taken, c.getLong(4), c.getInt(5), c.getInt(6), added)
            }
        }
        return out
    }

    /** 긴 변 256px JPEG. 없거나 지금 권한으로 보이지 않으면 null */
    fun thumbnail(ctx: Context, id: String): ByteArray? {
        val item = lookup(ctx, id) ?: return null
        return try {
            val bmp = ctx.contentResolver.loadThumbnail(item.uri, Size(Photos.THUMB_PX, Photos.THUMB_PX), null)
            val (w, h) = Photos.fit(bmp.width, bmp.height)
            val scaled = if (w == bmp.width && h == bmp.height) bmp else Bitmap.createScaledBitmap(bmp, w, h, true)
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, Photos.THUMB_QUALITY, out)
                if (scaled !== bmp) scaled.recycle()
                bmp.recycle()
                out.toByteArray()
            }
        } catch (_: Exception) { null }
    }

    class Original(val name: String, val mime: String, val size: Long, val open: () -> InputStream?)

    fun original(ctx: Context, id: String): Original? {
        val item = lookup(ctx, id) ?: return null
        return Original(item.name, item.mime, item.size) { ctx.contentResolver.openInputStream(item.uri) }
    }

    private class Item(val uri: android.net.Uri, val name: String, val size: Long, val mime: String)

    private fun lookup(ctx: Context, id: String): Item? {
        if (!Photos.validId(id)) return null
        val projection = arrayOf(MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.MIME_TYPE)
        return query(ctx, projection, "${MediaStore.Images.Media._ID} = ?", arrayOf(id), 1)?.use { c ->
            if (!c.moveToFirst()) return@use null
            Item(ContentUris.withAppendedId(IMAGES, id.toLong()), c.getString(0) ?: "$id.jpg", c.getLong(1),
                c.getString(2) ?: "image/jpeg")
        }
    }

    private fun query(ctx: Context, projection: Array<String>, selection: String, args: Array<String>, limit: Int?) = try {
        val bundle = Bundle().apply {
            if (selection.isNotEmpty()) {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
            }
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, Photos.SORT)
            if (limit != null) putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
        }
        ctx.contentResolver.query(IMAGES, projection, bundle, null)
    } catch (_: SecurityException) { null } catch (_: IllegalArgumentException) { null }
}
