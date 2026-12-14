@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hhst.youtubelite.player.datasource

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.text.CueGroup
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.LazySubtitleSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import com.hhst.youtubelite.extractor.ExtractionTestActivity
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class LazySubtitleAndroidTest {
    @get:Rule val activity = ActivityScenarioRule(ExtractionTestActivity::class.java)

    @Test fun anUnselectedSlowCaptionDoesNotBlockTheFirstFrame() = exercise(selected = false)
    @Test fun aSelectedCaptionStillRendersCues() = exercise(selected = true)
    @Test fun aRateLimitedCaptionIsRequestedOnlyOnce() = exercise(selected = true, denied = true)

    @Test
    fun cachedCaptionSurvivesToggleOffOnAndSeekWithoutRefetch() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val media = File.createTempFile("subtitle-cache", ".ts", app.cacheDir)
        instrumentation.context.assets.open("player/quality-recovery/360.ts").use { input ->
            media.outputStream().use { input.copyTo(it) }
        }
        val server = MockWebServer().apply {
            enqueue(MockResponse().setBody("WEBVTT\n\n00:00.000 --> 00:10.000\nCaption still works\n"))
            // Any second network hit would return 429 and fail the caption if not cached.
            enqueue(MockResponse().setResponseCode(429))
            start()
        }
        val frame = CountDownLatch(1)
        val initialCue = CountDownLatch(1)
        val afterToggleCue = AtomicReference<CountDownLatch?>(null)
        val afterSeekCue = AtomicReference<CountDownLatch?>(null)
        val loadError = AtomicReference<IOException>()
        var player: ExoPlayer? = null
        try {
            val video = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(app))
                .createMediaSource(MediaItem.fromUri(android.net.Uri.fromFile(media)))
            val format = Format.Builder().setId("sub:en:false").setSampleMimeType(MimeTypes.TEXT_VTT)
                .setLanguage("en").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
            val cache = SubtitleCache()
            val transport = cache.factory(
                scope = "test-session",
                expires = Long.MAX_VALUE,
                current = { true },
                upstream = DefaultHttpDataSource.Factory(),
            )
            val caption = LazySubtitleSourceFactory.create(
                transport,
                format,
                android.net.Uri.parse(server.url("/api/timedtext?v=test1234567&lang=en&fmt=vtt&expire=1&signature=a").toString()),
            )
            activity.scenario.onActivity { host ->
                player = ExoPlayer.Builder(host).setLoadControl(com.hhst.youtubelite.player.engine.defaultLoadControl()).build().apply {
                    volume = 0f
                    trackSelectionParameters = trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setPreferredTextLanguage("en").build()
                    setVideoSurfaceView(host.surface)
                    addListener(object : Player.Listener {
                        override fun onRenderedFirstFrame() { frame.countDown() }
                        override fun onCues(cueGroup: CueGroup) {
                            if (cueGroup.cues.any { it.text.toString() == "Caption still works" }) {
                                initialCue.countDown()
                                afterToggleCue.get()?.countDown()
                                afterSeekCue.get()?.countDown()
                            }
                        }
                    })
                    addAnalyticsListener(object : AnalyticsListener {
                        override fun onLoadError(eventTime: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData, exception: IOException, wasCanceled: Boolean) {
                            if (info.dataSpec.uri.path?.contains("/api/timedtext") == true) loadError.set(exception)
                        }
                    })
                    setMediaSource(MergingMediaSource(video, caption)); prepare(); play()
                }
            }
            assertTrue("Video failed to render", frame.await(5, TimeUnit.SECONDS))
            assertTrue("Initial caption cue missing", initialCue.await(5, TimeUnit.SECONDS))
            assertEquals("Expected exactly 1 HTTP fetch on initial load", 1, server.requestCount)

            // Toggle captions OFF, then back ON: must serve from SubtitleCache without hitting MockWebServer's 429.
            instrumentation.runOnMainSync {
                val p = requireNotNull(player)
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            }
            Thread.sleep(250)
            val toggleLatch = CountDownLatch(1)
            afterToggleCue.set(toggleLatch)
            instrumentation.runOnMainSync {
                val p = requireNotNull(player)
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
            }
            val reappeared = toggleLatch.await(5, TimeUnit.SECONDS)
            var diag = ""
            if (!reappeared) {
                instrumentation.runOnMainSync {
                    val p = player
                    diag = "state=${p?.playbackState}, pos=${p?.currentPosition}, dur=${p?.duration}, " +
                        "reqCount=${server.requestCount}, loadError=${loadError.get()}, " +
                        "textSelected=${p?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_TEXT }?.map { it.isSelected }}"
                }
            }
            assertTrue("Caption did not reappear after OFF->ON toggle: $diag", reappeared)
            assertEquals("OFF->ON toggle re-fetched caption over HTTP", 1, server.requestCount)

            // Seek back to 0ms: SubtitleExtractor re-opens DataSource; must still hit SubtitleCache.
            val seekLatch = CountDownLatch(1)
            afterSeekCue.set(seekLatch)
            instrumentation.runOnMainSync { requireNotNull(player).seekTo(0L) }
            assertTrue("Caption did not render after seek", seekLatch.await(5, TimeUnit.SECONDS))
            assertEquals("Seek re-fetched caption over HTTP", 1, server.requestCount)

            // Reload with a rotated /api/timedtext signature & expire (like PlaybackEngine.retry()):
            // must still serve from SubtitleCache without hitting MockWebServer's 429.
            val reloadLatch = CountDownLatch(1)
            afterSeekCue.set(reloadLatch)
            val rotatedCaption = LazySubtitleSourceFactory.create(
                transport,
                format,
                android.net.Uri.parse(server.url("/api/timedtext?v=test1234567&lang=en&fmt=vtt&expire=2&signature=b").toString()),
            )
            instrumentation.runOnMainSync {
                val p = requireNotNull(player)
                p.setMediaSource(MergingMediaSource(video, rotatedCaption), 0L)
                p.prepare()
                p.play()
            }
            assertTrue("Caption did not render after reload", reloadLatch.await(5, TimeUnit.SECONDS))
            assertEquals("Reload re-fetched caption over HTTP", 1, server.requestCount)
            assertNull("Unexpected caption load error: ${loadError.get()}", loadError.get())
        } finally {
            instrumentation.runOnMainSync { player?.release() }
            server.shutdown()
            media.delete()
        }
    }

    @Test
    fun youtubeRollingAsrWebVttRendersCues() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val media = File.createTempFile("subtitle-asr", ".ts", app.cacheDir)
        instrumentation.context.assets.open("player/quality-recovery/360.ts").use { input ->
            media.outputStream().use { input.copyTo(it) }
        }
        val asrVtt = buildString {
            appendLine("WEBVTT")
            appendLine("Kind: captions")
            appendLine("Language: en")
            appendLine()
            appendLine("00:00:00.000 --> 00:00:05.000 align:start position:0%")
            appendLine(" ")
            appendLine("never<00:00:00.400><c> gonna</c><00:00:00.800><c> give</c>")
        }
        val server = MockWebServer().apply {
            enqueue(MockResponse().setBody(asrVtt))
            start()
        }
        val cue = CountDownLatch(1)
        var player: ExoPlayer? = null
        try {
            val video = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(app))
                .createMediaSource(MediaItem.fromUri(android.net.Uri.fromFile(media)))
            val format = Format.Builder().setId("sub:en:true").setSampleMimeType(MimeTypes.TEXT_VTT)
                .setLanguage("en").setLabel("en (auto)").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
            val caption = LazySubtitleSourceFactory.create(
                DefaultHttpDataSource.Factory(),
                format,
                android.net.Uri.parse(server.url("/api/timedtext?v=asr12345678&lang=en&kind=asr&fmt=vtt").toString()),
            )
            activity.scenario.onActivity { host ->
                player = ExoPlayer.Builder(host).setLoadControl(com.hhst.youtubelite.player.engine.defaultLoadControl()).build().apply {
                    volume = 0f
                    trackSelectionParameters = trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setPreferredTextLanguage("en").build()
                    setVideoSurfaceView(host.surface)
                    addListener(object : Player.Listener {
                        override fun onCues(cueGroup: CueGroup) {
                            if (cueGroup.cues.any { it.text.toString().contains("never gonna give") }) cue.countDown()
                        }
                    })
                    setMediaSource(MergingMediaSource(video, caption)); prepare(); play()
                }
            }
            assertTrue("Original ASR WebVTT produced no cues", cue.await(5, TimeUnit.SECONDS))
            assertEquals(1, server.requestCount)
        } finally {
            instrumentation.runOnMainSync { player?.release() }
            server.shutdown()
            media.delete()
        }
    }

    @Test
    fun subtitleCacheReusesAcrossRotatedUrlsAndSkipsErrorsOrEmptyBodies() {
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val cache = SubtitleCache(now = now::get)
        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(429))
            enqueue(MockResponse().setResponseCode(200).setBody(""))
            enqueue(MockResponse().setResponseCode(200).setBody("WEBVTT\n\n00:00.000 --> 00:05.000\nCached!\n"))
            enqueue(MockResponse().setResponseCode(200).setBody("WEBVTT\n\n00:00.000 --> 00:05.000\nRefreshed!\n"))
            start()
        }
        try {
            val factory = cache.factory(
                scope = "s1",
                expires = now.get() + 3_600_000L,
                current = current::get,
                upstream = DefaultHttpDataSource.Factory(),
            )
            val url1 = android.net.Uri.parse(server.url("/api/timedtext?v=vid12345678&lang=zh-Hans&kind=asr&expire=1&signature=s1&fmt=vtt").toString())
            val url2 = android.net.Uri.parse(server.url("/api/timedtext?v=vid12345678&lang=zh-Hans&kind=asr&expire=2&signature=s2&fmt=vtt").toString())

            // 1) HTTP 429 throws and is NOT cached.
            var failed429 = false
            try {
                val ds = factory.createDataSource()
                try { ds.open(androidx.media3.datasource.DataSpec(url1)) } finally { ds.close() }
            } catch (_: IOException) { failed429 = true }
            assertTrue("Expected 429 failure", failed429)
            assertEquals(1, server.requestCount)

            // 2) Empty 200 OK body is NOT cached.
            val emptyRead = readAll(factory.createDataSource(), url1)
            assertEquals("", emptyRead)
            assertEquals(2, server.requestCount)

            // 3) Valid VTT with Content-Length IS cached even when caller stops at exact Content-Length without EOF read.
            val expected = "WEBVTT\n\n00:00.000 --> 00:05.000\nCached!\n"
            val exact = readExact(factory.createDataSource(), url1, expected.toByteArray().size)
            assertEquals(expected, exact)
            assertEquals(3, server.requestCount)

            // 4) Re-open with rotated signature/expire hits cache (no 4th request).
            assertEquals(expected, readAll(factory.createDataSource(), url2))
            assertEquals(3, server.requestCount)

            // 5) After TTL expires, refreshes from server.
            now.addAndGet(SubtitleCache.TTL_MS + 1)
            assertEquals("WEBVTT\n\n00:00.000 --> 00:05.000\nRefreshed!\n", readAll(factory.createDataSource(), url2))
            assertEquals(4, server.requestCount)

            // 6) Session invalidation blocks cached reads.
            current.set(false)
            var sessionBlocked = false
            try {
                val ds = factory.createDataSource()
                try { ds.open(androidx.media3.datasource.DataSpec(url2)) } finally { ds.close() }
            } catch (_: IOException) { sessionBlocked = true }
            assertTrue("Expected session fence rejection", sessionBlocked)
        } finally {
            server.shutdown()
        }
    }

    private fun readExact(source: androidx.media3.datasource.DataSource, uri: android.net.Uri, expectedBytes: Int): String {
        val out = ByteArray(expectedBytes)
        try {
            val len = source.open(androidx.media3.datasource.DataSpec(uri))
            assertEquals(expectedBytes.toLong(), len)
            var read = 0
            while (read < expectedBytes) {
                val n = source.read(out, read, expectedBytes - read)
                assertTrue(n > 0)
                read += n
            }
            return String(out)
        } finally {
            source.close()
        }
    }

    private fun readAll(source: androidx.media3.datasource.DataSource, uri: android.net.Uri): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(256)
        try {
            source.open(androidx.media3.datasource.DataSpec(uri))
            while (true) {
                val n = source.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                out.write(buf, 0, n)
            }
            return out.toString()
        } finally {
            source.close()
        }
    }

    private fun exercise(selected: Boolean, denied: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val media = File.createTempFile("subtitle-startup", ".ts", app.cacheDir)
        instrumentation.context.assets.open("player/quality-recovery/360.ts").use { input ->
            media.outputStream().use { input.copyTo(it) }
        }
        val server = MockWebServer().apply {
            enqueue(if (denied) MockResponse().setResponseCode(429)
                else MockResponse().setBody("WEBVTT\n\n00:00.000 --> 00:10.000\nCaption still works\n")
                    .apply { if (!selected) setHeadersDelay(4, TimeUnit.SECONDS) })
            start()
        }
        val frame = CountDownLatch(1)
        val cue = CountDownLatch(1)
        val error = CountDownLatch(1)
        val failure = AtomicReference<PlaybackException>()
        var player: ExoPlayer? = null
        try {
            val video = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(app))
                .createMediaSource(MediaItem.fromUri(android.net.Uri.fromFile(media)))
            val format = Format.Builder().setId("sub:en").setSampleMimeType(MimeTypes.TEXT_VTT)
                .setLanguage("en").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
            val caption = LazySubtitleSourceFactory.create(DefaultHttpDataSource.Factory(), format,
                android.net.Uri.parse(server.url("/caption.vtt").toString()))
            activity.scenario.onActivity { host ->
                player = ExoPlayer.Builder(host).setLoadControl(com.hhst.youtubelite.player.engine.defaultLoadControl()).build().apply {
                    volume = 0f
                    trackSelectionParameters = trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !selected).setPreferredTextLanguage("en").build()
                    setVideoSurfaceView(host.surface)
                    addListener(object : Player.Listener {
                        override fun onRenderedFirstFrame() { frame.countDown() }
                        override fun onCues(cueGroup: CueGroup) {
                            if (cueGroup.cues.any { it.text.toString() == "Caption still works" }) cue.countDown()
                        }
                        override fun onPlayerError(exception: PlaybackException) { failure.set(exception); error.countDown() }
                    })
                    addAnalyticsListener(object : AnalyticsListener {
                        override fun onLoadError(eventTime: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData, exception: IOException, wasCanceled: Boolean) {
                            if (info.dataSpec.uri.path == "/caption.vtt") error.countDown()
                        }
                    })
                    setMediaSource(MergingMediaSource(video, caption)); prepare(); play()
                }
            }
            if (denied) {
                assertTrue("429 was retried instead of surfacing", error.await(3, TimeUnit.SECONDS))
                assertTrue("Caption failure blocked video", frame.await(3, TimeUnit.SECONDS))
                assertNull("Caption failure became a playback failure", failure.get())
                assertEquals(1, server.requestCount)
            } else {
                assertTrue("Caption preparation blocked the first frame: ${failure.get()}", frame.await(3, TimeUnit.SECONDS))
                if (selected) {
                    assertTrue("Selected caption produced no cues", cue.await(3, TimeUnit.SECONDS))
                    assertEquals(1, server.requestCount)
                } else assertEquals("Unselected caption was fetched eagerly", 0, server.requestCount)
                assertNull(failure.get())
            }
        } finally {
            instrumentation.runOnMainSync { player?.release() }
            server.shutdown()
            media.delete()
        }
    }
}
