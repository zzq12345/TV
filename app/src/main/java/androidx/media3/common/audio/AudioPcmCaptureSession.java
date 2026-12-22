package androidx.media3.common.audio;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;

import java.util.Objects;

/**
 * Compatibility shim (added for the 5.9.8 port): one playback PCM
 * capture session over an {@link AudioPcmSource} tap, new in
 * upstream 5.9.8. Public media3 1.11.2 has no such type.
 *
 * <p>Real implementation of the capture-token lifecycle that lived
 * in AudioSubtitleTranslation in 5.9.3: {@link #start} begins
 * capture under a fresh token (idempotent while running, false
 * when the tap cannot capture), {@link #stop} ends it,
 * {@link #drain} runs a callback once already-captured PCM has
 * been delivered (end-of-playback finish), and {@link #getStream}
 * returns the tap's current stream only when it belongs to this
 * session's token, matches the player's current period and is
 * accepted by the {@link AudioPcmStreamTracker} generation gate.
 */
public final class AudioPcmCaptureSession {

    private final Player player;
    private final AudioPcmSource tap;
    private final AudioPcmStreamTracker streams;

    @Nullable private Object token;
    private boolean draining;

    public AudioPcmCaptureSession(Player player, AudioPcmSource tap,
                                  AudioPcmStreamTracker streams) {
        this.player = player;
        this.tap = tap;
        this.streams = streams;
    }

    /** Starts capture if not already running; false when the tap cannot capture. */
    public synchronized boolean start() {
        if (token != null) return true;
        Object newToken = new Object();
        if (!tap.capture(newToken)) return false;
        token = newToken;
        draining = false;
        return true;
    }

    /** Stops capture; safe to call when not running. */
    public synchronized void stop() {
        if (token == null) {
            draining = false;
            return;
        }
        token = null;
        draining = false;
        tap.capture(null);
    }

    /**
     * Runs {@code onDrained} once captured PCM has been delivered.
     * No-op when capture is not running or a drain is already in
     * progress (the 5.9.3 finish flow).
     */
    public void drain(Runnable onDrained) {
        Object currentToken;
        synchronized (this) {
            if (token == null || draining) return;
            draining = true;
            currentToken = token;
        }
        tap.drain(() -> {
            synchronized (AudioPcmCaptureSession.this) {
                if (token != currentToken) return;
                draining = false;
            }
            onDrained.run();
        });
    }

    public synchronized boolean isDraining() {
        return draining;
    }

    /** The current stream if it is usable now, otherwise null. */
    @Nullable
    public AudioPcmSource.Stream getStream() {
        AudioPcmSource.Stream stream = tap.stream();
        if (stream == null || !isCurrent(stream)) return null;
        return streams.accept(stream) ? stream : null;
    }

    /**
     * True when {@code stream} belongs to this capture session and
     * to the player's current timeline period.
     */
    public boolean isCurrent(AudioPcmSource.Stream stream) {
        Object currentToken;
        synchronized (this) {
            currentToken = token;
        }
        if (currentToken == null || stream.queue().token != currentToken) return false;
        Object periodUid = getCurrentPeriodUid();
        return periodUid != null && Objects.equals(periodUid, stream.periodUid());
    }

    /** UID of the player's current period, or null when the timeline is empty. */
    @Nullable
    public Object getCurrentPeriodUid() {
        Timeline timeline = player.getCurrentTimeline();
        return timeline.isEmpty() ? null : timeline.getUidOfPeriod(player.getCurrentPeriodIndex());
    }
}
