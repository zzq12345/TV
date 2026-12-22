package androidx.media3.common;

import android.net.Uri;

import java.util.List;

/**
 * Compatibility shim (added for the 5.9.8 port): one segment of a
 * concatenating ("url|||duration***url|||duration") media item, new
 * in upstream 5.9.8. Public media3 1.11.2 has no such type.
 *
 * <p>Degradation: upstream stores the segment list inside
 * {@link MediaItem.RequestMetadata} (private variant) and
 * ConcatenatingMediaSource2.createFromMediaItem reads it back. The
 * public RequestMetadata has nowhere to put it, so
 * {@link #withSegments} returns the metadata unchanged and
 * {@link #hasSegments} is always false. Segment playback is not lost:
 * ExoMediaSourceFactory re-parses the segments from the item URI with
 * ConcatenatingUrl (the proven 5.9.3 custom path) when building the
 * concatenating source. The only caller affected by hasSegments
 * returning false is MediaItemFactory.withCmgConfiguration, which
 * already returns null for concatenating URIs.
 */
public final class MediaSegment {

    public final Uri uri;
    public final long durationMs;

    public MediaSegment(Uri uri, long durationMs) {
        this.uri = uri;
        this.durationMs = durationMs;
    }

    /** End position of this segment given its start position. */
    public long endPositionMs(long startPositionMs) {
        return startPositionMs + durationMs;
    }

    public static MediaItem.RequestMetadata withSegments(MediaItem.RequestMetadata metadata, List<MediaSegment> segments) {
        // See class comment: public RequestMetadata cannot carry segments.
        return metadata;
    }

    public static boolean hasSegments(MediaItem item) {
        return false;
    }
}
