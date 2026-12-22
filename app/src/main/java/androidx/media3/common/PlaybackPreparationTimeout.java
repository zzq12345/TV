package androidx.media3.common;

import android.os.Handler;

import androidx.annotation.Nullable;
import androidx.media3.common.util.Clock;

/**
 * Compatibility shim (added for the 5.9.8 port): startup preparation
 * timeout, new in upstream 5.9.8. Public media3 1.11.2 has no such
 * type; this reproduces the 5.9.3 app behaviour (a delayed runnable
 * on the main handler, cancelled once playback is ready or ended).
 */
public final class PlaybackPreparationTimeout {

    @Nullable private Handler handler;
    @Nullable private Runnable pending;
    @Nullable private Player player;

    private final Player.Listener listener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY || state == Player.STATE_ENDED) cancel();
        }
    };

    public PlaybackPreparationTimeout(Clock clock) {
        // The clock is accepted for upstream parity; scheduling uses
        // the player's application looper handler.
    }

    public synchronized void start(Player player, long timeoutMs, Runnable onTimeout) {
        cancelLocked();
        if (timeoutMs <= 0) return;
        this.player = player;
        handler = new Handler(player.getApplicationLooper());
        pending = () -> {
            synchronized (PlaybackPreparationTimeout.this) {
                pending = null;
                detachLocked();
            }
            onTimeout.run();
        };
        player.addListener(listener);
        handler.postDelayed(pending, timeoutMs);
    }

    public synchronized void cancel() {
        cancelLocked();
    }

    private void cancelLocked() {
        if (handler != null && pending != null) handler.removeCallbacks(pending);
        pending = null;
        detachLocked();
    }

    private void detachLocked() {
        if (player != null) player.removeListener(listener);
        player = null;
        handler = null;
    }
}
