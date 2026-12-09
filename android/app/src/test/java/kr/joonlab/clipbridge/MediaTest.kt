package kr.joonlab.clipbridge

import kr.joonlab.clipbridge.extras.Media
import kr.joonlab.clipbridge.extras.Media.Action
import kr.joonlab.clipbridge.extras.Media.Plan
import kr.joonlab.clipbridge.extras.MediaInfo
import kr.joonlab.clipbridge.wire.PhoneApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaTest {
    private val music = MediaInfo("com.example.music", "음악", "곡", "가수", "paused", true, true, 60_000, true)
    private val video = MediaInfo("com.example.video", "영상", "영상", "", "playing", false, false)

    @Test fun stateNames() {
        assertEquals(listOf("stopped", "stopped", "paused", "playing", "other", "playing", "other"),
            listOf(0, 1, 2, 3, 4, 6, 7).map(Media::stateName))
    }

    @Test fun picksPlayingSessionUnlessPackageGiven() {
        assertEquals(video, Media.pick(listOf(music, video), null))
        assertEquals("재생 중인 것이 없으면 첫 세션", music, Media.pick(listOf(music, video.copy(state = "paused")), null))
        assertEquals(music, Media.pick(listOf(music, video), "com.example.music"))
        assertNull(Media.pick(listOf(music, video), "com.example.none"))
        assertNull(Media.pick(emptyList(), null))
    }

    @Test fun toggleAndFailures() {
        assertEquals(Plan.Run("com.example.video", Action.PAUSE), Media.plan(listOf(music, video), Action.TOGGLE, null))
        assertEquals(Plan.Run("com.example.music", Action.PLAY), Media.plan(listOf(music), Action.TOGGLE, null))
        assertEquals(Plan.Fail(Media.Failure.NO_ACCESS), Media.plan(null, Action.PLAY, null))
        assertEquals(Plan.Fail(Media.Failure.NO_SESSION), Media.plan(emptyList(), Action.PLAY, null))
        assertEquals(Plan.Fail(Media.Failure.UNSUPPORTED), Media.plan(listOf(video), Action.NEXT, null))
        assertEquals(Plan.Fail(Media.Failure.UNSUPPORTED), Media.plan(listOf(video), Action.PREVIOUS, null))
    }

    @Test fun previousRewindsFirstWhenFarIntoTrack() {
        assertEquals(Plan.Run("com.example.music", Action.PREVIOUS, rewindFirst = true),
            Media.plan(listOf(music), Action.PREVIOUS, null))
        assertEquals(Plan.Run("com.example.music", Action.PREVIOUS, rewindFirst = false),
            Media.plan(listOf(music.copy(positionMs = 1_000)), Action.PREVIOUS, null))
        assertEquals("되감기를 못 하면 그냥 이전", Plan.Run("com.example.music", Action.PREVIOUS, rewindFirst = false),
            Media.plan(listOf(music.copy(canSeek = false)), Action.PREVIOUS, null))
    }

    @Test fun parseCommand() {
        assertEquals(PhoneApi.MediaCommand(Action.NEXT, "a.b"), PhoneApi.parseMediaCommand("""{"action":"next","package":"a.b"}"""))
        assertEquals(PhoneApi.MediaCommand(Action.PLAY, null), PhoneApi.parseMediaCommand("""{"action":"play","package":null}"""))
        for (bad in listOf("x", "{}", """{"action":"stop"}""", """{"action":"play","package":7}""", """{"action":"play","package":""}"""))
            assertNull(bad, PhoneApi.parseMediaCommand(bad))
        assertEquals(listOf(503, 404, 422), Media.Failure.values().map { PhoneApi.mediaStatus(it.code) })
    }
}
