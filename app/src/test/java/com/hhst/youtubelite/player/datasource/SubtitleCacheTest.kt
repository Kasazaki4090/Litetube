@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hhst.youtubelite.player.datasource

import org.junit.Assert.*
import org.junit.Test

class SubtitleCacheTest {

    @Test
    fun timedtextCacheKeyIgnoresRotatingAuthParamsAndSeparatesTracks() {
        val url1 = "https://www.youtube.com/api/timedtext?v=xYBhsUnqQJo&ei=aaa&expire=1000&signature=sig1&pot=p1&lang=zh-Hans&kind=asr&fmt=vtt"
        val url2 = "https://www.youtube.com/api/timedtext?v=xYBhsUnqQJo&ei=bbb&expire=2000&signature=sig2&pot=p2&lang=zh-Hans&kind=asr&fmt=vtt"
        val manual = "https://www.youtube.com/api/timedtext?v=xYBhsUnqQJo&ei=ccc&expire=2000&signature=sig3&lang=zh-Hans&fmt=vtt"
        val english = "https://www.youtube.com/api/timedtext?v=xYBhsUnqQJo&lang=en&kind=asr&fmt=vtt"
        val translated = "https://www.youtube.com/api/timedtext?v=xYBhsUnqQJo&lang=en&kind=asr&tlang=zh-Hans&fmt=vtt"
        val named = "https://www.youtube.com/api/timedtext?v=xYBhsUnqQJo&lang=en&name=CC1&fmt=vtt"
        val otherVideo = "https://www.youtube.com/api/timedtext?v=otherVideo11&lang=zh-Hans&kind=asr&fmt=vtt"

        assertEquals(
            SubtitleCache.cacheKey("s1", url1),
            SubtitleCache.cacheKey("s1", url2),
        )
        assertNotEquals(SubtitleCache.cacheKey("s1", url1), SubtitleCache.cacheKey("s2", url1))
        assertNotEquals(SubtitleCache.cacheKey("s1", url1), SubtitleCache.cacheKey("s1", manual))
        assertNotEquals(SubtitleCache.cacheKey("s1", url1), SubtitleCache.cacheKey("s1", english))
        assertNotEquals(SubtitleCache.cacheKey("s1", english), SubtitleCache.cacheKey("s1", translated))
        assertNotEquals(SubtitleCache.cacheKey("s1", english), SubtitleCache.cacheKey("s1", named))
        assertNotEquals(SubtitleCache.cacheKey("s1", url1), SubtitleCache.cacheKey("s1", otherVideo))
    }

    @Test
    fun nonTimedtextUrlFallsBackToScopedFullUrl() {
        val a = "https://example.com/subs/a.vtt?token=1"
        val b = "https://example.com/subs/a.vtt?token=2"
        assertEquals("s1:$a", SubtitleCache.cacheKey("s1", a))
        assertNotEquals(SubtitleCache.cacheKey("s1", a), SubtitleCache.cacheKey("s1", b))
    }

    @Test
    fun computeUntilCapsByBothTtlAndPlanExpiry() {
        val now = 1_000_000L
        assertEquals(now + SubtitleCache.TTL_MS, SubtitleCache.computeUntil(now, Long.MAX_VALUE))
        assertEquals(now + 90_000L, SubtitleCache.computeUntil(now, now + 120_000L))
        assertTrue(SubtitleCache.computeUntil(now, now + 10_000L) <= now)
    }

    @Test
    fun scopeForSurvivesRecoveryKeyRotationButIsolatesAccountAndNetworkChanges() {
        fun session(
            key: String,
            account: com.hhst.youtubelite.extractor.WebAccount = com.hhst.youtubelite.extractor.WebAccount.ANONYMOUS,
            accountIndex: Int = 0,
            delegatedId: String? = null,
            dataSyncId: String? = null,
            networkGeneration: Long = 1L,
        ) = com.hhst.youtubelite.extractor.YoutubeWebSession(
            key = key,
            account = account,
            accountIndex = accountIndex,
            delegatedId = delegatedId,
            userSessionId = null,
            dataSyncId = dataSyncId,
            visitorData = null,
            userAgent = "ua",
            networkGeneration = networkGeneration,
            playerUrl = null,
            configurationSource = "native-session",
            configuration = kotlinx.serialization.json.JsonObject(emptyMap()),
            credentials = { "" },
        )

        val beforeReload = session(key = "native:recovery-0")
        val afterReload = session(key = "native:recovery-1")
        assertEquals(SubtitleCache.scopeFor(beforeReload), SubtitleCache.scopeFor(afterReload))
        assertEquals("default", SubtitleCache.scopeFor(null))
        assertNotEquals(
            SubtitleCache.scopeFor(beforeReload),
            SubtitleCache.scopeFor(session(key = "native:recovery-0", networkGeneration = 2L)),
        )
        assertNotEquals(
            SubtitleCache.scopeFor(beforeReload),
            SubtitleCache.scopeFor(session(key = "auth", account = com.hhst.youtubelite.extractor.WebAccount.AUTHENTICATED)),
        )
        assertNotEquals(
            SubtitleCache.scopeFor(session(key = "a1", account = com.hhst.youtubelite.extractor.WebAccount.AUTHENTICATED, dataSyncId = "ds1")),
            SubtitleCache.scopeFor(session(key = "a2", account = com.hhst.youtubelite.extractor.WebAccount.AUTHENTICATED, dataSyncId = "ds2")),
        )
    }
}
