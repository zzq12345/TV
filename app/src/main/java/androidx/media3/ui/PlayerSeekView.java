package androidx.media3.ui;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Player;
import androidx.media3.common.util.Util;

import java.util.Formatter;
import java.util.Locale;
import java.util.function.LongSupplier;

/**
 * Compatibility shim: seek bar row (position text + {@link TimeBar} +
 * duration text) bound to a {@link Player}, replacing the private
 * media3 variant's PlayerSeekView.
 *
 * <p>Call-site contract (PlaybackActivity and the leanback/mobile
 * control layouts):
 * <ul>
 *   <li>Inflated from XML with only id/size/padding attributes; the
 *       inner layout is {@code exo_player_seek_view} when the app
 *       provides it (leanback overrides it with a LeanbackTimeBar),
 *       otherwise an equivalent row is built programmatically so the
 *       mobile flavor does not depend on a library layout that the
 *       public media3-ui AAR may not ship.</li>
 *   <li>Children are reachable as {@code R.id.exo_progress} (the
 *       {@link TimeBar}), {@code R.id.exo_position} and
 *       {@code R.id.exo_duration} (TextViews); web playback drives
 *       them manually while no player is bound, so the time bar is
 *       never disabled just because the player is null.</li>
 *   <li>{@link #setPlayer} starts/stops periodic position, buffered
 *       position and duration updates; scrubbing seeks the bound
 *       player on scrub stop (the activity's own listener only
 *       resumes playback / forwards web seeks).</li>
 *   <li>{@link #setDurationSupplier} overrides the displayed/seekable
 *       duration (timeshift window) when it returns a positive value.</li>
 * </ul>
 *
 * <p>No chapter markers: no call site passes chapters to this view,
 * and public {@link DefaultTimeBar} has no chapter-marker API, so
 * none is invented here.
 *
 * <p>待 Actions 驗證: {@code setDurationSupplier} parameter type is
 * assumed {@link LongSupplier} (the method reference
 * {@code this::getActivePlaybackDuration} also fits
 * {@code Supplier<Long>}); {@code Util.getStringForTime} and
 * {@code DefaultTimeBar} are public media3 APIs.
 */
public class PlayerSeekView extends FrameLayout {

    private static final long UPDATE_INTERVAL_MS = 500;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final StringBuilder timeBuilder = new StringBuilder();
    private final Formatter timeFormatter = new Formatter(timeBuilder, Locale.getDefault());
    private final Runnable updateRunnable = this::updateFromPlayer;

    private TimeBar timeBar;
    @Nullable
    private TextView positionView;
    @Nullable
    private TextView durationView;
    @Nullable
    private Player player;
    @Nullable
    private LongSupplier durationSupplier;
    private boolean scrubbing;
    private boolean scrubCanceled;
    private boolean resumePlaybackOnScrub;
    private boolean wasPlayingBeforeScrub;
    @Nullable
    private ScrubListener scrubListener;
    private boolean updateScheduled;

    /**
     * Scrub callbacks (5.9.8): scrubbing state changes for UI
     * coordination, and external seeks when no player is bound
     * (web playback drives the bar manually).
     */
    public interface ScrubListener {

        void onScrubbingChanged(boolean scrubbing);

        void onExternalSeek(long positionMs);
    }

    public PlayerSeekView(Context context) {
        this(context, null);
    }

    public PlayerSeekView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public PlayerSeekView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        inflateContent(context);
        timeBar.addListener(new TimeBar.OnScrubListener() {
            @Override
            public void onScrubStart(TimeBar timeBar, long position) {
                scrubbing = true;
                scrubCanceled = false;
                wasPlayingBeforeScrub = player != null && player.isPlaying();
                if (resumePlaybackOnScrub && wasPlayingBeforeScrub) player.pause();
                setPositionText(position);
                if (scrubListener != null) scrubListener.onScrubbingChanged(true);
            }

            @Override
            public void onScrubMove(TimeBar timeBar, long position) {
                if (!scrubCanceled) setPositionText(position);
            }

            @Override
            public void onScrubStop(TimeBar timeBar, long position, boolean canceled) {
                boolean wasScrubbing = scrubbing;
                scrubbing = false;
                boolean applySeek = !canceled && !scrubCanceled;
                scrubCanceled = false;
                if (applySeek && player != null
                        && player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) {
                    player.seekTo(position);
                } else if (applySeek && player == null && scrubListener != null) {
                    scrubListener.onExternalSeek(position);
                }
                if (resumePlaybackOnScrub && wasPlayingBeforeScrub && player != null) {
                    player.play();
                }
                wasPlayingBeforeScrub = false;
                if (wasScrubbing && scrubListener != null) {
                    scrubListener.onScrubbingChanged(false);
                }
                updateFromPlayer();
            }
        });
    }

    /** The seek bar; callers add their own scrub listeners to it. */
    public TimeBar getTimeBar() {
        return timeBar;
    }

    /**
     * Binds the player whose position/duration are displayed and
     * seeked, or null to stop updates (manual/web mode).
     */
    public void setPlayer(@Nullable Player player) {
        if (this.player == player) {
            updateFromPlayer();
            return;
        }
        this.player = player;
        updateFromPlayer();
        scheduleUpdate();
    }

    @Nullable
    public Player getPlayer() {
        return player;
    }

    /**
     * Overrides the duration taken from the player when the supplier
     * returns a positive value (e.g. the timeshift window length).
     */
    public void setDurationSupplier(@Nullable LongSupplier durationSupplier) {
        this.durationSupplier = durationSupplier;
        updateFromPlayer();
    }

    /**
     * 5.9.8 name for {@link #setDurationSupplier}: the supplier
     * provides the duration to display (and seek within) instead of
     * the player's own, e.g. the timeshift window or web playback
     * duration.
     */
    public void setDisplayedDurationSupplier(@Nullable LongSupplier durationSupplier) {
        setDurationSupplier(durationSupplier);
    }

    /** Registers scrub callbacks; see {@link ScrubListener}. */
    public void setScrubListener(@Nullable ScrubListener scrubListener) {
        this.scrubListener = scrubListener;
    }

    /** True while the user is scrubbing the seek bar. */
    public boolean isScrubbing() {
        return scrubbing;
    }

    /**
     * Cancels an in-progress scrub without seeking: the bar and
     * position text revert to the player's position, and the
     * eventual scrub-stop from the time bar is ignored. Playback
     * paused for the scrub is resumed when
     * {@link #setResumePlaybackOnScrub} is on.
     */
    public void cancelScrubbing() {
        if (!scrubbing) return;
        scrubbing = false;
        scrubCanceled = true;
        if (resumePlaybackOnScrub && wasPlayingBeforeScrub && player != null) {
            player.play();
        }
        wasPlayingBeforeScrub = false;
        if (scrubListener != null) scrubListener.onScrubbingChanged(false);
        updateFromPlayer();
    }

    /**
     * When true, playback pauses while scrubbing and resumes on
     * scrub stop (only if it was playing when the scrub started).
     */
    public void setResumePlaybackOnScrub(boolean resumePlaybackOnScrub) {
        this.resumePlaybackOnScrub = resumePlaybackOnScrub;
    }

    /**
     * Drives the bar from an external source (web playback) while
     * no player is bound. Ignored for position while scrubbing so
     * the user's scrub preview is not overwritten.
     */
    public void setExternalProgress(long positionMs, long bufferedPositionMs,
                                    long durationMs) {
        long duration = Math.max(0, durationMs);
        timeBar.setDuration(duration);
        if (!scrubbing) {
            long position = Math.max(0, positionMs);
            if (duration > 0) position = Math.min(position, duration);
            timeBar.setPosition(position);
            setPositionText(position);
        }
        long buffered = Math.max(0, bufferedPositionMs);
        if (duration > 0) buffered = Math.min(buffered, duration);
        timeBar.setBufferedPosition(buffered);
        if (durationView != null) durationView.setText(formatTime(duration));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateFromPlayer();
        scheduleUpdate();
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelUpdate();
        super.onDetachedFromWindow();
    }

    @Override
    public void setVisibility(int visibility) {
        super.setVisibility(visibility);
        if (visibility == VISIBLE) {
            updateFromPlayer();
            scheduleUpdate();
        } else {
            cancelUpdate();
        }
    }

    private void inflateContent(Context context) {
        int layoutId = getResources().getIdentifier(
                "exo_player_seek_view", "layout", context.getPackageName());
        if (layoutId != 0) {
            LayoutInflater.from(context).inflate(layoutId, this, true);
        } else {
            buildContent(context);
        }
        View progress = findViewById(R.id.exo_progress);
        if (progress instanceof TimeBar) {
            timeBar = (TimeBar) progress;
        } else {
            // Layout without a usable time bar: fall back to a
            // programmatic row so getTimeBar() never returns null.
            removeAllViews();
            buildContent(context);
        }
        positionView = findViewById(R.id.exo_position);
        durationView = findViewById(R.id.exo_duration);
    }

    private void buildContent(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutParams(new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        TextView position = new TextView(context);
        position.setId(R.id.exo_position);
        position.setFontFeatureSettings("tnum");
        row.addView(position, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        DefaultTimeBar bar = new DefaultTimeBar(context);
        bar.setId(R.id.exo_progress);
        bar.setFocusable(true);
        bar.setFocusableInTouchMode(true);
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        int margin = Math.round(8 * getResources().getDisplayMetrics().density);
        barParams.setMarginStart(margin);
        barParams.setMarginEnd(margin);
        row.addView(bar, barParams);

        TextView duration = new TextView(context);
        duration.setId(R.id.exo_duration);
        duration.setFontFeatureSettings("tnum");
        row.addView(duration, new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        addView(row);
        timeBar = bar;
    }

    private void scheduleUpdate() {
        if (updateScheduled || player == null || !isAttachedToWindow() || getVisibility() != VISIBLE) {
            return;
        }
        updateScheduled = true;
        handler.postDelayed(updateRunnable, UPDATE_INTERVAL_MS);
    }

    private void cancelUpdate() {
        updateScheduled = false;
        handler.removeCallbacks(updateRunnable);
    }

    private void updateFromPlayer() {
        updateScheduled = false;
        Player current = player;
        if (current != null && !scrubbing) {
            long durationMs = resolveDurationMs(current);
            long positionMs = Math.max(0, current.getCurrentPosition());
            long bufferedMs = Math.max(0, current.getBufferedPosition());
            if (durationMs > 0) {
                positionMs = Math.min(positionMs, durationMs);
                bufferedMs = Math.min(bufferedMs, durationMs);
            }
            timeBar.setDuration(durationMs);
            timeBar.setPosition(positionMs);
            timeBar.setBufferedPosition(bufferedMs);
            setPositionText(positionMs);
            if (durationView != null) durationView.setText(formatTime(durationMs));
        }
        scheduleUpdate();
    }

    private long resolveDurationMs(Player current) {
        if (durationSupplier != null) {
            long supplied = durationSupplier.getAsLong();
            if (supplied > 0) return supplied;
        }
        long durationMs = current.getDuration();
        return durationMs == C.TIME_UNSET ? 0 : Math.max(0, durationMs);
    }

    private void setPositionText(long positionMs) {
        if (positionView != null) positionView.setText(formatTime(Math.max(0, positionMs)));
    }

    private String formatTime(long timeMs) {
        return Util.getStringForTime(timeBuilder, timeFormatter, timeMs);
    }
}
