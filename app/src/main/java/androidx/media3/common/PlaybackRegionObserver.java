package androidx.media3.common;

import android.os.Handler;

import androidx.media3.common.util.Clock;

import java.util.List;
import java.util.function.Predicate;

/**
 * Compatibility shim (added for the 5.9.8 port): watches playback
 * position and reports entry into caller-supplied regions (opening /
 * ending skip segments), new in upstream 5.9.8. Public media3
 * 1.11.2 has no such type.
 *
 * <p>Real implementation: polls the player on its application
 * looper while observing and also checks on position
 * discontinuities / play-state changes. The callback fires when
 * the position is inside a region while playing. Returning true
 * suppresses re-firing until the position leaves the region (the
 * usual case: the callback seeks past it); returning false retries
 * on the next poll, matching the 5.9.3 skip-segment retry when a
 * skip-to-end could not be performed yet.
 */
public final class PlaybackRegionObserver<T> implements AutoCloseable {

    private static final long POLL_INTERVAL_MS = 200;

    /** A [startMs, endMs) region; endMs may be {@link C#TIME_UNSET} (to the end). */
    public static final class Region<T> {

        public final long startMs;
        public final long endMs;
        public final T value;

        public Region(long startMs, long endMs, T value) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.value = value;
        }

        boolean contains(long positionMs) {
            return positionMs >= startMs && (endMs == C.TIME_UNSET || positionMs < endMs);
        }
    }

    private final Player player;
    private final Clock clock;
    private final List<Region<T>> regions;
    private final Predicate<T> callback;
    private final Handler handler;
    private final Runnable poll = this::check;
    private final Player.Listener listener = new Player.Listener() {
        @Override
        public void onPositionDiscontinuity(Player.PositionInfo oldPosition,
                                            Player.PositionInfo newPosition, int reason) {
            check();
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            check();
        }

        @Override
        public void onPlaybackStateChanged(int playbackState) {
            check();
        }
    };

    private Region<T> firedRegion;
    private boolean closed;

    public PlaybackRegionObserver(Player player, Clock clock, List<Region<T>> regions,
                                  Predicate<T> callback) {
        this.player = player;
        this.clock = clock;
        this.regions = regions == null ? List.of() : List.copyOf(regions);
        this.callback = callback;
        this.handler = new Handler(player.getApplicationLooper());
        player.addListener(listener);
        schedule();
    }

    /** True while this observer is bound to {@code player} and not closed. */
    public boolean isObserving(Player player) {
        return !closed && this.player == player;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        handler.removeCallbacks(poll);
        player.removeListener(listener);
    }

    private void schedule() {
        if (closed) return;
        handler.removeCallbacks(poll);
        handler.postDelayed(poll, POLL_INTERVAL_MS);
    }

    private void check() {
        if (closed) return;
        try {
            if (!player.isPlaying()) return;
            long positionMs = player.getCurrentPosition();
            Region<T> active = null;
            for (Region<T> region : regions) {
                if (region.contains(positionMs)) {
                    active = region;
                    break;
                }
            }
            if (active == null) {
                firedRegion = null;
                return;
            }
            if (active == firedRegion) return;
            if (callback.test(active.value)) firedRegion = active;
        } finally {
            schedule();
        }
    }
}
