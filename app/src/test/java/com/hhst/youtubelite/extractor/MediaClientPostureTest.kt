package com.hhst.youtubelite.extractor

import com.liskovsoft.youtubeapi.videoinfo.V2.PlayerClient
import com.liskovsoft.youtubeapi.videoinfo.V2.playerQuery
import com.liskovsoft.youtubeapi.videoinfo.V2.reelFloorQuery
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaClientPostureTest {
    @Test fun fixedMediaIdentitiesExactlyMatchThePlayerRequest() {
        listOf(StreamClient.VISIONOS to PlayerClient.VISIONOS,
            StreamClient.WEB_SAFARI to PlayerClient.WEB_SAFARI,
            StreamClient.WEB_EMBED to PlayerClient.WEB_EMBED,
            StreamClient.TV to PlayerClient.TV,
            StreamClient.TV_TIZEN to PlayerClient.TV_TIZEN,
            StreamClient.TV_DOWNGRADED to PlayerClient.TV_DOWNGRADED,
            StreamClient.ANDROID_VR to PlayerClient.ANDROID_VR).forEach { (media, player) ->
            assertEquals(media.name, playerQuery(player, "abcdefghijk", null).headers["User-Agent"], media.fixedUserAgent)
        }
        assertEquals(
            reelFloorQuery("abcdefghijk", null, "cpn", "t").headers["User-Agent"],
            StreamClient.ANDROID.fixedUserAgent,
        )
    }

    @Test fun mediaRequestHeadersMatchClientOriginPosture() {
        val session = YoutubeWebSession("scope", WebAccount.ANONYMOUS, 0, null, null, null, "visitor",
            "ua", 1, null, "test", JsonObject(emptyMap()), { "" })
        fun plan(client: StreamClient) = MediaRequestPlan(session, client, MediaProtocol.HTTPS, MediaRange.QUERY)

        for (web in listOf(StreamClient.WEB, StreamClient.WEB_SAFARI, StreamClient.WEB_EMBED)) {
            assertEquals("https://www.youtube.com", plan(web).headers["Origin"])
            assertEquals("https://www.youtube.com/", plan(web).headers["Referer"])
        }
        for (tv in listOf(StreamClient.TV, StreamClient.TV_TIZEN, StreamClient.TV_DOWNGRADED)) {
            assertEquals("https://www.youtube.com", plan(tv).headers["Origin"])
            assertEquals("https://www.youtube.com/tv", plan(tv).headers["Referer"])
        }
        for (nativeClient in listOf(StreamClient.VISIONOS, StreamClient.ANDROID_VR, StreamClient.ANDROID)) {
            assertTrue(nativeClient.name, plan(nativeClient).headers.isEmpty())
        }
    }
}
