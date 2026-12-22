package androidx.media3.common;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.media3.common.util.Clock;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;

import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongUnaryOperator;
import com.google.common.base.Supplier;

/**
 * Compatibility shim (added for the 5.9.8 port): catch-up
 * (timeshift) live session, new in upstream 5.9.8. Public media3
 * 1.11.2 has no such type.
 *
 * <p>Real implementation of the 5.9.3 TimeshiftPlayback state
 * machine it replaced, on top of the {@link TimeshiftTimeline}
 * shim: {@link #start} begins sliding the catch-up window once per
 * second (window start from the caller's config, end = now) and
 * notifies {@code onChanged}; {@link #seekTo} maps a
 * window-relative position to an epoch time, resolves a replay
 * source through the caller's resolver and hands it to
 * {@code applySource} on the session looper. Seeks while inactive,
 * or to {@link C#TIME_UNSET} (live edge default position), are
 * forwarded to the caller's forward seek. Resolution failure
 * reports {@code onError} and completes the seek future normally,
 * as the 5.9.3 flow did.
 */
public final class TimeshiftSession<T> {

    private final Handler handler;
    private final Clock clock;
    private final Runnable onChanged;
    private final Consumer<T> applySource;
    private final Runnable onError;
    private final TimeshiftTimeline timeline;
    private final Runnable updateWindow = this::updateWindow;

    private boolean active;
    @Nullable private LongUnaryOperator windowStart;
    @Nullable private Function<Long, ListenableFuture<T>> resolver;
    @Nullable private SettableFuture<Void> pendingSeek;
    @Nullable private ListenableFuture<T> pendingResolve;

    public TimeshiftSession(Looper looper, Clock clock, Runnable onChanged,
                            Consumer<T> applySource, Runnable onError) {
        this.handler = new Handler(looper);
        this.clock = clock;
        this.onChanged = onChanged;
        this.applySource = applySource;
        this.onError = onError;
        this.timeline = new TimeshiftTimeline(clock);
    }

    /**
     * Starts a session for {@code mediaItem}. {@code windowStart}
     * maps the current epoch ms to the earliest catch-up epoch ms;
     * {@code resolver} resolves a replay source for an epoch ms.
     */
    public synchronized void start(MediaItem mediaItem, LongUnaryOperator windowStart,
                                   Function<Long, ListenableFuture<T>> resolver) {
        cancelPendingLocked();
        handler.removeCallbacks(updateWindow);
        this.windowStart = windowStart;
        this.resolver = resolver;
        active = true;
        timeline.start(mediaItem);
        updateWindow();
    }

    public synchronized void clear() {
        boolean wasActive = active;
        active = false;
        windowStart = null;
        resolver = null;
        cancelPendingLocked();
        handler.removeCallbacks(updateWindow);
        timeline.clear();
        if (wasActive) onChanged.run();
    }

    public synchronized boolean isActive() {
        return active;
    }

    public boolean isReplaying() {
        return timeline.isReplaying();
    }

    /**
     * The source is being restarted (engine switch / replay). While
     * replaying, returns the offset into the catch-up stream to
     * resume from, derived from the window-relative
     * {@code sourcePositionMs}; at the live edge returns
     * {@link C#TIME_UNSET} so the caller uses the live default
     * position.
     */
    public long onSourceRestart(long sourcePositionMs) {
        long replayEpochMs = timeline.getReplayEpochMs();
        long windowStartMs = timeline.getWindowStartMs();
        if (!isActive() || replayEpochMs == C.TIME_UNSET || windowStartMs == C.TIME_UNSET) {
            return C.TIME_UNSET;
        }
        return Math.max(0, windowStartMs + sourcePositionMs - replayEpochMs);
    }

    public long getDurationMs() {
        return timeline.getDurationMs();
    }

    public long getPositionMs(Player player) {
        return timeline.getPositionMs(player);
    }

    public SimpleBasePlayer.State projectState(Player player, SimpleBasePlayer.State state) {
        return timeline.projectState(player, state);
    }

    /**
     * Seeks to a window-relative position. Inactive sessions and
     * {@link C#TIME_UNSET} (live edge) delegate to
     * {@code forwardSeek}; otherwise the replay source for the
     * corresponding epoch time is resolved and applied.
     */
    public ListenableFuture<?> seekTo(long positionMs,
                                      Supplier<ListenableFuture<?>> forwardSeek) {
        Function<Long, ListenableFuture<T>> currentResolver;
        synchronized (this) {
            if (!active || positionMs == C.TIME_UNSET || resolver == null) {
                return forwardSeek.get();
            }
            cancelPendingLocked();
            currentResolver = resolver;
        }
        long timeMs = timeline.getSeekTimeMs(positionMs);
        SettableFuture<Void> seekFuture = SettableFuture.create();
        ListenableFuture<T> resolveFuture;
        try {
            resolveFuture = currentResolver.apply(timeMs);
        } catch (RuntimeException error) {
            onError.run();
            return Futures.immediateVoidFuture();
        }
        synchronized (this) {
            pendingSeek = seekFuture;
            pendingResolve = resolveFuture;
        }
        resolveFuture.addListener(() -> handler.post(() -> finishSeek(seekFuture, resolveFuture, timeMs)),
                MoreExecutors.directExecutor());
        return seekFuture;
    }

    private void finishSeek(SettableFuture<Void> seekFuture,
                            ListenableFuture<T> resolveFuture, long timeMs) {
        synchronized (this) {
            if (pendingSeek != seekFuture) return;
            pendingSeek = null;
            pendingResolve = null;
            if (!active) {
                seekFuture.set(null);
                return;
            }
        }
        T source;
        try {
            source = Futures.getDone(resolveFuture);
        } catch (ExecutionException | RuntimeException error) {
            onError.run();
            seekFuture.set(null);
            return;
        }
        timeline.onSourceResolved(timeMs);
        applySource.accept(source);
        seekFuture.set(null);
    }

    private void updateWindow() {
        LongUnaryOperator start;
        synchronized (this) {
            if (!active || windowStart == null) return;
            start = windowStart;
        }
        long endMs = clock.currentTimeMillis();
        timeline.updateWindow(start.applyAsLong(endMs), endMs);
        onChanged.run();
        handler.removeCallbacks(updateWindow);
        handler.postDelayed(updateWindow, 1000);
    }

    private void cancelPendingLocked() {
        if (pendingResolve != null) pendingResolve.cancel(false);
        if (pendingSeek != null) pendingSeek.cancel(false);
        pendingResolve = null;
        pendingSeek = null;
    }
}
