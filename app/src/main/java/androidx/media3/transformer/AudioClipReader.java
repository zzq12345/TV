package androidx.media3.transformer;

import android.content.Context;

import androidx.media3.common.MediaItem;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.exoplayer.audio.TeeAudioProcessor;
import androidx.media3.exoplayer.source.MediaSource;

import java.io.File;
import java.io.IOException;
import java.util.function.Consumer;

/**
 * Compatibility shim: extracts a short audio clip from a media item for
 * prefetched audio subtitle translation.
 *
 * <p>Degraded: the private variant decodes the selected audio track through
 * its custom {@link MediaSource.Factory} (carrying headers/auth/cache and
 * HLS timeline handling) and re-encodes it. The public media3 Transformer
 * cannot be fed that factory or a {@link TrackSelectionOverride} through a
 * stable public API, and a hand-rolled extractor/MediaCodec pipeline would
 * lose the factory's headers and HLS handling, so this shim reports
 * {@link #supports(MediaItem)} as false. Callers then skip the prefetch
 * translation route cleanly instead of failing mid-window; realtime audio
 * translation and normal playback are unaffected. {@link #export} and
 * {@link #readPcm} still fail through their error callbacks (never hang)
 * if reached.
 */
public final class AudioClipReader implements AutoCloseable {

    public AudioClipReader(Context context, MediaSource.Factory mediaSourceFactory, int sampleRateHz, int bitrate, TrackSelectionOverride audioTrack) {
        // Parameters are kept for signature compatibility; see class doc.
    }

    /** Always false in this shim; see class doc. */
    public static boolean supports(MediaItem item) {
        return false;
    }

    public void export(MediaItem item, long startMs, long endMs, Consumer<File> onSuccess, Consumer<Exception> onError) {
        onError.accept(new IOException("Audio clip extraction is not available in the public media3 build"));
    }

    public void readPcm(MediaItem item, long startMs, long endMs, TeeAudioProcessor.AudioBufferSink sink, Runnable onSuccess, Consumer<Exception> onError) {
        onError.accept(new IOException("Audio clip extraction is not available in the public media3 build"));
    }

    @Override
    public void close() {
    }
}
