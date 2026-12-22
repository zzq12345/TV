package androidx.media3.common;

/**
 * Compatibility shim (added for the 5.9.8 port): detects playback
 * completion exactly once per item, new in upstream 5.9.8. Public
 * media3 1.11.2 has no such type.
 *
 * <p>Real implementation of the 5.9.3 PlaybackActivity logic it
 * replaced: {@link #update(Player, Player.Events)} returns true the
 * first time the player is observed in {@link Player#STATE_ENDED}
 * after a relevant event, and re-arms when the player leaves the
 * ended state (new item, seek back, repeat transition) or when
 * {@link #reset()} is called (prepare / preload transition / player
 * replacement).
 *
 * <p>Degradation: the private variant also suppressed completion
 * while disc-menu navigation playback was ongoing. The public
 * {@link Player} exposes no disc-menu state and disc navigation is
 * degraded off in this build (see DiscMenuController), so the ended
 * state alone decides.
 */
public final class PlaybackCompletion {

    private boolean handled;

    /** Re-arms completion detection for the next item. */
    public void reset() {
        handled = false;
    }

    /**
     * Feeds a player event batch. Returns true exactly once when
     * playback has ended and the caller should advance / finish.
     */
    public boolean update(Player player, Player.Events events) {
        if (player == null || events == null) return false;
        if (!events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED,
                Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_TIMELINE_CHANGED)) {
            return false;
        }
        if (player.getPlaybackState() != Player.STATE_ENDED) {
            handled = false;
            return false;
        }
        if (handled) return false;
        handled = true;
        return true;
    }
}
