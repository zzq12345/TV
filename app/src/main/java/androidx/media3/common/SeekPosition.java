package androidx.media3.common;

/**
 * Compatibility shim (added for the 5.9.8 port): seek target
 * resolution, new in upstream 5.9.8. Public media3 1.11.2 has no such
 * type; the arithmetic is the 5.9.3 ExoCommand logic it replaced.
 */
public final class SeekPosition {

    public enum Mode {
        ABSOLUTE,
        ABSOLUTE_PERCENT,
        RELATIVE,
        RELATIVE_PERCENT
    }

    private SeekPosition() {
    }

    /**
     * Resolves a seek target in milliseconds. {@code value} is
     * milliseconds for ABSOLUTE/RELATIVE (a negative ABSOLUTE value
     * counts back from the end) and percent for the *_PERCENT modes.
     * Returns {@link C#TIME_UNSET} when the target cannot be resolved
     * (unknown position, or a percent/from-end target with unknown
     * duration); otherwise clamps into [0, duration].
     */
    public static long resolveMs(long currentPositionMs, long durationMs, Mode mode, double value) {
        if (currentPositionMs == C.TIME_UNSET) return C.TIME_UNSET;
        boolean percent = mode == Mode.ABSOLUTE_PERCENT || mode == Mode.RELATIVE_PERCENT;
        if (durationMs == C.TIME_UNSET && (percent || mode == Mode.ABSOLUTE && value < 0)) return C.TIME_UNSET;
        double target = switch (mode) {
            case ABSOLUTE -> value < 0 ? durationMs + value : value;
            case ABSOLUTE_PERCENT -> durationMs * value / 100;
            case RELATIVE_PERCENT -> currentPositionMs + durationMs * value / 100;
            case RELATIVE -> currentPositionMs + value;
        };
        if (!Double.isFinite(target) || target <= Long.MIN_VALUE || target >= Long.MAX_VALUE) return C.TIME_UNSET;
        long result = Math.max(0, Math.round(target));
        return durationMs == C.TIME_UNSET ? result : Math.min(durationMs, result);
    }

    /** Position shifted by {@code deltaMs}, clamped into [0, duration]. */
    public static long offsetMs(long positionMs, long durationMs, long deltaMs) {
        long result = Math.max(0, positionMs + deltaMs);
        return durationMs == C.TIME_UNSET || durationMs < 0 ? result : Math.min(durationMs, result);
    }
}
