package androidx.media3.common.audio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Compatibility shim (added for the 5.9.8 port): 16-bit PCM buffer
 * helpers, new in upstream 5.9.8. Public media3 1.11.2 has no such
 * type.
 *
 * <p>Real implementation: {@link #downmixStereo} averages
 * little-endian stereo frames into mono, and {@link #slice}
 * returns the frame-aligned byte range for a millisecond window.
 * Both return buffers positioned at 0 with little-endian order and
 * never modify the input buffer's position.
 */
public final class Pcm16AudioBuffers {

    private static final int BYTES_PER_SAMPLE = 2;

    private Pcm16AudioBuffers() {
    }

    /**
     * Downmixes little-endian stereo PCM to mono by averaging each
     * frame's channels.
     *
     * @throws IllegalArgumentException if the sample rate is not
     *     positive or the buffer does not hold whole stereo frames.
     */
    public static ByteBuffer downmixStereo(ByteBuffer stereo, int sampleRate) {
        if (sampleRate <= 0) throw new IllegalArgumentException("Invalid sample rate");
        ByteBuffer input = stereo.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int frameBytes = BYTES_PER_SAMPLE * 2;
        if (input.remaining() % frameBytes != 0) {
            throw new IllegalArgumentException("Incomplete stereo frame");
        }
        ByteBuffer mono = ByteBuffer.allocate(input.remaining() / 2)
                .order(ByteOrder.LITTLE_ENDIAN);
        while (input.hasRemaining()) {
            int left = input.getShort();
            int right = input.getShort();
            mono.putShort((short) ((left + right) / 2));
        }
        mono.flip();
        return mono;
    }

    /**
     * Returns the PCM bytes for [startMs, endMs) of a 16-bit stream
     * with the given sample rate and channel count, clamped to the
     * buffer. An empty buffer is returned for windows outside the
     * data.
     */
    public static ByteBuffer slice(ByteBuffer data, int sampleRate, int channels,
                                   long startMs, long endMs) {
        ByteBuffer input = data.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        if (sampleRate <= 0 || channels <= 0 || endMs <= startMs) {
            return ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);
        }
        int frameBytes = BYTES_PER_SAMPLE * channels;
        long startFrame = Math.max(0, startMs) * sampleRate / 1000;
        long endFrame = endMs == Long.MAX_VALUE
                ? Long.MAX_VALUE / frameBytes
                : Math.max(0, endMs) * sampleRate / 1000;
        long startByte = Math.min(input.remaining(), startFrame * frameBytes);
        long endByte = Math.min(input.remaining(), endFrame * frameBytes);
        // Keep whole frames only.
        startByte -= startByte % frameBytes;
        endByte -= endByte % frameBytes;
        if (endByte <= startByte) return ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);
        input.position((int) startByte);
        input.limit((int) endByte);
        ByteBuffer result = ByteBuffer.allocate((int) (endByte - startByte))
                .order(ByteOrder.LITTLE_ENDIAN);
        result.put(input);
        result.flip();
        return result;
    }
}
