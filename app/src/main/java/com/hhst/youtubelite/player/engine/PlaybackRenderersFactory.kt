@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hhst.youtubelite.player.engine

import android.content.Context
import android.os.Build
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Retains the platform decoder and Opus preroll while avoiding decode of whole old DASH chunks. */
internal open class PlaybackRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            forceEnableMediaCodecAsynchronousQueueing()
        }
        setMediaCodecSelector { mimeType, secure, tunneling ->
            MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling).map { codec ->
                // Goldfish retains the previous crop and pixels after adaptive size changes.
                if (mimeType == MimeTypes.VIDEO_H264 && codec.name == "c2.goldfish.h264.decoder") {
                    MediaCodecInfo.newInstance(codec.name, codec.mimeType, codec.codecMimeType, codec.capabilities,
                        codec.hardwareAccelerated, codec.softwareOnly, codec.vendor,
                        /* forceDisableAdaptive= */ true, codec.secure)
                } else codec
            }
        }
    }

    override fun buildVideoRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean, eventHandler: Handler, eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>,
    ) {
        if (Build.HARDWARE !in setOf("ranchu", "goldfish") || extensionRendererMode != EXTENSION_RENDERER_MODE_OFF) {
            super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
            return
        }
        out += GoldfishVideoRenderer(MediaCodecVideoRenderer.Builder(context)
            .setCodecAdapterFactory(codecAdapterFactory)
            .setMediaCodecSelector(mediaCodecSelector)
            .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
            .setEnableDecoderFallback(enableDecoderFallback)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY))
    }

    override fun buildAudioRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: Handler,
        eventListener: AudioRendererEventListener, out: ArrayList<Renderer>,
    ) {
        out += SeekAudioRenderer(context, codecAdapterFactory, mediaCodecSelector,
            enableDecoderFallback, eventHandler, eventListener, audioSink)
    }
}

private class GoldfishVideoRenderer(builder: MediaCodecVideoRenderer.Builder) : MediaCodecVideoRenderer(builder) {
    // Keep Goldfish on Media3's placeholder-surface path during host handoffs.
    override fun shouldUseDetachedSurface(codecInfo: MediaCodecInfo): Boolean =
        codecInfo.name != "c2.goldfish.h264.decoder" && super.shouldUseDetachedSurface(codecInfo)
}

private class SeekAudioRenderer(
    context: Context, adapterFactory: MediaCodecAdapter.Factory, selector: MediaCodecSelector,
    fallback: Boolean, handler: Handler, listener: AudioRendererEventListener, sink: AudioSink,
) : MediaCodecAudioRenderer(context, adapterFactory, selector, fallback, handler, listener, sink) {
    private var opus = false
    private var prerollUs = MIN_PREROLL_US
    private var trimPending = false

    private fun updateOpusFormat(format: Format?) {
        opus = format?.sampleMimeType == MimeTypes.AUDIO_OPUS && format.drmInitData == null
        val declared = format?.initializationData?.getOrNull(2)
        prerollUs = if (declared?.size == Long.SIZE_BYTES) maxOf(MIN_PREROLL_US,
            ByteBuffer.wrap(declared).order(ByteOrder.nativeOrder()).long / 1_000) else MIN_PREROLL_US
    }

    override fun onStreamChanged(
        formats: Array<Format>, startPositionUs: Long, offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ) {
        updateOpusFormat(formats.firstOrNull())
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
        // MediaCodecRenderer only flushes the codec when the stream resets to a keyframe.
        trimPending = sampleStreamIsResetToKeyFrame
    }

    override fun onInputFormatChanged(holder: FormatHolder): DecoderReuseEvaluation? {
        updateOpusFormat(holder.format)
        return super.onInputFormatChanged(holder)
    }

    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        // Platform Opus decoders (C2SoftOpusDec) anchor output timestamps on the first queued
        // packet and count decoded samples thereafter. Skipping packets after any input has been
        // queued without flushing permanently shifts audio ahead of video and subtitles.
        trimPending = false
        super.onQueueInputBuffer(buffer)
    }

    override fun onDisabled() {
        trimPending = false
        opus = false
        super.onDisabled()
    }

    override fun onReset() {
        trimPending = false
        opus = false
        super.onReset()
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        if (opus && trimPending) {
            decoderCounters.skippedInputBufferCount += skipSource(lastResetPositionUs - prerollUs)
        }
        super.render(positionUs, elapsedRealtimeUs)
    }

    private companion object { const val MIN_PREROLL_US = 120_000L }
}
