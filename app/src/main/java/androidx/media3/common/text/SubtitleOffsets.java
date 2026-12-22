package androidx.media3.common.text;

import java.util.Objects;

/**
 * Compatibility shim: immutable primary/secondary subtitle time offsets.
 * equals/hashCode are load-bearing: panels use equals() for change
 * detection (PlaybackContentPanel).
 */
public final class SubtitleOffsets {

    public static final SubtitleOffsets ZERO = new SubtitleOffsets(0, 0);

    public final long primaryMs;
    public final long secondaryMs;

    public SubtitleOffsets(long primaryMs, long secondaryMs) {
        this.primaryMs = primaryMs;
        this.secondaryMs = secondaryMs;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof SubtitleOffsets that)) return false;
        return primaryMs == that.primaryMs && secondaryMs == that.secondaryMs;
    }

    @Override
    public int hashCode() {
        return Objects.hash(primaryMs, secondaryMs);
    }

    @Override
    public String toString() {
        return "SubtitleOffsets{primaryMs=" + primaryMs + ", secondaryMs=" + secondaryMs + '}';
    }
}
