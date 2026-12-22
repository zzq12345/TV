package androidx.media3.common.audio;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor.AudioFormat;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import androidx.media3.common.util.TimestampConsumer;

/**
 * Compatibility shim: bounded queue of timestamped PCM chunks feeding
 * realtime audio translation.
 *
 * <p>Real implementation: producers {@link #offer} PCM with its frame
 * position in the stream; consumers peek/remove {@link Chunk}s whose
 * start/end times are derived from frame position and sample rate.
 * Overflow drops the oldest chunks and latches {@link #hasOverflowed()}
 * so the consumer can fail the session instead of translating stale
 * audio (RealtimeAudioTranslation treats overflow as fatal).
 *
 * <p>{@link #token} identifies the capture session that owns this
 * buffer; AudioSubtitleTranslation compares it against its capture
 * token to reject queues from a previous session.
 */
public final class TimedPcmBuffer {

    /** ~30 s of 48 kHz stereo 16-bit PCM; far above the consumer's lead. */
    private static final int MAX_BUFFERED_BYTES = 6 * 1024 * 1024;

    public final Object token;

    private final ArrayDeque<Chunk> chunks = new ArrayDeque<>();
    private int bufferedBytes;
    private boolean overflowed;
    private TimestampConsumer inputListener;

    public TimedPcmBuffer(Object token) {
        this.token = token;
    }

    /**
     * Queues PCM starting at {@code framePosition} frames into the
     * stream, where frame 0 corresponds to {@code baseTimeUs} on the
     * media timeline. The buffer is copied; the caller's buffer position
     * is not modified.
     */
    public void offer(ByteBuffer pcm, long framePosition, AudioFormat format, long baseTimeUs) {
        int length = pcm.remaining();
        if (length == 0 || format.sampleRate <= 0 || format.bytesPerFrame <= 0) return;
        byte[] copy = new byte[length];
        pcm.duplicate().get(copy);
        long startUs = baseTimeUs + framePosition * C.MICROS_PER_SECOND / format.sampleRate;
        long frames = length / format.bytesPerFrame;
        long endUs = startUs + frames * C.MICROS_PER_SECOND / format.sampleRate;
        TimestampConsumer listener;
        long firstEndUs;
        synchronized (this) {
            chunks.addLast(new Chunk(copy, startUs, endUs));
            bufferedBytes += length;
            while (bufferedBytes > MAX_BUFFERED_BYTES && chunks.size() > 1) {
                bufferedBytes -= chunks.removeFirst().pcm().length;
                overflowed = true;
            }
            listener = inputListener;
            Chunk first = chunks.peekFirst();
            firstEndUs = first == null ? endUs : first.endUs();
        }
        if (listener != null) listener.onTimestamp(firstEndUs);
    }

    /** Oldest queued chunk without removing it, or null if empty. */
    public synchronized Chunk peek() {
        return chunks.peekFirst();
    }

    /** Removes the oldest queued chunk, if any. */
    public synchronized void remove() {
        Chunk removed = chunks.pollFirst();
        if (removed != null) bufferedBytes -= removed.pcm().length;
    }

    public synchronized boolean hasOverflowed() {
        return overflowed;
    }

    /**
     * Registers the single input listener, notified (outside the lock)
     * with the oldest chunk's end time whenever PCM is offered.
     */
    public synchronized void setInputListener(TimestampConsumer listener) {
        inputListener = listener;
    }

    public synchronized void clearInputListener(TimestampConsumer listener) {
        if (inputListener == listener) inputListener = null;
    }

    /** One contiguous PCM segment on the media timeline. */
    public record Chunk(byte[] pcm, long startUs, long endUs) {
    }
}
