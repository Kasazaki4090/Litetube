/*
 * Adapted from AndroidX Media3 DefaultMediaSourceFactory.
 * Copyright The Android Open Source Project.
 * Licensed under the Apache License, Version 2.0.
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package androidx.media3.exoplayer.source;

import android.net.Uri;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.IndexSeekMap;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.extractor.text.SubtitleExtractor;
import java.io.IOException;

/** Media3 1.10.1 bridge: publish caption tracks without waiting for a sidecar HTTP response. */
@OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public final class LazySubtitleSourceFactory {
    // Non-overflowing upper bound so ProgressiveMediaPeriod.onLoadCompleted does not clamp
    // durationUs to (lastCueStartTimeUs + 10ms) or 0, which causes startLoading() to abort
    // subtitle reloads after OFF->ON toggles or seeks past the last cue's start timestamp.
    private static final long UNBOUNDED_SUBTITLE_DURATION_US = 1_000_000_000_000_000L;

    private LazySubtitleSourceFactory() {}

    public static MediaSource create(DataSource.Factory transport, Format format, Uri uri) {
        DefaultSubtitleParserFactory parsers = new DefaultSubtitleParserFactory();
        if (!parsers.supportsFormat(format)) throw new IllegalArgumentException("Unsupported subtitle format");
        return new ProgressiveMediaSource.Factory(transport,
                () -> new Extractor[]{new UnboundedSubtitleExtractor(new SubtitleExtractor(parsers.create(format), null))})
                .enableLazyLoadingWithSingleTrack(SubtitleExtractor.TRACK_ID,
                        format.buildUpon().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                                .setCodecs(format.sampleMimeType)
                                .setCueReplacementBehavior(parsers.getCueReplacementBehavior(format)).build())
                .setLoadOnlySelectedTracks(true)
                // A denied caption must reach the engine's caption-only recovery immediately.
                .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(0) {
                    @Override public long getRetryDelayMsFor(LoadErrorInfo error) { return C.TIME_UNSET; }
                })
                .createMediaSource(MediaItem.fromUri(uri));
    }

    private static final class UnboundedSubtitleExtractor implements Extractor {
        private final SubtitleExtractor delegate;

        UnboundedSubtitleExtractor(SubtitleExtractor delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean sniff(ExtractorInput input) throws IOException {
            return delegate.sniff(input);
        }

        @Override
        public void init(ExtractorOutput output) {
            delegate.init(output);
            output.seekMap(new IndexSeekMap(
                    new long[] {0},
                    new long[] {0},
                    UNBOUNDED_SUBTITLE_DURATION_US));
        }

        @Override
        public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
            return delegate.read(input, seekPosition);
        }

        @Override
        public void seek(long position, long timeUs) {
            delegate.seek(position, timeUs);
        }

        @Override
        public void release() {
            delegate.release();
        }
    }
}
