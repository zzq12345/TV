package androidx.media3.mpvplayer;

import android.net.Uri;

import androidx.media3.common.Format;
import androidx.media3.datasource.DataSource;

import java.util.List;
import java.util.function.Supplier;

/**
 * Compatibility shim (added for the 5.9.8 port): a set of
 * separately-fetched tracks (SABR audio/video) handed to the mpv
 * player as one source, new in upstream 5.9.8. The old NewTV2 mpv
 * AAR has no such type and no way to consume it, so in this build
 * the value object exists only so MpvSabrSource compiles; SABR
 * playback on mpv stays degraded (see MpvPlayerEngine) and
 * {@link #cancel()} still releases the underlying loader.
 */
public final class MpvTrackSource {

    /** One track of the source. */
    public static final class Track {

        public final Uri uri;
        public final Format format;

        public Track(Uri uri, Format format) {
            this.uri = uri;
            this.format = format;
        }
    }

    public final List<Track> tracks;
    public final long durationMs;
    private final Supplier<DataSource> dataSourceFactory;
    private final Runnable onCancel;

    public MpvTrackSource(List<Track> tracks, long durationMs,
                          Supplier<DataSource> dataSourceFactory, Runnable onCancel) {
        this.tracks = tracks == null ? List.of() : List.copyOf(tracks);
        this.durationMs = durationMs;
        this.dataSourceFactory = dataSourceFactory;
        this.onCancel = onCancel;
    }

    /** Creates a data source for track bytes (indexed SABR segments). */
    public DataSource createDataSource() {
        return dataSourceFactory.get();
    }

    /** Cancels loading for this source. */
    public void cancel() {
        onCancel.run();
    }
}
