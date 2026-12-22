package androidx.media3.exoplayer.audio;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Timeline;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.PlaybackPcmCapture;
import androidx.media3.exoplayer.ExoPlayer;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Compatibility shim: audio processor that taps the decoded PCM stream
 * for realtime audio translation while forwarding everything to the
 * delegate (audio-effect) processor.
 *
 * <p>Real capture: every buffer queued into the processor is reported
 * to the registered {@link PlaybackPcmCapture.Sink} before the
 * delegate processes it, so translation hears the unprocessed audio.
 * A new stream generation is started on configure/flush/reset and
 * whenever the player's current period changes; the period uid is the
 * player's real current period uid, which the consumer checks.
 *
 * <p>Degradation vs the private variant: the public AudioProcessor API
 * carries no media timestamps, so a stream's {@code baseTimeUs} is
 * anchored to the player's current position when the stream starts
 * (or the flush metadata offset when present). Queued audio is ahead
 * of the playhead by the sink buffer, so captured chunk timestamps
 * can be early by up to roughly the audio sink buffering (typically a
 * few hundred milliseconds); translated subtitle timing inherits that
 * offset. Passthrough/tunneling detection is heuristic (see
 * {@link #getStatus()}).
 */
public final class CapturingAudioProcessor implements AudioProcessor, PlaybackPcmCapture {

    private final AudioProcessor delegate;
    @Nullable private ExoPlayer player;
    @Nullable private AudioFormat inputFormat;
    @Nullable private Object token;
    @Nullable private Sink sink;
    @Nullable private Object generation;
    @Nullable private Object streamPeriodUid;
    private long framePosition;
    private long baseTimeUs;
    private boolean streamAnnounced;

    public CapturingAudioProcessor(AudioProcessor delegate) {
        this.delegate = delegate;
    }

    // Player state cached on the application thread. AudioProcessor
    // callbacks (configure/flush/queueInput) run on the playback
    // thread, and ExoPlayer getters verify the application thread and
    // throw IllegalStateException from anywhere else -- which media3
    // surfaces as ERROR_CODE_FAILED_RUNTIME_CHECK and stops playback
    // for every stream with audio. Processor callbacks must therefore
    // never touch the player; they read these cached values instead.
    private volatile long cachedPositionUs;
    private volatile Object cachedPeriodUid;

    public void bindToPlayer(ExoPlayer player) {
        synchronized (this) {
            this.player = player;
        }
        player.addListener(new androidx.media3.common.Player.Listener() {
            @Override
            public void onPositionDiscontinuity(
                    androidx.media3.common.Player.PositionInfo oldPosition,
                    androidx.media3.common.Player.PositionInfo newPosition,
                    int reason) {
                cachedPositionUs = Math.max(0, newPosition.positionMs) * 1_000L;
                cachedPeriodUid = newPosition.periodUid;
            }

            @Override
            public void onTimelineChanged(Timeline timeline, int reason) {
                // Keep the position anchor fresh: a stream started by
                // configure()/flush() is timestamped from it, and a
                // stale (e.g. zero) anchor makes every captured chunk
                // look older than the playhead, so the recognizer
                // drops it as stale and no captions ever appear.
                cachedPositionUs = Math.max(0, player.getCurrentPosition()) * 1_000L;
                if (timeline.isEmpty()) {
                    cachedPeriodUid = null;
                    return;
                }
                int periodIndex = player.getCurrentPeriodIndex();
                cachedPeriodUid = periodIndex >= 0 && periodIndex < timeline.getPeriodCount()
                        ? timeline.getUidOfPeriod(periodIndex) : null;
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                cachedPositionUs = Math.max(0, player.getCurrentPosition()) * 1_000L;
            }

            @Override
            public void onMediaItemTransition(
                    @androidx.annotation.Nullable androidx.media3.common.MediaItem mediaItem, int reason) {
                cachedPositionUs = Math.max(0, player.getCurrentPosition()) * 1_000L;
            }
        });
    }

    // PlaybackPcmCapture

    @Override
    public Status getStatus() {
        ExoPlayer boundPlayer;
        AudioFormat format;
        synchronized (this) {
            boundPlayer = player;
            format = inputFormat;
        }
        // Player getters throw IllegalStateException off the
        // application thread; only consult the player there.
        boolean onApplicationThread = boundPlayer != null
                && android.os.Looper.myLooper() == boundPlayer.getApplicationLooper();
        if (onApplicationThread && isTunnelingEnabled(boundPlayer)) return Status.TUNNELING;
        if (format != null) {
            return isPcmEncoding(format.encoding) ? Status.AVAILABLE : Status.UNSUPPORTED_OUTPUT;
        }
        if (onApplicationThread) {
            Format audioFormat = boundPlayer.getAudioFormat();
            if (audioFormat != null && isSurroundMimeType(audioFormat.sampleMimeType)
                    && boundPlayer.getPlaybackState() == ExoPlayer.STATE_READY) {
                // Encoded surround output with no PCM ever reaching the
                // processor chain means the sink is passing the
                // bitstream through (or the decoder has not produced
                // PCM yet, in which case this flips to AVAILABLE as
                // soon as configure() runs).
                return Status.PASSTHROUGH;
            }
        }
        return Status.PENDING;
    }

    @Override
    public boolean startCapture(Object token, Sink sink) {
        Status status = getStatus();
        if (status == Status.PASSTHROUGH || status == Status.TUNNELING
                || status == Status.UNSUPPORTED_OUTPUT) {
            return false;
        }
        Runnable announcement;
        synchronized (this) {
            this.token = token;
            this.sink = sink;
            streamAnnounced = false;
            announcement = takeAnnouncementLocked();
        }
        // Deliver outside the lock: the sink (BufferedPlaybackPcmCapture)
        // calls back into start/stopCapture under its own lock.
        if (announcement != null) announcement.run();
        return true;
    }

    @Override
    public synchronized void stopCapture(Object token) {
        if (this.token != token) return;
        this.token = null;
        this.sink = null;
        streamAnnounced = false;
    }

    @Override
    public void drain(Runnable onDrained) {
        // PCM is delivered synchronously from queueInput, so by the
        // time drain is requested everything captured has been handed
        // to the sink already.
        onDrained.run();
    }

    // AudioProcessor

    @Override
    public AudioFormat configure(AudioFormat inputAudioFormat) throws UnhandledAudioFormatException {
        AudioFormat outputFormat = delegate.configure(inputAudioFormat);
        Runnable announcement;
        synchronized (this) {
            inputFormat = inputAudioFormat;
            announcement = startNewStreamLocked(playerPositionUsLocked());
        }
        if (announcement != null) announcement.run();
        return outputFormat;
    }

    @Override
    public boolean isActive() {
        // Always stay in the chain: capture must work even when the
        // effect delegate is inactive.
        return true;
    }

    @Override
    public void queueInput(ByteBuffer buffer) {
        Runnable delivery;
        synchronized (this) {
            delivery = captureLocked(buffer);
        }
        if (delivery != null) delivery.run();
        delegate.queueInput(buffer);
    }

    @Override
    public void queueEndOfStream() {
        delegate.queueEndOfStream();
    }

    @Override
    public ByteBuffer getOutput() {
        return delegate.getOutput();
    }

    @Override
    public boolean isEnded() {
        return delegate.isEnded();
    }

    @Override
    public void flush(StreamMetadata streamMetadata) {
        delegate.flush(streamMetadata);
        Runnable announcement;
        synchronized (this) {
            long anchorUs = streamMetadata.positionOffsetUs > 0
                    ? streamMetadata.positionOffsetUs : playerPositionUsLocked();
            announcement = startNewStreamLocked(anchorUs);
        }
        if (announcement != null) announcement.run();
    }

    /** No-arg flush kept for older sink call sites; see class doc. */
    public void flush() {
        flush(new StreamMetadata(0) /* public StreamMetadata ctor is (long); no second field */);
    }

    @Override
    public void reset() {
        delegate.reset();
        synchronized (this) {
            inputFormat = null;
            generation = null;
            streamPeriodUid = null;
            framePosition = 0;
            streamAnnounced = false;
        }
    }

    // Capture internals; all called with this lock held. Sink delivery
    // is returned as a Runnable and executed after the lock is released
    // to keep lock ordering with BufferedPlaybackPcmCapture safe.

    @Nullable
    private Runnable captureLocked(ByteBuffer buffer) {
        Sink currentSink = sink;
        AudioFormat format = inputFormat;
        if (currentSink == null || format == null || !buffer.hasRemaining()) return null;
        Object periodUid = currentPeriodUidLocked();
        Runnable announcement = null;
        if (generation == null || !Objects.equals(periodUid, streamPeriodUid)) {
            announcement = startNewStreamLocked(playerPositionUsLocked());
        }
        if (announcement == null && !streamAnnounced) announcement = takeAnnouncementLocked();
        int frames = format.bytesPerFrame > 0 ? buffer.remaining() / format.bytesPerFrame : 0;
        ByteBuffer pcm = buffer.duplicate();
        long position = framePosition;
        long baseUs = baseTimeUs;
        framePosition += frames;
        Runnable announce = announcement;
        return () -> {
            if (announce != null) announce.run();
            currentSink.onPcm(pcm, position, format, baseUs);
        };
    }

    @Nullable
    private Runnable startNewStreamLocked(long anchorUs) {
        generation = new Object();
        streamPeriodUid = currentPeriodUidLocked();
        framePosition = 0;
        baseTimeUs = Math.max(0, anchorUs);
        streamAnnounced = false;
        return takeAnnouncementLocked();
    }

    @Nullable
    private Runnable takeAnnouncementLocked() {
        if (sink == null || inputFormat == null || streamAnnounced) return null;
        if (generation == null) generation = new Object();
        Sink currentSink = sink;
        Object currentGeneration = generation;
        Object periodUid = streamPeriodUid;
        AudioFormat format = inputFormat;
        streamAnnounced = true;
        return () -> currentSink.onStream(currentGeneration, periodUid, format);
    }

    @Nullable
    private Object currentPeriodUidLocked() {
        // Cached on the application thread; see bindToPlayer. Never
        // query the player here: this runs on the playback thread.
        return cachedPeriodUid;
    }

    private long playerPositionUsLocked() {
        return cachedPositionUs;
    }

    private static boolean isPcmEncoding(int encoding) {
        return encoding == C.ENCODING_PCM_8BIT || encoding == C.ENCODING_PCM_16BIT
                || encoding == C.ENCODING_PCM_24BIT || encoding == C.ENCODING_PCM_32BIT
                || encoding == C.ENCODING_PCM_FLOAT;
    }

    private static boolean isSurroundMimeType(@Nullable String mimeType) {
        return MimeTypes.AUDIO_AC3.equals(mimeType) || MimeTypes.AUDIO_E_AC3.equals(mimeType)
                || MimeTypes.AUDIO_DTS.equals(mimeType) || MimeTypes.AUDIO_DTS_HD.equals(mimeType)
                || MimeTypes.AUDIO_TRUEHD.equals(mimeType);
    }

    private static boolean isTunnelingEnabled(ExoPlayer player) {
        return player.getTrackSelectionParameters()
                instanceof androidx.media3.exoplayer.trackselection.DefaultTrackSelector.Parameters parameters
                && parameters.tunnelingEnabled;
    }
}
