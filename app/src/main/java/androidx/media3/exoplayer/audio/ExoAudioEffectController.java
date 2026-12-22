package androidx.media3.exoplayer.audio;

import android.content.Context;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioChannelMode;
import androidx.media3.common.audio.AudioEffectParameters;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.ExoPlayer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Compatibility shim: applies {@link AudioEffectParameters} to the
 * Exo PCM path through a real DSP audio processor.
 *
 * <p>Implemented for real in the processor: peaking-biquad equalizer
 * (band frequencies in Hz, levels in millibels), preamp/boost gain,
 * center-channel gain for 5.1/7.1 layouts, stereo balance, channel
 * mode (mono mixdown, stereo downmix, L/R reverse), a stability
 * compressor (envelope-follower dynamic range compression scaled by
 * {@code stability}), and a loudness lift (extra gain + gentle
 * compression) when {@code loudnessEnabled} is set. Output is soft
 * clipped to avoid overflow. PCM 8/16/24/32-bit and float are
 * processed; other encodings pass through untouched.
 *
 * <p>Degradation vs the private variant: the exact DSP voicing
 * (filter Q, compressor curve, loudness model) is an approximation,
 * and a channel-mode change that alters the output channel count only
 * takes effect when the sink next reconfigures the processor (track
 * change / flush), because the public AudioProcessor contract fixes
 * the output format at configure time. {@link #release()} resets to
 * {@link AudioEffectParameters#DEFAULT} and the controller stays
 * usable, matching the app's clear-then-reapply flow.
 */
public final class ExoAudioEffectController {

    private final EffectAudioProcessor processor = new EffectAudioProcessor();

    public ExoAudioEffectController(Context context) {
        // Context kept for parity with the private variant (platform
        // audio effects); the DSP processor needs none of it.
    }

    public AudioProcessor getProcessor() {
        return processor;
    }

    /** Applies parameters; returns false only if they cannot be used. */
    public boolean apply(ExoPlayer player, AudioEffectParameters parameters) {
        if (parameters == null) return false;
        processor.setParameters(parameters);
        return true;
    }

    public void release() {
        processor.setParameters(AudioEffectParameters.DEFAULT);
    }

    private static final class EffectAudioProcessor implements AudioProcessor {

        private volatile AudioEffectParameters parameters = AudioEffectParameters.DEFAULT;
        private AudioFormat inputFormat;
        private AudioFormat outputFormat;
        private ByteBuffer outputBuffer = ByteBuffer.allocate(0).order(ByteOrder.nativeOrder());
        private boolean inputEnded;
        // Per-channel, per-band biquad state: [channel][band][x1,x2,y1,y2].
        private float[][][] eqState = new float[0][0][0];
        private double[][] eqCoefficients = new double[0][0];
        private float compressorEnvelope;

        void setParameters(AudioEffectParameters parameters) {
            this.parameters = parameters;
            eqCoefficients = new double[0][0];
        }

        @Override
        public AudioFormat configure(AudioFormat inputAudioFormat) {
            inputFormat = inputAudioFormat;
            int outputChannels = isSupportedEncoding(inputAudioFormat.encoding)
                    ? outputChannelCount(inputAudioFormat.channelCount, parameters.channelMode)
                    : inputAudioFormat.channelCount;
            outputFormat = new AudioFormat(
                    inputAudioFormat.sampleRate, outputChannels, inputAudioFormat.encoding);
            eqState = new float[outputChannels][0][0];
            eqCoefficients = new double[0][0];
            compressorEnvelope = 0;
            return outputFormat;
        }

        @Override
        public boolean isActive() {
            // Always active so parameter changes apply without waiting
            // for the sink to rebuild the processor chain.
            return true;
        }

        @Override
        public void queueInput(ByteBuffer buffer) {
            if (!buffer.hasRemaining() || inputFormat == null) return;
            AudioEffectParameters params = parameters;
            if (!isSupportedEncoding(inputFormat.encoding) || isBypass(params)) {
                appendOutput(buffer.duplicate());
                buffer.position(buffer.limit());
                return;
            }
            process(buffer, params);
        }

        @Override
        public void queueEndOfStream() {
            inputEnded = true;
        }

        @Override
        public ByteBuffer getOutput() {
            ByteBuffer output = outputBuffer;
            outputBuffer = ByteBuffer.allocate(0).order(ByteOrder.nativeOrder());
            output.flip();
            return output;
        }

        @Override
        public boolean isEnded() {
            return inputEnded && outputBuffer.position() == 0;
        }

        @Override
        public void flush(StreamMetadata streamMetadata) {
            outputBuffer.clear();
            inputEnded = false;
            eqState = new float[outputFormat == null ? 0 : outputFormat.channelCount][0][0];
            compressorEnvelope = 0;
        }

        /** No-arg flush kept for older sink call sites. */
        public void flush() {
            flush(new StreamMetadata(0) /* public StreamMetadata ctor is (long); no second field */);
        }

        @Override
        public void reset() {
            flush(new StreamMetadata(0) /* public StreamMetadata ctor is (long); no second field */);
            inputFormat = null;
            outputFormat = null;
        }

        private boolean isBypass(AudioEffectParameters params) {
            return params.equals(AudioEffectParameters.DEFAULT)
                    && outputFormat != null
                    && outputFormat.channelCount == inputFormat.channelCount;
        }

        private void process(ByteBuffer buffer, AudioEffectParameters params) {
            int inChannels = inputFormat.channelCount;
            int outChannels = outputFormat.channelCount;
            int bytesPerSample = inputFormat.bytesPerFrame / Math.max(1, inChannels);
            int frames = buffer.remaining() / inputFormat.bytesPerFrame;
            ensureEqState(outChannels, params);
            float gain = (float) Math.pow(10.0,
                    (params.preampMillibels + params.boostMillibels) / 2000.0);
            if (params.loudnessEnabled) gain *= 1.26f; // +2 dB loudness lift
            float centerGain = (float) Math.pow(10.0, params.centerGainMillibels / 2000.0);
            float balance = Math.max(-1f, Math.min(1f, params.balance));
            float leftGain = balance > 0 ? 1f - balance : 1f;
            float rightGain = balance < 0 ? 1f + balance : 1f;
            float[] in = new float[inChannels];
            float[] out = new float[outChannels];
            ByteBuffer result = ByteBuffer.allocate(frames * outputFormat.bytesPerFrame)
                    .order(ByteOrder.nativeOrder());
            for (int frame = 0; frame < frames; frame++) {
                for (int channel = 0; channel < inChannels; channel++) {
                    in[channel] = readSample(buffer, inputFormat.encoding);
                }
                mixChannels(in, out, params.channelMode);
                for (int channel = 0; channel < outChannels; channel++) {
                    float sample = out[channel] * gain;
                    if (channel == 2 && (inChannels == 6 || inChannels == 8)) sample *= centerGain;
                    if (outChannels >= 2 && channel == 0) sample *= leftGain;
                    if (outChannels >= 2 && channel == 1) sample *= rightGain;
                    sample = applyEqualizer(channel, sample);
                    out[channel] = sample;
                }
                applyCompressor(out, params);
                for (int channel = 0; channel < outChannels; channel++) {
                    writeSample(result, softClip(out[channel]), outputFormat.encoding);
                }
            }
            result.flip();
            appendOutput(result);
        }

        private static void mixChannels(float[] in, float[] out, int channelMode) {
            int inChannels = in.length;
            int outChannels = out.length;
            if (outChannels == 1) {
                float sum = 0;
                for (float sample : in) sum += sample;
                out[0] = inChannels == 0 ? 0 : sum / inChannels;
                return;
            }
            if (outChannels == 2 && inChannels > 2) {
                // Simple 5.1/7.1 downmix: front + center + surrounds.
                float center = inChannels > 2 ? in[2] * 0.707f : 0;
                float leftSurround = inChannels > 4 ? in[4] * 0.707f : 0;
                float rightSurround = inChannels > 5 ? in[5] * 0.707f : 0;
                out[0] = in[0] + center + leftSurround;
                out[1] = in[1] + center + rightSurround;
                return;
            }
            for (int channel = 0; channel < outChannels; channel++) {
                out[channel] = channel < inChannels ? in[channel] : 0;
            }
            if (channelMode == AudioChannelMode.REVERSE && outChannels >= 2) {
                float swap = out[0];
                out[0] = out[1];
                out[1] = swap;
            }
        }

        private void ensureEqState(int channels, AudioEffectParameters params) {
            int bands = Math.min(params.equalizerFrequencies.length, params.equalizerLevels.length);
            if (eqState.length == channels && eqCoefficients.length == bands
                    && (bands == 0 || eqState[0].length == bands)) {
                return;
            }
            eqState = new float[channels][bands][4];
            eqCoefficients = new double[bands][5];
            for (int band = 0; band < bands; band++) {
                double frequency = Math.max(20, Math.min(
                        inputFormat.sampleRate / 2.0 - 100, params.equalizerFrequencies[band]));
                double gainDb = params.equalizerLevels[band] / 100.0;
                double amplitude = Math.pow(10.0, gainDb / 40.0);
                double omega = 2 * Math.PI * frequency / inputFormat.sampleRate;
                double alpha = Math.sin(omega) / (2 * 1.0); // Q = 1
                double cos = Math.cos(omega);
                double a0 = 1 + alpha / amplitude;
                eqCoefficients[band][0] = (1 + alpha * amplitude) / a0; // b0
                eqCoefficients[band][1] = -2 * cos / a0; // b1
                eqCoefficients[band][2] = (1 - alpha * amplitude) / a0; // b2
                eqCoefficients[band][3] = -2 * cos / a0; // a1
                eqCoefficients[band][4] = (1 - alpha / amplitude) / a0; // a2
            }
        }

        private float applyEqualizer(int channel, float sample) {
            float value = sample;
            for (int band = 0; band < eqCoefficients.length; band++) {
                double[] c = eqCoefficients[band];
                float[] state = eqState[channel][band];
                double filtered = c[0] * value + c[1] * state[0] + c[2] * state[1]
                        - c[3] * state[2] - c[4] * state[3];
                state[1] = state[0];
                state[0] = value;
                state[3] = state[2];
                state[2] = (float) filtered;
                value = (float) filtered;
            }
            return value;
        }

        private void applyCompressor(float[] out, AudioEffectParameters params) {
            float amount = Math.max(0f, Math.min(1f, params.stability));
            if (params.loudnessEnabled) amount = Math.max(amount, 0.3f);
            if (amount <= 0) return;
            float peak = 0;
            for (float sample : out) peak = Math.max(peak, Math.abs(sample));
            float attack = 0.01f;
            float release = 0.001f;
            compressorEnvelope += (peak - compressorEnvelope)
                    * (peak > compressorEnvelope ? attack : release);
            float threshold = 0.7f - 0.4f * amount;
            if (compressorEnvelope <= threshold) return;
            float ratio = 1f + 3f * amount;
            float target = threshold + (compressorEnvelope - threshold) / ratio;
            float scale = target / compressorEnvelope;
            for (int channel = 0; channel < out.length; channel++) out[channel] *= scale;
        }

        private static float softClip(float sample) {
            float magnitude = Math.abs(sample);
            if (magnitude <= 0.9f) return sample;
            float clipped = 0.9f + 0.1f * (1f - (float) Math.exp(-(magnitude - 0.9f) / 0.1f));
            return sample < 0 ? -clipped : clipped;
        }

        private void appendOutput(ByteBuffer data) {
            if (outputBuffer.position() == 0 && outputBuffer.capacity() >= data.remaining()) {
                outputBuffer.put(data);
                return;
            }
            ByteBuffer grown = ByteBuffer.allocate(outputBuffer.position() + data.remaining())
                    .order(ByteOrder.nativeOrder());
            outputBuffer.flip();
            grown.put(outputBuffer);
            grown.put(data);
            outputBuffer = grown;
        }

        private static int outputChannelCount(int inputChannels, int channelMode) {
            return switch (AudioChannelMode.clamp(channelMode)) {
                case AudioChannelMode.MONO -> 1;
                case AudioChannelMode.STEREO -> Math.min(2, Math.max(1, inputChannels));
                default -> inputChannels;
            };
        }

        private static boolean isSupportedEncoding(int encoding) {
            return encoding == C.ENCODING_PCM_8BIT || encoding == C.ENCODING_PCM_16BIT
                    || encoding == C.ENCODING_PCM_24BIT || encoding == C.ENCODING_PCM_32BIT
                    || encoding == C.ENCODING_PCM_FLOAT;
        }

        private static float readSample(ByteBuffer buffer, int encoding) {
            return switch (encoding) {
                case C.ENCODING_PCM_8BIT -> (buffer.get() & 0xFF) / 128f - 1f;
                case C.ENCODING_PCM_16BIT -> buffer.getShort() / 32768f;
                case C.ENCODING_PCM_24BIT -> {
                    int value = (buffer.get() & 0xFF) | ((buffer.get() & 0xFF) << 8)
                            | (buffer.get() << 16);
                    yield value / 8388608f;
                }
                case C.ENCODING_PCM_32BIT -> buffer.getInt() / 2147483648f;
                case C.ENCODING_PCM_FLOAT -> buffer.getFloat();
                default -> 0f;
            };
        }

        private static void writeSample(ByteBuffer buffer, float sample, int encoding) {
            switch (encoding) {
                case C.ENCODING_PCM_8BIT -> buffer.put((byte) Math.round((sample + 1f) * 127.5f));
                case C.ENCODING_PCM_16BIT -> buffer.putShort((short) Math.round(sample * 32767f));
                case C.ENCODING_PCM_24BIT -> {
                    int value = Math.round(sample * 8388607f);
                    buffer.put((byte) value);
                    buffer.put((byte) (value >> 8));
                    buffer.put((byte) (value >> 16));
                }
                case C.ENCODING_PCM_32BIT -> buffer.putInt(Math.round(sample * 2147483647f));
                case C.ENCODING_PCM_FLOAT -> buffer.putFloat(sample);
                default -> {
                }
            }
        }
    }
}
