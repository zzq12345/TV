package androidx.media3.common.audio;

import java.util.Arrays;
import java.util.Objects;

/**
 * Compatibility shim: immutable audio-effect parameter bundle produced by
 * AudioEffectConfig and consumed by the Exo/mpv effect controllers.
 * Field set is exactly what the Builder call sites populate; array fields
 * are defensively copied. The consumer side lives in the private AARs, so
 * field names here are our own choice until that layer is rewritten.
 */
public final class AudioEffectParameters {

    public static final AudioEffectParameters DEFAULT = new Builder().build();

    /** Equalizer band center frequencies in Hz, parallel to {@link #equalizerLevels}. */
    public final int[] equalizerFrequencies;
    /** Equalizer band levels in millibels, parallel to {@link #equalizerFrequencies}. */
    public final short[] equalizerLevels;
    /** Stability/compression amount, 0..1. */
    public final float stability;
    public final int boostMillibels;
    public final int preampMillibels;
    public final int centerGainMillibels;
    /** Stereo balance, -1 (full left) .. 1 (full right). */
    public final float balance;
    @AudioChannelMode.Mode
    public final int channelMode;
    public final boolean loudnessEnabled;

    private AudioEffectParameters(Builder builder) {
        this.equalizerFrequencies = builder.equalizerFrequencies.clone();
        this.equalizerLevels = builder.equalizerLevels.clone();
        this.stability = builder.stability;
        this.boostMillibels = builder.boostMillibels;
        this.preampMillibels = builder.preampMillibels;
        this.centerGainMillibels = builder.centerGainMillibels;
        this.balance = builder.balance;
        this.channelMode = AudioChannelMode.clamp(builder.channelMode);
        this.loudnessEnabled = builder.loudnessEnabled;
    }

    /** Center-channel gain only exists on 5.1 / 7.1 layouts. */
    public static boolean isCenterGainAvailable(int channelCount) {
        return channelCount == 6 || channelCount == 8;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof AudioEffectParameters that)) return false;
        return Float.compare(stability, that.stability) == 0
                && boostMillibels == that.boostMillibels
                && preampMillibels == that.preampMillibels
                && centerGainMillibels == that.centerGainMillibels
                && Float.compare(balance, that.balance) == 0
                && channelMode == that.channelMode
                && loudnessEnabled == that.loudnessEnabled
                && Arrays.equals(equalizerFrequencies, that.equalizerFrequencies)
                && Arrays.equals(equalizerLevels, that.equalizerLevels);
    }

    @Override
    public int hashCode() {
        return Objects.hash(Arrays.hashCode(equalizerFrequencies), Arrays.hashCode(equalizerLevels),
                stability, boostMillibels, preampMillibels, centerGainMillibels, balance,
                channelMode, loudnessEnabled);
    }

    public static final class Builder {

        private int[] equalizerFrequencies = new int[0];
        private short[] equalizerLevels = new short[0];
        private float stability;
        private int boostMillibels;
        private int preampMillibels;
        private int centerGainMillibels;
        private float balance;
        private int channelMode = AudioChannelMode.AUTO;
        private boolean loudnessEnabled;

        public Builder setEqualizerBands(int[] frequencies, short[] levels) {
            this.equalizerFrequencies = frequencies == null ? new int[0] : frequencies.clone();
            this.equalizerLevels = levels == null ? new short[0] : levels.clone();
            return this;
        }

        public Builder setStability(float stability) {
            this.stability = stability;
            return this;
        }

        public Builder setBoostMillibels(int boostMillibels) {
            this.boostMillibels = boostMillibels;
            return this;
        }

        public Builder setPreampMillibels(int preampMillibels) {
            this.preampMillibels = preampMillibels;
            return this;
        }

        public Builder setCenterGainMillibels(int centerGainMillibels) {
            this.centerGainMillibels = centerGainMillibels;
            return this;
        }

        public Builder setBalance(float balance) {
            this.balance = balance;
            return this;
        }

        public Builder setChannelMode(@AudioChannelMode.Mode int channelMode) {
            this.channelMode = channelMode;
            return this;
        }

        public Builder setLoudnessEnabled(boolean loudnessEnabled) {
            this.loudnessEnabled = loudnessEnabled;
            return this;
        }

        public AudioEffectParameters build() {
            return new AudioEffectParameters(this);
        }
    }
}
