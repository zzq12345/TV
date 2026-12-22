package androidx.media3.exoplayer.source;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Timeline;

/**
 * Compatibility shim: wraps a media source and trims the reported
 * duration of the last window/period by the ending-skip duration, so
 * the player's duration/seek bar end at the point where the next
 * episode should start.
 *
 * <p>Real timeline trimming: child timeline refreshes are re-published
 * with the last window and period durations reduced by the trim, and
 * {@link #setEndTrimDurationMs} re-publishes immediately.
 * {@link #getOriginalDurationMs()} reports the untrimmed duration the
 * app uses for history/progress.
 *
 * <p>Degradation vs the private variant: samples are not clipped at
 * period level (the public MediaPeriod wrapping surface is too
 * version-sensitive), so this source does not by itself end playback
 * at the trim point. {@link #isEndTrimActive()} therefore returns
 * false, which keeps the app's own ending-skip check
 * (position + ending &gt;= original duration) responsible for moving
 * to the next episode, exactly as on the mpv path. Live/dynamic
 * windows with unknown duration are never trimmed.
 */
public final class EndTrimMediaSource extends WrappingMediaSource {

    private volatile long endTrimDurationMs;
    @Nullable private volatile Timeline childTimeline;

    public EndTrimMediaSource(MediaSource mediaSource, long endTrimDurationMs) {
        super(mediaSource);
        this.endTrimDurationMs = Math.max(0, endTrimDurationMs);
    }

    public void setEndTrimDurationMs(long endTrimDurationMs) {
        this.endTrimDurationMs = Math.max(0, endTrimDurationMs);
        Timeline timeline = childTimeline;
        if (timeline != null) refreshSourceInfo(trim(timeline));
    }

    public long getEndTrimDurationMs() {
        return endTrimDurationMs;
    }

    /**
     * Always false in this shim: playback ending is driven by the
     * app-level ending-skip check, not by this source. See class doc.
     */
    public boolean isEndTrimActive() {
        return false;
    }

    /** Untrimmed duration of the last window, or C.TIME_UNSET. */
    public long getOriginalDurationMs() {
        Timeline timeline = childTimeline;
        if (timeline == null || timeline.getWindowCount() == 0) return C.TIME_UNSET;
        Timeline.Window window = timeline.getWindow(
                timeline.getWindowCount() - 1, new Timeline.Window());
        return window.getDurationMs();
    }

    @Override
    protected void onChildSourceInfoRefreshed(Timeline timeline) {
        childTimeline = timeline;
        refreshSourceInfo(trim(timeline));
    }

    private Timeline trim(Timeline timeline) {
        long trimUs = endTrimDurationMs * 1_000L;
        if (trimUs <= 0 || timeline.isEmpty()) return timeline;
        return new TrimmedTimeline(timeline, trimUs);
    }

    private static final class TrimmedTimeline extends Timeline {

        private final Timeline delegate;
        private final long trimUs;

        TrimmedTimeline(Timeline delegate, long trimUs) {
            this.delegate = delegate;
            this.trimUs = trimUs;
        }

        @Override
        public int getWindowCount() {
            return delegate.getWindowCount();
        }

        @Override
        public Window getWindow(int windowIndex, Window window, long defaultPositionProjectionUs) {
            delegate.getWindow(windowIndex, window, defaultPositionProjectionUs);
            if (windowIndex == delegate.getWindowCount() - 1
                    && window.durationUs != C.TIME_UNSET && !window.isDynamic) {
                window.durationUs = Math.max(0, window.durationUs - trimUs);
            }
            return window;
        }

        @Override
        public int getPeriodCount() {
            return delegate.getPeriodCount();
        }

        @Override
        public Period getPeriod(int periodIndex, Period period, boolean setIds) {
            delegate.getPeriod(periodIndex, period, setIds);
            if (periodIndex == delegate.getPeriodCount() - 1
                    && period.durationUs != C.TIME_UNSET) {
                period.durationUs = Math.max(0, period.durationUs - trimUs);
            }
            return period;
        }

        @Override
        public Object getUidOfPeriod(int periodIndex) {
            return delegate.getUidOfPeriod(periodIndex);
        }

        @Override
        public int getIndexOfPeriod(Object uid) {
            return delegate.getIndexOfPeriod(uid);
        }
    }
}
