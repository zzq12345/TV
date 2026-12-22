package androidx.media3.common.audio;

import androidx.media3.common.audio.AudioProcessor.AudioFormat;

import java.nio.ByteBuffer;

/**
 * Compatibility shim: engine-side playback PCM tap.
 *
 * <p>Implemented by the Exo capturing audio processor and by the mpv
 * player in the private variant. In this hybrid build those producers
 * arrive in later batches (exoplayer CapturingAudioProcessor shim /
 * NewTV2 mpv AAR); until then {@link BufferedPlaybackPcmCapture} wraps
 * whatever tap exists and reports capture failure explicitly, which
 * AudioSubtitleTranslation surfaces as the PCM-unavailable error
 * instead of silently producing no translation.
 *
 * <p>Status set is exactly what AudioSubtitleTranslation.getOutputError
 * switches on.
 */
public interface PlaybackPcmCapture {

    enum Status {
        /** PCM capture is available. */
        AVAILABLE,
        /** Output format not known yet; retry shortly. */
        PENDING,
        /** Bitstream passthrough: no PCM to capture. */
        PASSTHROUGH,
        /** Tunneled playback: no PCM to capture. */
        TUNNELING,
        /** Native capture runtime (mpv) is unavailable. */
        NATIVE_CAPTURE_UNAVAILABLE,
        /** Output encoding cannot be captured as PCM. */
        UNSUPPORTED_OUTPUT
    }

    Status getStatus();

    /**
     * Starts delivering captured PCM to {@code sink} for the session
     * identified by {@code token}. Returns false if capture cannot
     * start (see {@link #getStatus()} for the reason).
     */
    boolean startCapture(Object token, Sink sink);

    /** Stops the capture session identified by {@code token}. */
    void stopCapture(Object token);

    /** Runs {@code onDrained} once captured PCM has been delivered. */
    void drain(Runnable onDrained);

    interface Sink {

        /**
         * A (new) continuous stream started. A fresh {@code generation}
         * object must be supplied whenever continuity breaks.
         */
        void onStream(Object generation, Object periodUid, AudioFormat format);

        /**
         * Captured PCM starting at {@code framePosition} frames into
         * the stream (frame 0 = {@code baseTimeUs} on the media
         * timeline). The buffer is only valid for this call.
         */
        void onPcm(ByteBuffer pcm, long framePosition, AudioFormat format, long baseTimeUs);
    }
}
