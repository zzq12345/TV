package androidx.media3.common.util;

import androidx.annotation.Nullable;

/**
 * Compatibility shim (added for the 5.9.8 port): playback made no
 * progress for too long, new in upstream 5.9.8. Public media3
 * 1.11.2 has no such type.
 *
 * <p>Degradation: nothing in this build throws it (the private
 * variant's stuck detection lived inside its ExoPlayer). The type
 * and {@link #stuckType} exist so ExoErrorMessageProvider's
 * timeout-message mapping compiles and would work if a producer
 * appears; preparation timeouts are handled app-side by
 * PlaybackPreparationTimeout instead.
 */
public final class StuckPlayerException extends RuntimeException {

    /** Buffering with no loading progress. */
    public static final int STUCK_BUFFERING_NO_PROGRESS = 0;
    /** Playing with no position progress. */
    public static final int STUCK_PLAYING_NO_PROGRESS = 1;

    public final int stuckType;

    public StuckPlayerException(int stuckType) {
        this(stuckType, null);
    }

    public StuckPlayerException(int stuckType, @Nullable String message) {
        super(message);
        this.stuckType = stuckType;
    }
}
