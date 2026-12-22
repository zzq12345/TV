package androidx.media3.common;

import androidx.annotation.Nullable;
import androidx.media3.common.util.Clock;

import com.google.common.collect.ImmutableList;

/**
 * Compatibility shim: timeline projection for catch-up (timeshift) live
 * playback, driven by {@code TimeshiftPlayback}.
 *
 * <p>Real implementation of the window semantics call sites rely on:
 * a single seekable, dynamic window spanning [windowStartMs, windowEndMs]
 * in epoch milliseconds, updated once per second as the live edge moves.
 * Before any seek the position sits at the live edge; after
 * {@link #onSourceResolved(long)} the replay position advances in real
 * time from the resolved epoch time. Seeking maps a window-relative
 * position back to the epoch time the catch-up URL needs
 * ({@link #getSeekTimeMs(long)}).
 *
 * <p>Degradation vs the private variant: this class only projects state
 * for the UI / media session. The actual replay stream is resolved and
 * loaded by the app (TimeshiftPlayback), exactly as with the original,
 * so no playback capability is lost here.
 */
public final class TimeshiftTimeline extends Timeline {

    private static final Object UID = new Object();

    private final Clock clock;

    @Nullable private MediaItem mediaItem;
    private long windowStartMs = C.TIME_UNSET;
    private long windowEndMs = C.TIME_UNSET;
    /** Epoch time playback was resolved to; TIME_UNSET while at live edge. */
    private long replayEpochMs = C.TIME_UNSET;
    /** elapsedRealtime at which {@link #replayEpochMs} was anchored. */
    private long replayAnchoredElapsedMs;

    public TimeshiftTimeline(Clock clock) {
        this.clock = clock;
    }

    public synchronized void start(MediaItem item) {
        mediaItem = item;
        windowStartMs = C.TIME_UNSET;
        windowEndMs = C.TIME_UNSET;
        replayEpochMs = C.TIME_UNSET;
    }

    public synchronized void clear() {
        mediaItem = null;
        windowStartMs = C.TIME_UNSET;
        windowEndMs = C.TIME_UNSET;
        replayEpochMs = C.TIME_UNSET;
    }

    /** Slides the catch-up window; called once per second while active. */
    public synchronized void updateWindow(long startMs, long endMs) {
        windowStartMs = startMs;
        windowEndMs = Math.max(startMs, endMs);
    }

    public synchronized boolean isReplaying() {
        return mediaItem != null && replayEpochMs != C.TIME_UNSET;
    }

    /** Anchors replay position after a catch-up source was resolved. */
    public synchronized void onSourceResolved(long epochMs) {
        replayEpochMs = epochMs;
        replayAnchoredElapsedMs = clock.elapsedRealtime();
    }

    /**
     * Engine restarted the same replay source (e.g. engine switch):
     * re-anchor so the projected position does not jump.
     */
    public synchronized void onSourceRestart() {
        if (replayEpochMs == C.TIME_UNSET) return;
        replayEpochMs = currentReplayEpochMs();
        replayAnchoredElapsedMs = clock.elapsedRealtime();
    }

    public synchronized long getDurationMs() {
        if (windowStartMs == C.TIME_UNSET || windowEndMs == C.TIME_UNSET) return C.TIME_UNSET;
        return windowEndMs - windowStartMs;
    }

    public synchronized long getPositionMs(Player player) {
        long durationMs = getDurationMs();
        if (durationMs == C.TIME_UNSET) return player.getCurrentPosition();
        if (replayEpochMs == C.TIME_UNSET) return durationMs;
        return clamp(currentReplayEpochMs() - windowStartMs, 0, durationMs);
    }

    /** Maps a window-relative seek position to the epoch time to request. */
    public synchronized long getSeekTimeMs(long positionMs) {
        long durationMs = getDurationMs();
        if (durationMs == C.TIME_UNSET) return clock.currentTimeMillis();
        return windowStartMs + clamp(positionMs, 0, durationMs);
    }

    /** Window start epoch ms, or {@link C#TIME_UNSET} before the first update. */
    synchronized long getWindowStartMs() {
        return windowStartMs;
    }

    /** Epoch ms the replay source was resolved to, or {@link C#TIME_UNSET} at the live edge. */
    synchronized long getReplayEpochMs() {
        return replayEpochMs;
    }

    /**
     * Projects this timeline into a media-session player state: one
     * seekable dynamic item whose duration/position follow the window.
     * Returns the input state unchanged while timeshift is inactive.
     */
    public synchronized SimpleBasePlayer.State projectState(Player player, SimpleBasePlayer.State state) {
        long durationMs = getDurationMs();
        if (mediaItem == null || durationMs == C.TIME_UNSET) return state;
        SimpleBasePlayer.MediaItemData item = new SimpleBasePlayer.MediaItemData.Builder(UID)
                .setMediaItem(mediaItem)
                .setDurationUs(durationMs * 1_000)
                .setIsSeekable(true)
                .setIsDynamic(true)
                .build();
        return state.buildUpon()
                .setPlaylist(ImmutableList.of(item))
                .setCurrentMediaItemIndex(0)
                .setContentPositionMs(() -> getPositionMs(player))
                .build();
    }

    private long currentReplayEpochMs() {
        return replayEpochMs + (clock.elapsedRealtime() - replayAnchoredElapsedMs);
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    // Timeline: a single window / single period while active, empty otherwise.

    @Override
    public synchronized int getWindowCount() {
        return mediaItem == null ? 0 : 1;
    }

    @Override
    public synchronized Window getWindow(int windowIndex, Window window, long defaultPositionProjectionUs) {
        long durationMs = getDurationMs();
        long durationUs = durationMs == C.TIME_UNSET ? C.TIME_UNSET : durationMs * 1_000;
        long defaultPositionUs = replayEpochMs == C.TIME_UNSET || durationMs == C.TIME_UNSET
                ? durationUs
                : clamp(currentReplayEpochMs() - windowStartMs, 0, durationMs) * 1_000;
        return window.set(UID, mediaItem, null,
                windowStartMs, windowStartMs, C.TIME_UNSET,
                true, true, null,
                defaultPositionUs, durationUs,
                0, 0, 0);
    }

    @Override
    public synchronized int getPeriodCount() {
        return mediaItem == null ? 0 : 1;
    }

    @Override
    public synchronized Period getPeriod(int periodIndex, Period period, boolean setIds) {
        long durationMs = getDurationMs();
        return period.set(UID, UID, 0,
                durationMs == C.TIME_UNSET ? C.TIME_UNSET : durationMs * 1_000, 0);
    }

    @Override
    public synchronized int getIndexOfPeriod(Object uid) {
        return mediaItem != null && UID.equals(uid) ? 0 : C.INDEX_UNSET;
    }

    @Override
    public synchronized Object getUidOfPeriod(int periodIndex) {
        return UID;
    }
}
