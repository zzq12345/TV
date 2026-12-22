package androidx.media3.common.audio;

import androidx.annotation.Nullable;
import androidx.media3.common.audio.AudioProcessor.AudioFormat;

/**
 * Compatibility shim: source of captured playback PCM for realtime
 * audio translation, as consumed by AudioSubtitleTranslation.
 *
 * <p>Contract: {@link #capture(Object)} with a non-null token starts a
 * capture session (false if capture is unavailable, e.g. passthrough
 * output); {@code capture(null)} stops it. While capturing,
 * {@link #stream()} returns the current stream once its format and
 * period are known; a new generation object signals a discontinuity
 * (seek / track change) requiring a fresh translation session.
 * {@link #drain(Runnable)} runs the callback once already-captured PCM
 * has been delivered, used to finish translation at end of playback.
 */
public interface AudioPcmSource {

    boolean capture(@Nullable Object token);

    void drain(Runnable onDrained);

    @Nullable
    Stream stream();

    /** One continuous captured stream within a capture session. */
    interface Stream {

        TimedPcmBuffer queue();

        /** Identity object; changes when the stream is discontinuous. */
        Object generation();

        /** Timeline period UID this stream belongs to. */
        Object periodUid();

        AudioFormat format();
    }
}
