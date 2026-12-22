package androidx.media3.common.audio;

import androidx.annotation.Nullable;
import androidx.media3.common.audio.AudioProcessor.AudioFormat;

import java.nio.ByteBuffer;

/**
 * Compatibility shim: adapts an engine {@link PlaybackPcmCapture} tap
 * to the {@link AudioPcmSource} contract by buffering captured PCM in
 * a {@link TimedPcmBuffer} per capture session.
 *
 * <p>Real implementation of the buffering/session logic. Degradation is
 * explicit and confined to the tap: if the underlying capture cannot
 * start (passthrough/tunneling output, or the producer batch has not
 * landed yet), {@link #capture(Object)} returns false and
 * AudioSubtitleTranslation reports the PCM error to the user rather
 * than hanging. Playback itself is never affected.
 */
public final class BufferedPlaybackPcmCapture implements AudioPcmSource, PlaybackPcmCapture.Sink {

    private final PlaybackPcmCapture capture;

    @Nullable private Object token;
    @Nullable private TimedPcmBuffer queue;
    @Nullable private StreamImpl stream;

    public BufferedPlaybackPcmCapture(PlaybackPcmCapture capture) {
        this.capture = capture;
    }

    @Override
    public synchronized boolean capture(@Nullable Object token) {
        if (token == null) {
            Object previous = this.token;
            this.token = null;
            this.queue = null;
            this.stream = null;
            if (previous != null) capture.stopCapture(previous);
            return true;
        }
        if (token == this.token) return true;
        this.token = token;
        this.queue = new TimedPcmBuffer(token);
        this.stream = null;
        if (!capture.startCapture(token, this)) {
            this.token = null;
            this.queue = null;
            return false;
        }
        return true;
    }

    @Override
    public void drain(Runnable onDrained) {
        capture.drain(onDrained);
    }

    @Override
    @Nullable
    public synchronized Stream stream() {
        return stream;
    }

    // PlaybackPcmCapture.Sink

    @Override
    public synchronized void onStream(Object generation, Object periodUid, AudioFormat format) {
        if (token == null || queue == null) return;
        stream = new StreamImpl(queue, generation, periodUid, format);
    }

    @Override
    public void onPcm(ByteBuffer pcm, long framePosition, AudioFormat format, long baseTimeUs) {
        TimedPcmBuffer current;
        synchronized (this) {
            current = queue;
        }
        if (current != null) current.offer(pcm, framePosition, format, baseTimeUs);
    }

    private record StreamImpl(TimedPcmBuffer queue, Object generation, Object periodUid,
                              AudioFormat format) implements Stream {
    }
}
