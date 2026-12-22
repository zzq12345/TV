package androidx.media3.common;

/**
 * Compatibility shim for FongMi's unpublished media3 variant.
 * Persisted by {@link #name()} in PlayerSetting, so constant names and
 * declaration order must not change.
 */
public enum DecoderMode {
    AUTO,
    HARDWARE,
    SOFTWARE,
    FFMPEG
}
