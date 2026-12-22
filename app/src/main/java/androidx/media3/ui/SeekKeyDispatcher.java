package androidx.media3.ui;

import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import java.util.function.Consumer;

/**
 * Compatibility shim (added for the 5.9.8 port): left/right key
 * seek accumulation with a commit delay, new in upstream 5.9.8.
 * Public media3 1.11.2 has no such type.
 *
 * <p>Real implementation of the 5.9.3 SeekInput logic it replaced:
 * each left/right key down (including repeats from the same press)
 * accumulates {@code seekIntervalMs} in that direction and reports
 * the running offset through {@link Listener#onSeeking}; releasing
 * the key schedules {@link Listener#onSeekEnd} after
 * {@code commitDelayMs} so quick repeated presses keep
 * accumulating. When the listener cannot seek, the release is
 * reported to the unavailable handler instead (live channel
 * up/down fallback). {@link #cancel()} drops a pending seek and
 * reports {@link Listener#onSeekCancel} if one was showing.
 */
public final class SeekKeyDispatcher {

    public interface Listener {

        default boolean canSeek() {
            return true;
        }

        /** Running seek offset in milliseconds (signed). */
        void onSeeking(long timeMs);

        /** Final seek offset to apply, in milliseconds (signed). */
        void onSeekEnd(long timeMs);

        void onSeekCancel();
    }

    private final long seekIntervalMs;
    private final long commitDelayMs;
    private final Listener listener;
    private final Consumer<KeyEvent> onSeekUnavailable;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable commit = this::commitSeek;

    private int seekKeyCode = KeyEvent.KEYCODE_UNKNOWN;
    private int seekKeyDeviceId;
    private long seekKeyDownTime;
    private long seekTimeMs;
    private boolean seekPending;

    public SeekKeyDispatcher(long seekIntervalMs, long commitDelayMs, Listener listener,
                             Consumer<KeyEvent> onSeekUnavailable) {
        this.seekIntervalMs = seekIntervalMs;
        this.commitDelayMs = commitDelayMs;
        this.listener = listener;
        this.onSeekUnavailable = onSeekUnavailable;
    }

    /** Handles a key event; returns true when it was a seek key. */
    public boolean dispatch(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT
                && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) cancel();
            return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) onSeekKeyDown(event);
        else if (event.getAction() == KeyEvent.ACTION_UP) onSeekKeyUp(event);
        return true;
    }

    /** Drops any pending seek, notifying the listener if one was showing. */
    public void cancel() {
        seekKeyCode = KeyEvent.KEYCODE_UNKNOWN;
        cancelPendingSeek();
    }

    private void cancelPendingSeek() {
        boolean wasSeeking = seekPending;
        handler.removeCallbacks(commit);
        seekTimeMs = 0;
        seekPending = false;
        if (wasSeeking) listener.onSeekCancel();
    }

    private void onSeekKeyDown(KeyEvent event) {
        if (event.getRepeatCount() == 0) {
            seekKeyCode = event.getKeyCode();
            seekKeyDeviceId = event.getDeviceId();
            seekKeyDownTime = event.getDownTime();
        }
        if (!ownsSeekKey(event)) return;
        if (listener.canSeek()) {
            handler.removeCallbacks(commit);
            seekPending = true;
            seekTimeMs += event.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT
                    ? -seekIntervalMs : seekIntervalMs;
            listener.onSeeking(seekTimeMs);
        } else {
            cancelPendingSeek();
        }
    }

    private void onSeekKeyUp(KeyEvent event) {
        if (!ownsSeekKey(event)) return;
        seekKeyCode = KeyEvent.KEYCODE_UNKNOWN;
        if (event.isCanceled()) {
            cancel();
        } else if (!listener.canSeek()) {
            cancel();
            onSeekUnavailable.accept(event);
        } else if (seekPending) {
            handler.postDelayed(commit, commitDelayMs);
        }
    }

    private boolean ownsSeekKey(KeyEvent event) {
        return seekKeyCode == event.getKeyCode()
                && seekKeyDeviceId == event.getDeviceId()
                && seekKeyDownTime == event.getDownTime();
    }

    private void commitSeek() {
        if (!listener.canSeek()) {
            cancel();
            return;
        }
        long timeMs = seekTimeMs;
        if (timeMs == 0) {
            cancel();
        } else {
            seekTimeMs = 0;
            seekPending = false;
            listener.onSeekEnd(timeMs);
        }
    }
}
