package androidx.media3.common.audio;

import androidx.annotation.IntDef;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Compatibility shim: channel-mix mode constants and pure logic helpers.
 *
 * Semantics inferred from call sites (AudioSetting / AudioSettingPanel /
 * AudioEffectConfig):
 * - AUTO keeps the source layout; balance may still apply on top of it.
 * - STEREO downmixes multichannel to stereo (only offered when the source
 *   has more than 2 channels).
 * - MONO mixes down to mono; balance is meaningless in this mode.
 * - REVERSE swaps left/right.
 * Values are persisted as ints ("audio_channel_mode"); the declaration
 * order AUTO/STEREO/MONO/REVERSE matches the panel's chip order. The exact
 * numeric values of the private variant are unverified, but since the
 * custom build owns its preferences this only matters if sharing prefs
 * with the official build.
 */
public final class AudioChannelMode {

    public static final int AUTO = 0;
    public static final int STEREO = 1;
    public static final int MONO = 2;
    public static final int REVERSE = 3;

    @Retention(RetentionPolicy.SOURCE)
    @IntDef({AUTO, STEREO, MONO, REVERSE})
    public @interface Mode {
    }

    private AudioChannelMode() {
    }

    /** Clamps an arbitrary stored value into the valid mode range. */
    public static int clamp(int mode) {
        return mode >= AUTO && mode <= REVERSE ? mode : AUTO;
    }

    public static boolean isAuto(int mode) {
        return clamp(mode) == AUTO;
    }

    /** Whether channel mixing is possible at all for this channel count. */
    public static boolean isAvailable(int channelCount) {
        return channelCount >= 2;
    }

    /** Whether a specific mode can be applied to this channel count. */
    public static boolean isAvailable(int mode, int channelCount) {
        return switch (clamp(mode)) {
            case AUTO -> true;
            case STEREO -> channelCount > 2;
            case MONO, REVERSE -> channelCount >= 2;
            default -> false;
        };
    }

    /**
     * Resolves a stored mode against the current stream: modes that are not
     * available for the channel count fall back to AUTO.
     */
    public static int resolve(int mode, int channelCount) {
        int clamped = clamp(mode);
        return isAvailable(clamped, channelCount) ? clamped : AUTO;
    }

    /** Balance (L/R gain) only makes sense when output stays stereo-ish. */
    public static boolean canBalance(int mode) {
        return clamp(mode) != MONO;
    }
}
