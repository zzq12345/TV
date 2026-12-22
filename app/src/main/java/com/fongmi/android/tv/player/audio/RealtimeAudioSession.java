package com.fongmi.android.tv.player.audio;

import androidx.media3.common.audio.AudioProcessor.AudioFormat;
import androidx.media3.common.audio.TimedPcmBuffer;

import okhttp3.WebSocket;

/**
 * One realtime audio-translation session fed by a {@link TimedPcmBuffer}.
 *
 * <p>Implemented by {@link RealtimeAudioTranslation} (remote WebSocket
 * providers) and {@link LocalSherpaAudioTranslation} (on-device
 * sherpa-onnx ASR plus free text translation). Callers only depend on
 * this surface so the local service can be the default path without
 * special-casing playback or probe code.
 *
 * <p>Error contract: {@link #getError()} returns 0 while healthy, or a
 * string resource id describing the failure. {@link #isFinished()} is
 * only for a clean {@link #finish(long)} drain; failures surface via
 * {@link #getError()} instead, mirroring the original WebSocket session.
 */
public interface RealtimeAudioSession {

    /**
     * Opens a session for {@code selection}: local services run fully
     * on-device and ignore {@code factory}; remote services use it to
     * open their WebSocket. {@code collectTranscript} keeps the final
     * translated segments for {@link #getCompletedTranslation()}
     * (used by the settings probe).
     */
    static RealtimeAudioSession open(WebSocket.Factory factory, AudioTranslationService.Selection selection, TimedPcmBuffer queue, AudioFormat format, boolean collectTranscript) {
        if (selection.service().isLocal()) return new LocalSherpaAudioTranslation(selection, queue, format, collectTranscript);
        return new RealtimeAudioTranslation(factory, selection, queue, format, collectTranscript);
    }

    void setPlaybackPositionUs(long positionUs);

    String getSubtitle();

    boolean hasPendingSubtitles();

    void setSubtitleOffsetMs(long offsetMs);

    /** Stops accepting the live timeline and drains queued PCM. */
    void finish(long positionUs);

    boolean isFinishing();

    boolean isFinished();

    /** 0 when healthy, otherwise a string resource id. */
    int getError();

    /**
     * True when the session died from a PCM timeline discontinuity and
     * the caller should reopen it on the same stream. Sessions that
     * recover internally always return false.
     */
    boolean hasInputDiscontinuity();

    /**
     * True when the session died from PCM queue overflow. Sessions
     * that recover internally always return false.
     */
    boolean hasPcmOverflow();

    boolean hasReceivedTranslation();

    boolean wasBlockedByRetryAfter();

    long retryAfterMs();

    boolean isReady();

    long getFirstTranslationAtNanos();

    boolean hasCompleted();

    String getCompletedTranslation();

    void close();

    void close(String reason);
}
