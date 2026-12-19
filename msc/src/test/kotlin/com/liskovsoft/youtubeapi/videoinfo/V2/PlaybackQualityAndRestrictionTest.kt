package com.liskovsoft.youtubeapi.videoinfo.V2

import org.junit.Assert.*
import org.junit.Test

class PlaybackQualityAndRestrictionTest {
    private val sabr360pStub = """{
        "playabilityStatus":{"status":"OK"},
        "videoDetails":{"videoId":"vid12345678","lengthSeconds":"180"},
        "streamingData":{
            "serverAbrStreamingUrl":"https://rr1.googlevideo.com/videoplayback?sabr=1",
            "formats":[{"itag":18,"height":360,"mimeType":"video/mp4","url":"https://media.example.test/360p.mp4"}],
            "adaptiveFormats":[{"itag":137,"height":1080,"mimeType":"video/mp4"}]
        }
    }"""

    private val hdAdaptive = """{
        "playabilityStatus":{"status":"OK"},
        "videoDetails":{"videoId":"vid12345678","lengthSeconds":"180"},
        "streamingData":{
            "adaptiveFormats":[
                {"itag":137,"height":1080,"mimeType":"video/mp4","url":"https://media.example.test/1080p.mp4"},
                {"itag":140,"mimeType":"audio/mp4","url":"https://media.example.test/audio.m4a"}
            ]
        }
    }"""

    @Test fun sabrDegradedMuxedOnlyContinuesToHdAdaptiveClient() {
        val attempts = mutableListOf<PlayerLoadAttempt>()
        var calls = 0
        val http = object : HttpClient {
            override fun execute(request: HttpRequest): HttpReply {
                calls++
                return HttpReply(200, if (calls == 1) sabr360pStub else hdAdaptive)
            }
        }
        val result = loadPlayer("vid12345678", RequestContext(), http, onAttempt = attempts::add)
        assertTrue(result.ok)
        assertEquals(PlayerClient.TV_DOWNGRADED, result.value?.client)
        assertEquals(2, attempts.size)
        assertEquals(PlayerClient.TV_TIZEN, attempts[0].client)
        assertEquals("sabr_muxed_only", attempts[0].error?.code)
        assertEquals(PlayerClient.TV_DOWNGRADED, attempts[1].client)
        assertNull(attempts[1].error)
        assertEquals(1080, result.value?.answer?.adaptiveFormats?.firstOrNull { it.height != null }?.height)
    }

    @Test fun sabrDegradedMuxedOnlyFallsBackTo360pWhenLaterClientsFail() {
        val attempts = mutableListOf<PlayerLoadAttempt>()
        var calls = 0
        val http = object : HttpClient {
            override fun execute(request: HttpRequest): HttpReply {
                calls++
                return HttpReply(200, if (calls == 1) sabr360pStub else """{"playabilityStatus":{"status":"UNPLAYABLE"}}""")
            }
        }
        val result = loadPlayer("vid12345678", RequestContext(), http, onAttempt = attempts::add)
        assertTrue(result.ok)
        assertEquals(PlayerClient.TV_TIZEN, result.value?.client)
        assertEquals(18, result.value?.answer?.muxedFormats?.single()?.itag)
        assertTrue(attempts.size > 1)
    }

    @Test fun tvTizenRequestIncludesPlaybackContextWithoutSignatureTimestamp() {
        val query = playerQuery(PlayerClient.TV_TIZEN, "vid12345678", "visitor", signatureTimestamp = null)
        assertTrue(query.body.contains("\"isInlinePlaybackNoAd\":true"))
        assertTrue(query.body.contains("\"html5Preference\":\"HTML5_PREF_WANTS\""))
        assertTrue(query.body.contains("\"devicePlaybackCapabilities\""))
        assertFalse(query.body.contains("\"signatureTimestamp\""))
    }

    @Test fun membersOnlyOfferIdAndLocalizedMessagesClassifyAsMembersOnly() {
        assertEquals(
            PlayerAccessRestriction.MEMBERS_ONLY,
            playerAccessRestriction("UNPLAYABLE", "Join this channel to get access to members-only content like this video, and other exclusive perks.")
        )
        assertEquals(
            PlayerAccessRestriction.MEMBERS_ONLY,
            playerAccessRestriction("UNPLAYABLE", "加入此频道即可观看此视频等会员专享内容和其他专属福利。")
        )
        assertEquals(
            PlayerAccessRestriction.MEMBERS_ONLY,
            playerAccessRestriction("UNPLAYABLE", "Generic localized text", offerId = "sponsors_only_video")
        )
        assertEquals(
            PlayerAccessRestriction.UPCOMING_PREMIERE,
            playerAccessRestriction("LIVE_STREAM_OFFLINE", "Premieres in 45 minutes")
        )
    }

    @Test fun upcomingPremiereFastFailsAndIsNotClassifiedAsLive() {
        val body = """{
            "playabilityStatus":{
                "status":"LIVE_STREAM_OFFLINE",
                "reason":"Premieres in 2 hours",
                "liveStreamability":{"liveStreamabilityRenderer":{"videoId":"pre12345678"}}
            },
            "videoDetails":{"videoId":"pre12345678","title":"Premiere Title","isUpcoming":true,"isLive":true}
        }"""
        val parsed = playerAnswer(body)
        assertTrue(parsed.upcoming)
        assertFalse(parsed.live)
        val details = readPlayerDetails(jsonObject(body)!!)
        assertNotNull(details)
        assertTrue(details!!.upcoming)
        assertFalse(details.live)

        val attempts = mutableListOf<PlayerLoadAttempt>()
        val http = object : HttpClient {
            override fun execute(request: HttpRequest) = HttpReply(200, body)
        }
        val result = loadPlayer("pre12345678", RequestContext(accessToken = "fixture"), http, onAttempt = attempts::add)
        assertFalse(result.ok)
        assertEquals(1, attempts.size)
        assertEquals(PlayerAccessRestriction.UPCOMING_PREMIERE, attempts.single().restriction)
    }

    @Test fun authenticatedMembersOnlyFastFailsWithoutPollingAllClients() {
        val body = """{
            "playabilityStatus":{
                "status":"UNPLAYABLE",
                "reason":"加入此频道即可观看此视频等会员专享内容和其他专属福利。",
                "errorScreen":{"playerLegacyDesktopYpcOfferRenderer":{"offerId":"sponsors_only_video"}}
            },
            "videoDetails":{"videoId":"i80A7ayOn4Y"}
        }"""
        val parsed = playerAnswer(body)
        assertEquals("sponsors_only_video", parsed.offerId)

        val attempts = mutableListOf<PlayerLoadAttempt>()
        val http = object : HttpClient {
            override fun execute(request: HttpRequest) = HttpReply(200, body)
        }
        val result = loadPlayer("i80A7ayOn4Y", RequestContext(accessToken = "fixture"), http, onAttempt = attempts::add)
        assertFalse(result.ok)
        assertEquals(1, attempts.size)
        assertTrue(attempts.single().authenticated)
        assertEquals(PlayerAccessRestriction.MEMBERS_ONLY, attempts.single().restriction)
    }
}
