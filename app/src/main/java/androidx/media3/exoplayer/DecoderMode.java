package androidx.media3.exoplayer;

import androidx.annotation.Nullable;

/**
 * Compatibility shim: Exo-side decoder mode, mirroring
 * {@link androidx.media3.common.DecoderMode}. Constant names/order match
 * the common enum so conversion is a plain name mapping.
 */
public enum DecoderMode {
    AUTO,
    HARDWARE,
    SOFTWARE,
    FFMPEG;

    public static DecoderMode fromCommonDecoderMode(
            @Nullable androidx.media3.common.DecoderMode mode) {
        if (mode == null) return AUTO;
        return switch (mode) {
            case AUTO -> AUTO;
            case HARDWARE -> HARDWARE;
            case SOFTWARE -> SOFTWARE;
            case FFMPEG -> FFMPEG;
        };
    }

    public androidx.media3.common.DecoderMode toCommonDecoderMode() {
        return switch (this) {
            case AUTO -> androidx.media3.common.DecoderMode.AUTO;
            case HARDWARE -> androidx.media3.common.DecoderMode.HARDWARE;
            case SOFTWARE -> androidx.media3.common.DecoderMode.SOFTWARE;
            case FFMPEG -> androidx.media3.common.DecoderMode.FFMPEG;
        };
    }
}
