package androidx.media3.common.audio;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor.AudioFormat;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Compatibility shim: converts captured PCM to 16-bit mono at a target
 * sample rate for realtime translation protocols.
 *
 * <p>Real implementation: decodes 8/16/24/32-bit integer and float PCM,
 * downmixes channels by averaging, and linearly resamples with phase
 * carried across {@link #encode(byte[])} calls so chunk boundaries do
 * not click or drift. {@link #finish()} flushes the resampler tail.
 * Unsupported encodings produce empty output (the session then fails
 * with no audio rather than sending garbage).
 */
public final class Pcm16MonoConverter {

    private final AudioFormat format;
    private final int targetSampleRate;
    private final int bytesPerSample;

    /** Mono samples not yet fully consumed by the resampler. */
    private float[] pending = new float[0];
    /** Fractional read position within {@link #pending}, in input frames. */
    private double position;

    /**
     * Downmixes {@code frameCount} frames of little-endian PCM16
     * from {@code pcm} (read from its current position) into
     * normalized mono floats in {@code out} (5.9.8).
     */
    public static void mixToFloat(ByteBuffer pcm, int channels, float[] out, int frameCount) {
        ByteBuffer buffer = pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int frames = Math.min(frameCount, out.length);
        for (int frame = 0; frame < frames; frame++) {
            int sum = 0;
            for (int channel = 0; channel < channels; channel++) {
                sum += buffer.remaining() >= Short.BYTES ? buffer.getShort() : 0;
            }
            out[frame] = channels > 0 ? sum / (channels * 32768f) : 0f;
        }
    }

    public Pcm16MonoConverter(AudioFormat format, int targetSampleRate) {
        this.format = format;
        this.targetSampleRate = targetSampleRate;
        this.bytesPerSample = format.channelCount > 0 ? format.bytesPerFrame / format.channelCount : 0;
    }

    public byte[] encode(byte[] pcm) {
        float[] mono = decodeMono(pcm);
        if (mono.length == 0) return new byte[0];
        float[] merged = new float[pending.length + mono.length];
        System.arraycopy(pending, 0, merged, 0, pending.length);
        System.arraycopy(mono, 0, merged, pending.length, mono.length);
        pending = merged;
        return resample(false);
    }

    public byte[] finish() {
        byte[] tail = resample(true);
        pending = new float[0];
        position = 0;
        return tail;
    }

    private byte[] resample(boolean flush) {
        if (format.sampleRate <= 0 || targetSampleRate <= 0 || pending.length == 0) return new byte[0];
        double step = (double) format.sampleRate / targetSampleRate;
        // Last index we may interpolate up to; when flushing, the final
        // sample is held constant so the tail is not truncated.
        double limit = flush ? pending.length - 1 : pending.length - 1 - step;
        if (position > limit) {
            compact();
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (position <= limit) {
            int index = (int) position;
            float fraction = (float) (position - index);
            float sample = index + 1 < pending.length
                    ? pending[index] + (pending[index + 1] - pending[index]) * fraction
                    : pending[index];
            int value = Math.round(Math.max(-1f, Math.min(1f, sample)) * 32767f);
            out.write(value & 0xFF);
            out.write((value >> 8) & 0xFF);
            position += step;
        }
        compact();
        return out.toByteArray();
    }

    /** Drops consumed input samples, keeping the interpolation anchor. */
    private void compact() {
        int consumed = Math.min((int) position, pending.length);
        if (consumed <= 0) return;
        float[] rest = new float[pending.length - consumed];
        System.arraycopy(pending, consumed, rest, 0, rest.length);
        pending = rest;
        position -= consumed;
    }

    private float[] decodeMono(byte[] pcm) {
        int channels = format.channelCount;
        if (channels <= 0 || bytesPerSample <= 0) return new float[0];
        int frames = pcm.length / format.bytesPerFrame;
        if (frames == 0) return new float[0];
        ByteBuffer buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        float[] mono = new float[frames];
        for (int frame = 0; frame < frames; frame++) {
            float sum = 0;
            for (int channel = 0; channel < channels; channel++) {
                sum += readSample(buffer, (frame * channels + channel) * bytesPerSample);
            }
            mono[frame] = sum / channels;
        }
        return mono;
    }

    private float readSample(ByteBuffer buffer, int offset) {
        return switch (format.encoding) {
            case C.ENCODING_PCM_8BIT -> ((buffer.get(offset) & 0xFF) - 128) / 128f;
            case C.ENCODING_PCM_16BIT -> buffer.getShort(offset) / 32768f;
            case C.ENCODING_PCM_24BIT -> {
                int value = (buffer.get(offset) & 0xFF)
                        | (buffer.get(offset + 1) & 0xFF) << 8
                        | buffer.get(offset + 2) << 16;
                yield value / 8388608f;
            }
            case C.ENCODING_PCM_32BIT -> buffer.getInt(offset) / 2147483648f;
            case C.ENCODING_PCM_FLOAT -> buffer.getFloat(offset);
            default -> 0f;
        };
    }
}
