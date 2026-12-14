@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hhst.youtubelite.player.engine

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DataSavingLoadControlTest {
    private val playerId = PlayerId.UNSET
    private val timeline: Timeline = SinglePeriodTimeline(
        600_000_000L,
        /* isSeekable = */ true,
        /* isDynamic = */ false,
        /* useLiveConfiguration = */ false,
        /* manifest = */ null,
        MediaItem.fromUri("https://rr1.googlevideo.com/videoplayback"),
    )
    private val periodId = MediaPeriodId(timeline.getUidOfPeriod(0))

    private fun params(
        bufferedUs: Long,
        playWhenReady: Boolean = true,
        rebuffering: Boolean = false,
        playbackSpeed: Float = 1f,
    ) = LoadControl.Parameters(
        playerId,
        timeline,
        periodId,
        0L,
        bufferedUs,
        playbackSpeed,
        playWhenReady,
        rebuffering,
        C.TIME_UNSET,
        C.TIME_UNSET,
    )

    @Test fun normalModeAllowsFullBufferingAndPausedCushionAndStepsRebufferThreshold() {
        val control = DataSavingLoadControl(enabled = { false })
        control.onPrepared(playerId)

        // Before primary loading starts, normal mode delegates preloading (allowed).
        assertTrue(control.shouldContinuePreloading(playerId, timeline, periodId, 0L))

        // Normal playback continues loading up to delegate threshold.
        assertTrue(control.shouldContinueLoading(params(bufferedUs = 10_000_000L, playWhenReady = true)))
        assertTrue(control.shouldContinueLoading(params(bufferedUs = 20_000_000L, playWhenReady = true)))

        // Paused cushion stops loading at 15s.
        assertTrue(control.shouldContinueLoading(params(bufferedUs = 14_000_000L, playWhenReady = false)))
        assertFalse(control.shouldContinueLoading(params(bufferedUs = 15_000_000L, playWhenReady = false)))

        // Adaptive rebuffer recovery steps: 2.5s -> 3.0s -> 3.5s (capped).
        control.onMidPlaybackRebuffer()
        assertFalse(control.shouldStartPlayback(params(bufferedUs = 2_400_000L, rebuffering = true)))
        assertTrue(control.shouldStartPlayback(params(bufferedUs = 2_500_000L, rebuffering = true)))

        control.onMidPlaybackRebuffer()
        assertFalse(control.shouldStartPlayback(params(bufferedUs = 2_900_000L, rebuffering = true)))
        assertTrue(control.shouldStartPlayback(params(bufferedUs = 3_000_000L, rebuffering = true)))

        control.onMidPlaybackRebuffer()
        control.onMidPlaybackRebuffer() // capped at MAX_REBUFFER_STEP = 3 (3.5s)
        assertFalse(control.shouldStartPlayback(params(bufferedUs = 3_400_000L, rebuffering = true)))
        assertTrue(control.shouldStartPlayback(params(bufferedUs = 3_500_000L, rebuffering = true)))

        // New playback resets rebuffer count.
        control.onNewPlayback()
        assertTrue(control.shouldStartPlayback(params(bufferedUs = 2_500_000L, rebuffering = true)))
    }

    @Test fun dataSaverModeEnforcesHysteresisPausedCapAndNoPreloading() {
        val control = DataSavingLoadControl(enabled = { true })
        control.onPrepared(playerId)

        assertEquals(DataSavingLoadControl.DATA_SAVER_BACK_BUFFER_US, control.getBackBufferDurationUs(playerId))
        assertFalse(control.retainBackBufferFromKeyframe(playerId))
        assertFalse(control.shouldContinuePreloading(playerId, timeline, periodId, 0L))

        // Paused cap is 500ms.
        assertTrue(control.shouldContinueLoading(params(bufferedUs = 400_000L, playWhenReady = false)))
        assertFalse(control.shouldContinueLoading(params(bufferedUs = 500_000L, playWhenReady = false)))

        // Hysteresis window: loads until 12s, pauses between 6s and 12s, resumes below 6s.
        assertTrue(control.shouldContinueLoading(params(bufferedUs = 5_000_000L)))
        assertTrue(control.shouldContinueLoading(params(bufferedUs = 11_000_000L)))
        assertFalse(control.shouldContinueLoading(params(bufferedUs = 12_000_000L)))
        assertFalse(control.shouldContinueLoading(params(bufferedUs = 8_000_000L)))
        assertFalse(control.shouldContinueLoading(params(bufferedUs = 6_000_000L)))
        assertTrue(control.shouldContinueLoading(params(bufferedUs = 5_900_000L)))
        assertTrue(control.shouldContinueLoading(params(bufferedUs = 9_000_000L)))
    }
}
