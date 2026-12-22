package androidx.media3.decoder.ffmpeg;

import androidx.media3.exoplayer.ExoPlayer;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Compatibility shim: ffmpeg motion interpolation (frame-rate upconversion)
 * control for the Exo engine.
 *
 * <p>Degraded: real interpolation is bound to the private variant's native
 * libffmpeg renderer, which the public media3 does not ship, so motion
 * interpolation never takes effect in this build. The interface is complete
 * and reports itself unsupported ({@link #isSupported()} false,
 * {@link FormatSupport#UNSUPPORTED}, {@link OutputState#INACTIVE}), which
 * makes the motion setting panel disable its options and keeps the session
 * from treating the configured fps as a settings change. Normal playback at
 * the source frame rate is unaffected; the mpv engine's own interpolation
 * is a separate path.
 */
public final class FfmpegMotionInterpolationController {

    public enum FormatSupport {
        SUPPORTED,
        UNKNOWN,
        UNSUPPORTED
    }

    public enum OutputState {
        ACTIVE,
        SWITCHING,
        INACTIVE
    }

    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private boolean released;

    public FfmpegMotionInterpolationController(ExoPlayer player) {
        // The player is only used by the native implementation; see class doc.
    }

    public boolean isSupported() {
        return false;
    }

    public FormatSupport getFormatSupport() {
        return FormatSupport.UNSUPPORTED;
    }

    public OutputState getOutputState() {
        return OutputState.INACTIVE;
    }

    public int getTargetFps() {
        return 0;
    }

    public boolean isUpdatePending() {
        return false;
    }

    /**
     * Always completes as cancelled: interpolation cannot be enabled, and a
     * cancellation keeps the setting panel from showing a failure toast for
     * a feature that is simply unavailable in this build.
     */
    public ListenableFuture<Void> setTargetFps(int fps) {
        return Futures.immediateCancelledFuture();
    }

    public void addListener(Runnable listener) {
        if (!released && listener != null) listeners.add(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    public void release() {
        released = true;
        listeners.clear();
    }
}
