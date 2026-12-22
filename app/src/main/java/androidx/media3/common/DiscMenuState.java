package androidx.media3.common;

import java.util.Objects;

/**
 * Compatibility shim: immutable value object describing disc-menu state.
 * NOTE: the numeric values of PHASE_* / AVAILABILITY_* are inferred from
 * call-site comparisons only; the private variant's exact values are
 * unverified. Call sites only compare against these constants, never
 * persist them, so internal consistency is what matters here.
 */
public final class DiscMenuState {

    public static final int PHASE_IDLE = 0;
    public static final int PHASE_OPENING = 1;
    public static final int PHASE_ACTIVE = 2;

    public static final int AVAILABILITY_UNAVAILABLE = 0;
    public static final int AVAILABILITY_AVAILABLE = 1;

    public static final DiscMenuState EMPTY = new DiscMenuState(PHASE_IDLE, AVAILABILITY_UNAVAILABLE, false);

    public final int phase;
    public final int availability;
    public final boolean navigationPlaybackOngoing;

    public DiscMenuState(int phase, int availability, boolean navigationPlaybackOngoing) {
        this.phase = phase;
        this.availability = availability;
        this.navigationPlaybackOngoing = navigationPlaybackOngoing;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof DiscMenuState that)) return false;
        return phase == that.phase && availability == that.availability
                && navigationPlaybackOngoing == that.navigationPlaybackOngoing;
    }

    @Override
    public int hashCode() {
        return Objects.hash(phase, availability, navigationPlaybackOngoing);
    }

    @Override
    public String toString() {
        return "DiscMenuState{phase=" + phase + ", availability=" + availability
                + ", navigationPlaybackOngoing=" + navigationPlaybackOngoing + '}';
    }
}
