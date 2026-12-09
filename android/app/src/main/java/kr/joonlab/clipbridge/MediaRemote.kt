package kr.joonlab.clipbridge

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import kr.joonlab.clipbridge.extras.Media
import kr.joonlab.clipbridge.extras.MediaInfo

/**
 * 폰의 활성 미디어 세션을 읽고 재생·정지·다음·이전을 보낸다. 폰 수신 서버 GET·POST /media 가 부른다.
 *
 * getActiveSessions 는 이 앱의 알림 리스너(NotifyMirror)가 허용돼 있어야 결과를 준다.
 * 허용이 없으면 SecurityException 이 나고, 이때는 «접근 없음»(null)으로 돌려준다.
 * 고르는 규칙은 extras/Media.kt. 구조는 Unison(MIT) MediaWatcher 를 참고했다(NOTICE).
 */
object MediaRemote {

    /** 활성 세션의 MediaController. 알림 접근이 없으면 null */
    private fun controllers(ctx: Context): List<MediaController>? = try {
        val msm = ctx.getSystemService(MediaSessionManager::class.java) ?: return null
        msm.getActiveSessions(ComponentName(ctx, NotifyMirror::class.java))
    } catch (_: SecurityException) {
        null
    }

    private fun info(ctx: Context, c: MediaController): MediaInfo {
        val md = c.metadata
        val st = c.playbackState
        val actions = st?.actions ?: 0L
        val playing = st?.state == PlaybackState.STATE_PLAYING
        val elapsed = if (playing && st != null) ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong() else 0L
        return MediaInfo(
            pkg = c.packageName,
            app = appName(ctx, c.packageName),
            title = md?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            artist = (md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)).orEmpty(),
            state = Media.stateName(st?.state ?: PlaybackState.STATE_NONE),
            canNext = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
            canPrevious = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
            positionMs = ((st?.position ?: 0L) + elapsed).coerceAtLeast(0L),
            canSeek = actions and PlaybackState.ACTION_SEEK_TO != 0L,
        )
    }

    /** (알림 접근이 있는지, 세션 목록) */
    fun list(ctx: Context): Pair<Boolean, List<MediaInfo>> {
        val cs = controllers(ctx) ?: return false to emptyList()
        return true to cs.map { info(ctx, it) }
    }

    /** 명령을 보낸다. 성공이면 (pkg, 보낸 동작), 실패면 Media.Failure */
    fun command(ctx: Context, action: Media.Action, pkg: String?): Result {
        val cs = controllers(ctx)
        val infos = cs?.map { info(ctx, it) }
        return when (val p = Media.plan(infos, action, pkg)) {
            is Media.Plan.Fail -> Result.Fail(p.why)
            is Media.Plan.Run -> {
                val c = cs!!.first { it.packageName == p.pkg }
                val t = c.transportControls
                when (p.action) {
                    Media.Action.PLAY -> t.play()
                    Media.Action.PAUSE -> t.pause()
                    Media.Action.NEXT -> t.skipToNext()
                    Media.Action.PREVIOUS -> {
                        if (p.rewindFirst) t.seekTo(0)
                        t.skipToPrevious()
                    }
                    Media.Action.TOGGLE -> Unit   // plan 이 play·pause 로 바꿔 둔다
                }
                Result.Ok(p.pkg, p.action)
            }
        }
    }

    sealed class Result {
        data class Ok(val pkg: String, val action: Media.Action) : Result()
        data class Fail(val why: Media.Failure) : Result()
    }

    private val names = HashMap<String, String>()

    private fun appName(ctx: Context, pkg: String): String = synchronized(names) {
        names.getOrPut(pkg) {
            try {
                val pm = ctx.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Exception) { pkg }
        }
    }
}
