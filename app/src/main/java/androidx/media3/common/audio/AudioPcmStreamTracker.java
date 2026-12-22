package androidx.media3.common.audio;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;

import java.util.Objects;

/**
 * Compatibility shim (added for the 5.9.8 port): tracks which
 * captured PCM stream generation is usable across seeks, track
 * changes and episode changes, new in upstream 5.9.8. Public
 * media3 1.11.2 has no such type.
 *
 * <p>Real implementation of the generation-blocking logic that
 * lived in AudioSubtitleTranslation in 5.9.3: after a discontinuity
 * (period change, auto transition, skip, or a seek that moved the
 * position) the previously accepted stream generation is blocked
 * until a stream with a new generation arrives. A seek additionally
 * marks {@link #isWaitingForSeek()}: capture stays off while the
 * player is still buffering the seek target and may resume once it
 * is ready, at which point the caller restarts capture and the new
 * generation is accepted through {@link #accept}.
 */
public final class AudioPcmStreamTracker {

    @Nullable private Object blockedGeneration;
    @Nullable private Object lastGeneration;
    private boolean waitingForSeek;

    /** Drops all generation state (translation stopped). */
    public synchronized void clear() {
        blockedGeneration = null;
        lastGeneration = null;
        waitingForSeek = false;
    }

    /** The current stream generation must not be reused (episode / audio track change). */
    public synchronized void requireNewStream() {
        blockedGeneration = lastGeneration;
    }

    /**
     * Records a position discontinuity. Returns true when it breaks
     * PCM continuity and the caller must reset its session (and stop
     * capture first when {@link #isWaitingForSeek()}).
     */
    public synchronized boolean onPositionDiscontinuity(Player.PositionInfo oldPosition,
                                                        Player.PositionInfo newPosition,
                                                        int reason) {
        boolean periodChanged = !Objects.equals(oldPosition.periodUid, newPosition.periodUid);
        boolean seekMoved = reason == Player.DISCONTINUITY_REASON_SEEK
                && oldPosition.positionMs != newPosition.positionMs;
        if (!periodChanged && !seekMoved
                && reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION
                && reason != Player.DISCONTINUITY_REASON_SKIP) {
            return false;
        }
        blockedGeneration = lastGeneration;
        waitingForSeek = seekMoved;
        return true;
    }

    /** True after a seek discontinuity until a new stream generation is accepted. */
    public synchronized boolean isWaitingForSeek() {
        return waitingForSeek;
    }

    /**
     * Whether capture may (re)start in the given playback state.
     * While waiting for a seek to land, capture resumes only once
     * the player is ready again.
     */
    public synchronized boolean canCapture(int playbackState) {
        return !waitingForSeek || playbackState == Player.STATE_READY;
    }

    /**
     * Offers a stream from the capture source. Returns false while
     * its generation is the blocked one; otherwise records it as
     * the current generation and clears the seek wait.
     */
    synchronized boolean accept(AudioPcmSource.Stream stream) {
        Object generation = stream.generation();
        if (blockedGeneration != null && blockedGeneration.equals(generation)) return false;
        lastGeneration = generation;
        blockedGeneration = null;
        waitingForSeek = false;
        return true;
    }
}
