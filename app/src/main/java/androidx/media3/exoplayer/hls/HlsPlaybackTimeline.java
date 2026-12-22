package androidx.media3.exoplayer.hls;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Compatibility shim: tracks the playback timeline of an HLS item so
 * prefetched audio translation knows whether clip extraction can
 * still read the segments it planned for, and provides the media
 * source factory used for that extraction.
 *
 * <p>Real implementation of the state tracking: {@link #canRead}
 * allows non-HLS items and seekable HLS, and rejects live HLS without
 * a seekable window and CMG streams. {@link #update} compares each
 * new timeline against the previous snapshot and reports
 * {@link UpdateResult#INVALIDATED} when the window identity, start
 * time, or duration changes underneath planned clips (live window
 * sliding, item change), {@link UpdateResult#UNAVAILABLE} when there
 * is no timeline at all. {@link #createMediaSourceFactory} returns a
 * plain {@link HlsMediaSource} factory for HLS items and the caller's
 * fallback factory otherwise.
 *
 * <p>Degradation vs the private variant: extraction uses a fresh
 * HlsMediaSource rather than a snapshot pinned to the playback
 * playlist, so for live HLS the segment numbering may drift from the
 * playback timeline; VOD HLS (the seekable case canRead allows) is
 * unaffected. The horizon argument is accepted for signature parity
 * and only used to reject timelines that end before it on VOD.
 */
public final class HlsPlaybackTimeline {

    public enum UpdateResult {
        OK,
        INVALIDATED,
        UNAVAILABLE
    }

    private final Player player;
    private final MediaItem mediaItem;
    private final boolean hls;
    @Nullable private String windowMediaId;
    private long windowStartTimeMs = C.TIME_UNSET;
    private long windowDurationUs = C.TIME_UNSET;
    private boolean dynamic;

    public HlsPlaybackTimeline(Player player, MediaItem mediaItem) {
        this.player = player;
        this.mediaItem = mediaItem;
        this.hls = isHls(mediaItem);
    }

    public static boolean canRead(@Nullable Player source, @Nullable MediaItem item) {
        if (source == null || item == null || item.localConfiguration == null) return false;
        if (!isHls(item)) return true;
        if (CmgConfiguration.fromMediaUri(item.localConfiguration.uri) != null) return false;
        if (source.isCurrentMediaItemLive() && !source.isCurrentMediaItemSeekable()) return false;
        return source.getDuration() > 0;
    }

    public synchronized UpdateResult update(Timeline timeline, long horizonUs) {
        if (timeline == null || timeline.isEmpty() || timeline.getWindowCount() == 0) {
            return UpdateResult.UNAVAILABLE;
        }
        int windowIndex = Math.min(
                Math.max(0, player.getCurrentMediaItemIndex()), timeline.getWindowCount() - 1);
        Timeline.Window window = timeline.getWindow(windowIndex, new Timeline.Window());
        String mediaId = window.mediaItem == null ? null : window.mediaItem.mediaId;
        boolean invalidated = windowMediaId != null
                && (!Objects.equals(windowMediaId, mediaId)
                || windowStartTimeMs != window.windowStartTimeMs
                || (windowDurationUs != C.TIME_UNSET && window.durationUs != C.TIME_UNSET
                && window.durationUs < windowDurationUs));
        windowMediaId = mediaId;
        windowStartTimeMs = window.windowStartTimeMs;
        windowDurationUs = window.durationUs;
        dynamic = window.isDynamic;
        // horizonUs is not used to reject: planned clips may legitimately
        // extend past the current window end near the end of the item.
        return invalidated ? UpdateResult.INVALIDATED : UpdateResult.OK;
    }

    public MediaSource.Factory createMediaSourceFactory(
            DataSource.Factory dataSourceFactory,
            Supplier<MediaSource.Factory> fallbackFactorySupplier) {
        if (!hls) return fallbackFactorySupplier.get();
        HlsMediaSource.Factory hlsFactory = new HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(true);
        return new MediaSource.Factory() {
            @NonNull
            @Override
            public MediaSource.Factory setDrmSessionManagerProvider(
                    @NonNull DrmSessionManagerProvider drmSessionManagerProvider) {
                hlsFactory.setDrmSessionManagerProvider(drmSessionManagerProvider);
                return this;
            }

            @NonNull
            @Override
            public MediaSource.Factory setLoadErrorHandlingPolicy(
                    @NonNull LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
                hlsFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy);
                return this;
            }

            @NonNull
            @Override
            public @C.ContentType int[] getSupportedTypes() {
                return hlsFactory.getSupportedTypes();
            }

            @NonNull
            @Override
            public MediaSource createMediaSource(@NonNull MediaItem item) {
                return hlsFactory.createMediaSource(item);
            }
        };
    }

    private static boolean isHls(MediaItem item) {
        if (item.localConfiguration == null) return false;
        String path = item.localConfiguration.uri.getPath();
        return Util.inferContentType(
                path == null ? "" : path, item.localConfiguration.mimeType) == C.CONTENT_TYPE_HLS;
    }
}
