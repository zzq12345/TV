package com.fongmi.android.tv.player.audio;

import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor.AudioFormat;
import androidx.media3.common.audio.Pcm16MonoConverter;
import androidx.media3.common.audio.TimedPcmBuffer;
import androidx.media3.common.util.TimestampConsumer;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.audio.SherpaModelManager.LanguagePack;
import com.fongmi.android.tv.player.subtitle.FreeTextTranslation;
import com.fongmi.android.tv.setting.AudioTranslationSetting;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.utils.Trans;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineStream;

import java.io.IOException;
import java.util.Arrays;
import java.util.StringJoiner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local realtime speech translation: on-device sherpa-onnx streaming
 * ASR (the selected {@link LanguagePack}) for recognition, then
 * {@link FreeTextTranslation} for partial (throttled) and final
 * segment text. No API key and no audio leaves the device; only
 * recognized text is sent to the translation endpoint, and
 * mostly-Chinese segments skip
 * that call entirely (simplified/traditional conversion is local).
 *
 * <p>Settings are read live, not snapshotted at construction: the
 * source language pack is re-checked on every pump (switching
 * recognizers mid-playback when the new pack is downloaded, keeping
 * the old one otherwise), and the translation backend, subtitle
 * display mode and target language (zh-CN/zh-TW) are re-read for
 * every final segment, so changes saved during playback apply to
 * the next segment.
 *
 * <p>Threading: one worker thread owns the recognizer stream, the
 * encoder and all segment state. {@link #close(String)} only bumps
 * the generation and queues resource release on the same worker, so
 * a translation HTTP call in flight can never publish into a closed
 * session or race native decode. Native calls are additionally
 * serialized on the shared recognizer instance (see
 * {@link SherpaRecognizerPool}).
 *
 * <p>Failure/loading states are explicit, never silent: a missing
 * model fails immediately with
 * {@code R.string.audio_translation_local_model_missing}, and while
 * the model loads {@link #getSubtitle()} reports the loading state
 * instead of an empty subtitle.
 */
final class LocalSherpaAudioTranslation implements RealtimeAudioSession {

    private static final String TAG = "SubtitleTranslation";
    private static final AtomicInteger NEXT_SESSION = new AtomicInteger();
    private static final int ACTIVE = 0;
    private static final int FINISHED = -1;
    private static final int CLOSED = -2;
    private static final int SAMPLE_RATE = 16_000;
    /** Feed the recognizer in 50 ms slices so partials surface sooner. */
    private static final int FEED_SAMPLES = SAMPLE_RATE / 20;
    private static final int FEED_BYTES = FEED_SAMPLES * 2;
    /** Drop PCM that ends more than this far behind playback. */
    private static final long MAX_AUDIO_DELAY_US = 1_500_000;
    /** Chunk start further than this from the previous chunk end is a discontinuity. */
    private static final long CONTINUITY_TOLERANCE_US = 3_000_000;
    private static final int MAX_SEGMENT_CHARS = 160;
    /** Continuous speech may never hit an endpoint; force a final segment. */
    private static final long MAX_SEGMENT_MS = 4_000;
    private static final long TRANSLATE_TIMEOUT_MS = 6_000;
    // Finals queue on one translation thread in submission order.
    // A backend slower than the segment rate (LLM, congested free
    // endpoint) made that queue grow without bound: captions lagged
    // minutes behind speech, and a closed session still drained
    // every queued final through a full HTTP call before the
    // isActive check dropped it. A final that waited this long is
    // stale -- drop it before translating so the queue recovers to
    // fresh speech instead of publishing ever-older captions.
    /** Partial translation is throttled and single-flight. */
    private static final long PARTIAL_TRANSLATE_MIN_INTERVAL_MS = 800;
    private static final long PARTIAL_TRANSLATE_TIMEOUT_MS = 2_000;
    private static final int PARTIAL_TRANSLATE_MIN_CHARS = 24;
    // CJK partials: recognizer pieces of a few characters translated to one or two
    // Chinese characters at a time (owner, 1 Jan). Collect a full clause first.
    private static final int CJK_PARTIAL_TRANSLATE_MIN_CHARS = 16;
    private static final long CJK_PARTIAL_TRANSLATE_MIN_INTERVAL_MS = 1_200;
    /** Endpoint fragments shorter than this are held and merged into the next segment instead of published alone. */
    private static final int FRAGMENT_MAX_CHARS = 40;
    private static final long FRAGMENT_HOLD_MS = 1_500;
    private static final double CJK_SKIP_RATIO = 0.5;
    // Shown as the subtitle while the model loads so the default
    // local path never looks silently dead.
    private static String loadingText() { return ResUtil.getString(R.string.local_speech_loading); }

    private final TimedPcmBuffer queue;
    private final AudioFormat format;
    /** Fallback only; the live target language is read per final segment. */
    private final String initialTargetLanguage;
    private final boolean collectTranscript;
    private final int sessionId = NEXT_SESSION.incrementAndGet();
    private final long openedAtMs = SystemClock.elapsedRealtime();
    private final AudioCaptionBuffer captions = new AudioCaptionBuffer();
    // Background priority: model load + sherpa decode are the
    // heaviest CPU work in the app and start with the channel;
    // at default priority they competed with demux/decode/first
    // picture on low-end boxes. Captions still keep up (the
    // recognizer has its own decode threads), playback wins ties.
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            task.run();
        }, "Local audio translation");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService translationExecutor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Local speech translation");
        thread.setDaemon(true);
        return thread;
    });
    /** Partials run apart from finals so neither queues behind the other. */
    private final ExecutorService partialTranslationExecutor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Local speech partial translation");
        thread.setDaemon(true);
        return thread;
    });
    /** Serializes partial publishes against final/reset invalidation. */
    private final Object captionPublishLock = new Object();
    private final AtomicInteger segmentSequence = new AtomicInteger();
    private final AtomicBoolean partialTranslationInFlight = new AtomicBoolean();
    private final AtomicBoolean partialRetryScheduled = new AtomicBoolean();
    /** Bumped on stream reset / pack switch so queued final translations from before the reset never publish. */
    private final AtomicInteger resetEpoch = new AtomicInteger();
    private final ScheduledExecutorService partialRetryScheduler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "Local speech partial retry");
        thread.setDaemon(true);
        return thread;
    });
    private volatile String pendingPartialText;
    /** Latest final waiting while one translates; older pending finals are superseded, never queued behind a slow backend. */
    private final java.util.concurrent.atomic.AtomicReference<Runnable> pendingFinal = new java.util.concurrent.atomic.AtomicReference<>();
    private final AtomicBoolean finalTranslationRunning = new AtomicBoolean();
    private volatile String lastRequestedPartialText = "";
    private volatile long lastPartialTranslateAtMs;
    private final AtomicInteger sessionState = new AtomicInteger(ACTIVE);
    private final AtomicInteger generation = new AtomicInteger();
    private final AtomicBoolean pumpRequested = new AtomicBoolean();
    private final TimestampConsumer audioInputListener = firstEndUs -> requestPump();
    private final StringJoiner transcript = new StringJoiner(" ");

    private volatile long playbackPositionUs = C.TIME_UNSET;
    private volatile long finishingAtMs = -1;
    private volatile boolean ready;
    private volatile long pcmChunksFed;
    private volatile long pcmChunksDropped;
    private volatile long lastPartialAtMs;
    private volatile long lastCaptionAtMs;
    private volatile String lastDiagnostic = "";
    private volatile long firstTranslationAtNanos = C.TIME_UNSET;

    // Worker-thread only below (currentPackCode is set in the
    // constructor before the worker starts).
    private String currentPackCode;
    @Nullable private String warnedPackCode;
    @Nullable private OnlineRecognizer recognizer;
    @Nullable private OnlineStream stream;
    private Pcm16MonoConverter encoder;
    private byte[] pendingPcm = new byte[0];
    private long lastFedEndUs = C.TIME_UNSET;
    private String partialText = "";
    private String carryText = "";
    private long carrySinceMs;
    private long segmentStartedAtMs;
    private boolean overflowLogged;
    private long lastStaleLogAtMs;

    LocalSherpaAudioTranslation(AudioTranslationService.Selection selection, TimedPcmBuffer queue, AudioFormat format, boolean collectTranscript) {
        this.queue = queue;
        this.format = format;
        this.initialTargetLanguage = selection.targetLanguage();
        this.collectTranscript = collectTranscript;
        this.encoder = new Pcm16MonoConverter(format, SAMPLE_RATE);
        this.currentPackCode = LanguagePack.fromCode(AudioTranslationSetting.getSourceLanguagePack()).code;
        if (!SherpaModelManager.isInstalled(currentPackCode)) {
            // Default path must say what is wrong, not fail silently
            // or spin in a loading state that can never complete.
            sessionState.set(R.string.audio_translation_local_model_missing);
            Log.w(TAG, logPrefix() + " stage=model_missing pack=" + currentPackCode);
            worker.shutdown();
            partialRetryScheduler.shutdown();
            return;
        }
        queue.setInputListener(audioInputListener);
        requestPump();
    }

    @Override
    public void setPlaybackPositionUs(long positionUs) {
        long previous = playbackPositionUs;
        playbackPositionUs = positionUs;
        // Feeding runs ahead of playback; position only gates the
        // first pump and stale-PCM dropping, which the input
        // listener already drives. Avoid waking the worker at the
        // caller's 40 ms update cadence.
        if (previous == C.TIME_UNSET) requestPump();
    }

    @Override
    public String getSubtitle() {
        if (!ready && getError() == 0 && !isFinished() && sessionState.get() != CLOSED) return loadingText();
        long nowMs = SystemClock.elapsedRealtime();
        long endedAtMs = finishingAtMs;
        long positionUs = playbackPositionUs;
        if (endedAtMs >= 0 && positionUs != C.TIME_UNSET) positionUs += (nowMs - endedAtMs) * 1_000L;
        String text = captions.getSubtitle(positionUs, nowMs, endedAtMs >= 0, isFinished());
        if (!text.isEmpty() || endedAtMs >= 0 || isFinished()) return text;
        // Never silent: after a grace period, say which stage is stuck.
        if (nowMs - openedAtMs < 8_000) return text;
        if (pcmChunksFed == 0) return ResUtil.getString(R.string.local_speech_diag_no_pcm);
        if (lastPartialAtMs == 0) return ResUtil.getString(R.string.local_speech_diag_no_text);
        if (nowMs - lastCaptionAtMs > 8_000) {
            String diagnostic = lastDiagnostic;
            return diagnostic.isEmpty() ? ResUtil.getString(R.string.local_speech_diag_no_caption) : diagnostic;
        }
        return text;
    }

    @Override
    public boolean hasPendingSubtitles() {
        return captions.hasWaitingPages();
    }

    @Override
    public void setSubtitleOffsetMs(long offsetMs) {
        captions.setOffsetMs(offsetMs);
    }

    @Override
    public void finish(long positionUs) {
        if (finishingAtMs >= 0) return;
        playbackPositionUs = positionUs;
        finishingAtMs = SystemClock.elapsedRealtime();
        requestPump();
    }

    @Override
    public boolean isFinishing() {
        return finishingAtMs >= 0;
    }

    @Override
    public boolean isFinished() {
        return sessionState.get() == FINISHED;
    }

    @Override
    public int getError() {
        return Math.max(0, sessionState.get());
    }

    @Override
    public boolean hasInputDiscontinuity() {
        // Recovered internally by resetting the recognizer stream.
        return false;
    }

    @Override
    public boolean hasPcmOverflow() {
        // Recovered internally: dropped chunks show up as a timeline
        // gap, which resets the stream instead of killing the session.
        return false;
    }

    @Override
    public boolean hasReceivedTranslation() {
        return firstTranslationAtNanos != C.TIME_UNSET;
    }

    @Override
    public boolean wasBlockedByRetryAfter() {
        return false;
    }

    @Override
    public long retryAfterMs() {
        return 0;
    }

    @Override
    public boolean isReady() {
        return ready;
    }

    @Override
    public long getFirstTranslationAtNanos() {
        return firstTranslationAtNanos;
    }

    @Override
    public boolean hasCompleted() {
        return sessionState.get() == FINISHED;
    }

    @Override
    public String getCompletedTranslation() {
        return collectTranscript ? transcript.toString() : "";
    }

    @Override
    public void close() {
        close("close");
    }

    @Override
    public void close(String reason) {
        int previous = sessionState.getAndSet(CLOSED);
        if (previous == CLOSED) return;
        generation.incrementAndGet();
        queue.clearInputListener(audioInputListener);
        if (previous == ACTIVE) Log.i(TAG, logPrefix() + " stage=cancelled reason=" + reason);
        try {
            worker.execute(() -> {
                releaseResources();
                worker.shutdown();
            });
        } catch (RejectedExecutionException e) {
            // Worker already shut down after a clean finish; native
            // resources were released there, this is a no-op sweep.
            releaseResources();
        }
    }

    private boolean isActive(int gen) {
        return sessionState.get() == ACTIVE && generation.get() == gen;
    }

    private void requestPump() {
        if (sessionState.get() != ACTIVE || !pumpRequested.compareAndSet(false, true)) return;
        try {
            worker.execute(this::runRequestedPump);
        } catch (RejectedExecutionException e) {
            pumpRequested.set(false);
        }
    }

    private void runRequestedPump() {
        pumpRequested.set(false);
        int gen = generation.get();
        if (!isActive(gen)) return;
        try {
            pump(gen);
        } catch (RuntimeException | LinkageError e) {
            Log.w(TAG, logPrefix() + " stage=pump failure=" + e.getClass().getSimpleName());
            fail(R.string.audio_translation_local_failed, "pump_" + e.getClass().getSimpleName());
        }
    }

    private void pump(int gen) {
        if (!isFinishing()) checkLanguagePack(gen);
        if (!ensureRecognizer(gen)) return;
        boolean finishing = isFinishing();
        if (!finishing && playbackPositionUs == C.TIME_UNSET) return;
        if (queue.hasOverflowed() && !overflowLogged) {
            overflowLogged = true;
            Log.i(TAG, logPrefix() + " stage=pcm_overflow_recovered");
        }
        long positionUs = playbackPositionUs;
        int dropped = 0;
        TimedPcmBuffer.Chunk chunk;
        while (isActive(gen) && (chunk = queue.peek()) != null) {
            if (!finishing && chunk.endUs() < positionUs - MAX_AUDIO_DELAY_US) {
                // Live capture timestamps are anchored at stream start
                // and drift behind the playhead; dropping these chunks
                // starves the recognizer and yields no captions at all.
                // Feed realtime audio regardless of anchor drift.
                dropped++;
            }
            queue.remove();
            feedChunk(gen, chunk);
        }
        if (dropped > 0) { pcmChunksDropped += dropped; logStaleDrop(dropped); }
        if (isActive(gen) && isFinishing() && queue.peek() == null) drainFinish(gen);
    }

    /**
     * Applies a source-language change made during playback. The
     * new pack's recognizer is acquired before the old one is
     * released, so a load failure (or a pack that was never
     * downloaded) keeps the current recognizer running instead of
     * killing the session. Pending PCM is kept and fed to the new
     * recognizer; only the in-progress segment is dropped.
     */
    private void checkLanguagePack(int gen) {
        String selected = LanguagePack.fromCode(AudioTranslationSetting.getSourceLanguagePack()).code;
        if (selected.equals(currentPackCode)) {
            warnedPackCode = null;
            return;
        }
        if (!SherpaModelManager.isInstalled(selected)) {
            if (!selected.equals(warnedPackCode)) {
                warnedPackCode = selected;
                Log.w(TAG, logPrefix() + " stage=pack_switch_skipped pack=" + selected + " reason=not_downloaded current=" + currentPackCode);
            }
            return;
        }
        if (stream == null) {
            // Nothing loaded yet; ensureRecognizer picks the new pack up.
            Log.i(TAG, logPrefix() + " stage=pack_switched from=" + currentPackCode + " to=" + selected);
            currentPackCode = selected;
            warnedPackCode = null;
            return;
        }
        OnlineRecognizer next;
        try {
            next = SherpaRecognizerPool.acquire(selected);
        } catch (IOException e) {
            if (!selected.equals(warnedPackCode)) {
                warnedPackCode = selected;
                Log.w(TAG, logPrefix() + " stage=pack_switch_failed pack=" + selected + " failure=" + e.getMessage() + " current=" + currentPackCode);
            }
            return;
        }
        if (!isActive(gen)) {
            SherpaRecognizerPool.release(next);
            return;
        }
        OnlineStream nextStream;
        synchronized (next) {
            nextStream = next.createStream();
        }
        OnlineRecognizer previous = recognizer;
        OnlineStream previousStream = stream;
        recognizer = next;
        stream = nextStream;
        if (previous != null) {
            if (previousStream != null) {
                synchronized (previous) {
                    previousStream.release();
                }
            }
            SherpaRecognizerPool.release(previous);
        }
        Log.i(TAG, logPrefix() + " stage=pack_switched from=" + currentPackCode + " to=" + selected);
        currentPackCode = selected;
        warnedPackCode = null;
        partialText = "";
        synchronized (captionPublishLock) {
            resetEpoch.incrementAndGet();
            invalidatePartialTranslationsLocked();
            captions.finishSegment();
        }
    }

    private boolean ensureRecognizer(int gen) {
        if (stream != null) return true;
        try {
            recognizer = SherpaRecognizerPool.acquire(currentPackCode);
        } catch (IOException e) {
            int resource = SherpaModelManager.isInstalled(currentPackCode)
                    ? R.string.audio_translation_local_failed
                    : R.string.audio_translation_local_model_missing;
            Log.w(TAG, logPrefix() + " stage=model_load pack=" + currentPackCode + " failure=" + e.getMessage());
            fail(resource, "model_load");
            return false;
        }
        synchronized (recognizer) {
            stream = recognizer.createStream();
        }
        if (!isActive(gen)) return false;
        ready = true;
        Log.i(TAG, logPrefix() + " stage=ready pack=" + currentPackCode);
        return true;
    }

    private void feedChunk(int gen, TimedPcmBuffer.Chunk chunk) {
        if (lastFedEndUs != C.TIME_UNSET && Math.abs(chunk.startUs() - lastFedEndUs) > CONTINUITY_TOLERANCE_US) {
            Log.i(TAG, logPrefix() + " stage=pcm_discontinuity_soft_reset gapMs=" + (chunk.startUs() - lastFedEndUs) / 1_000L);
            resetStream(true);
        }
        lastFedEndUs = chunk.endUs();
        pcmChunksFed++;
        appendPending(encoder.encode(chunk.pcm()));
        feedPending(gen, false);
    }

    private void feedPending(int gen, boolean flush) {
        while (isActive(gen) && pendingPcm.length >= FEED_BYTES) {
            byte[] slice = Arrays.copyOf(pendingPcm, FEED_BYTES);
            pendingPcm = Arrays.copyOfRange(pendingPcm, FEED_BYTES, pendingPcm.length);
            acceptAndDecode(gen, toFloatSamples(slice));
        }
        if (flush && isActive(gen) && pendingPcm.length >= 2) {
            byte[] rest = pendingPcm;
            pendingPcm = new byte[0];
            acceptAndDecode(gen, toFloatSamples(rest));
        }
    }

    private void acceptAndDecode(int gen, float[] samples) {
        OnlineRecognizer current = recognizer;
        OnlineStream currentStream = stream;
        if (current == null || currentStream == null || samples.length == 0) return;
        String text;
        boolean endpoint;
        synchronized (current) {
            currentStream.acceptWaveform(samples, SAMPLE_RATE);
            while (current.isReady(currentStream)) current.decode(currentStream);
            text = current.getResult(currentStream).getText().strip();
            endpoint = current.isEndpoint(currentStream);
        }
        if (!isActive(gen)) return;
        long nowMs = SystemClock.elapsedRealtime();
        if (!text.isEmpty()) { lastPartialAtMs = nowMs; if (segmentStartedAtMs == 0) segmentStartedAtMs = nowMs; }
        if (!carryText.isEmpty() && text.isEmpty() && carrySinceMs > 0 && nowMs - carrySinceMs >= FRAGMENT_HOLD_MS) {
            String held = carryText;
            carryText = "";
            carrySinceMs = 0;
            publishFinal(gen, held);
        }
        boolean forcedLength = text.length() >= MAX_SEGMENT_CHARS;
        // News-style continuous speech can go a long time without a
        // silence endpoint; without this the segment never finalizes
        // and (before partial translation) never got translated.
        boolean forcedAge = segmentStartedAtMs > 0
                && nowMs - segmentStartedAtMs >= MAX_SEGMENT_MS
                && text.length() >= 12;
        if (endpoint || forcedLength || forcedAge) {
            synchronized (current) {
                current.reset(currentStream);
            }
            if (!endpoint) Log.i(TAG, logPrefix() + " stage=segment_forced length=" + text.length() + " ageMs=" + (segmentStartedAtMs > 0 ? nowMs - segmentStartedAtMs : 0));
            String merged = joinSegments(carryText, text);
            if (endpoint && isFragment(merged)) {
                // Short endpoint fragments ("copy", "the text") must
                // not publish alone as nonsense captions; hold and
                // merge into the next segment, flushing only if no
                // continuation arrives within the hold window.
                carryText = merged;
                if (carrySinceMs == 0) carrySinceMs = nowMs;
            } else {
                carryText = "";
                carrySinceMs = 0;
                publishFinal(gen, merged);
            }
            partialText = "";
        } else if (!text.isEmpty()) {
            text = joinSegments(carryText, text);
            boolean changed = !text.equals(partialText);
            partialText = text;
            TranslationConfig config = readTranslationConfig();
            if (AudioTranslationSetting.BACKEND_OFF.equals(config.backend()) || "original".equals(config.mode())) {
                if (changed) {
                    lastCaptionAtMs = nowMs;
                    // Translation-only never shows the recognized original,
                    // even with the backend off/unavailable: blank instead.
                    captions.update("translated".equals(config.mode()) ? "" : text, C.TIME_UNSET, nowMs, AudioTranslationProtocol.Type.UPDATE);
                }
            } else {
                // Translated/bilingual modes must not flash the raw
                // recognized text while waiting for an endpoint:
                // translate the partial (throttled, single-flight)
                // and publish only the translation (plus the
                // original in bilingual mode).
                maybeRequestPartialTranslation(gen, text, config, nowMs);
            }
        }
    }

    private record TranslationConfig(String backend, String mode, String targetLanguage) {
    }

    private TranslationConfig readTranslationConfig() {
        String targetLanguage = AudioTranslationSetting.getTargetLanguage();
        if (targetLanguage == null || targetLanguage.isBlank()) targetLanguage = initialTargetLanguage;
        return new TranslationConfig(
                normalizeBackend(AudioTranslationSetting.getTranslationBackend()),
                normalizeDisplayMode(AudioTranslationSetting.getSubtitleDisplayMode()),
                targetLanguage);
    }

    /**
     * Three display modes, exactly: original only shows the original;
     * translation only shows a real translation (blank while pending,
     * failed or backend off -- never the original); bilingual shows
     * the original on top and the translation below it.
     */
    private static String displayText(@Nullable String translated, String source, String mode, String targetLanguage) {
        if ("original".equals(mode)) return source;
        // Same-language Chinese: the converted text IS the translation,
        // even when conversion leaves it unchanged; stripping it as an
        // echo blanked every Chinese sentence in translation-only mode.
        String clean = translated == null ? "" : isChineseTarget(targetLanguage) && isChineseSource(source)
                ? translated.strip() : stripEchoedOriginal(translated, source);
        if ("translated".equals(mode)) return clean;
        return clean.isEmpty() ? source : source + "\n" + clean;
    }

    /** Partial drafts show only the tail so a long segment cannot flood the overlay; finals are uncapped. */
    private static String partialDisplayText(@Nullable String translated, String source, String mode, String targetLanguage) {
        if ("original".equals(mode)) return tail(source, 120);
        String clean = translated == null ? "" : isChineseTarget(targetLanguage) && isChineseSource(source)
                ? translated.strip() : stripEchoedOriginal(translated, source);
        if ("translated".equals(mode)) return clean.isEmpty() ? "" : tail(clean, 120);
        return clean.isEmpty() ? tail(source, 120) : tail(source, 90) + "\n" + tail(clean, 90);
    }

    /** Drop the original echoed back inside a translation (whole or per line). */
    private static String stripEchoedOriginal(String translated, String source) {
        String clean = translated.strip();
        String original = source.strip();
        if (clean.equals(original)) return "";
        StringBuilder kept = new StringBuilder();
        for (String line : clean.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.equals(original)) continue;
            if (kept.length() > 0) kept.append("\n");
            kept.append(trimmed);
        }
        return kept.toString();
    }

    private static String tail(String text, int maxCodePoints) {
        int length = text.codePointCount(0, text.length());
        if (length <= maxCodePoints) return text;
        return text.substring(text.offsetByCodePoints(0, length - maxCodePoints)).strip();
    }

    /** Worker thread only. Keeps only the latest partial while one is in flight. */
    private void maybeRequestPartialTranslation(int gen, String text, TranslationConfig config, long nowMs) {
        boolean cjk = isCjkText(text);
        int minChars = cjk && !endsSentence(text) ? CJK_PARTIAL_TRANSLATE_MIN_CHARS : PARTIAL_TRANSLATE_MIN_CHARS;
        if (text.codePointCount(0, text.length()) < minChars) return;
        pendingPartialText = text;
        if (partialTranslationInFlight.get()) return;
        long intervalMs = cjk ? CJK_PARTIAL_TRANSLATE_MIN_INTERVAL_MS : PARTIAL_TRANSLATE_MIN_INTERVAL_MS;
        long waitMs = intervalMs - (nowMs - lastPartialTranslateAtMs);
        if (waitMs > 0) {
            // Do not rely on a later partial arriving to retry: if
            // speech pauses here, this pending text is the sentence.
            schedulePartialRetry(gen, waitMs);
            return;
        }
        if (text.equals(lastRequestedPartialText)) {
            pendingPartialText = null;
            return;
        }
        if (!partialTranslationInFlight.compareAndSet(false, true)) return;
        pendingPartialText = null;
        lastRequestedPartialText = text;
        lastPartialTranslateAtMs = nowMs;
        int sequence = segmentSequence.get();
        long positionUs = C.TIME_UNSET; // arrival-based: fed audio is ahead of playhead, media timestamps would delay captions indefinitely on live
        try {
            partialTranslationExecutor.execute(() -> {
                try {
                    String translated = translateSegment(config.backend(), text, config.targetLanguage(), PARTIAL_TRANSLATE_TIMEOUT_MS);
                    synchronized (captionPublishLock) {
                        if (isActive(gen) && sequence == segmentSequence.get()) {
                            lastCaptionAtMs = SystemClock.elapsedRealtime();
                            captions.update(partialDisplayText(translated, text, config.mode(), config.targetLanguage()), positionUs,
                                    SystemClock.elapsedRealtime(), AudioTranslationProtocol.Type.UPDATE);
                            if (firstTranslationAtNanos == C.TIME_UNSET) firstTranslationAtNanos = System.nanoTime();
                        }
                    }
                } finally {
                    partialTranslationInFlight.set(false);
                    String pending = pendingPartialText;
                    if (pending != null && isActive(gen) && sequence == segmentSequence.get()) {
                        maybeRequestPartialTranslation(gen, pending, readTranslationConfig(), SystemClock.elapsedRealtime());
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            partialTranslationInFlight.set(false);
        }
    }

    private void schedulePartialRetry(int gen, long delayMs) {
        if (!partialRetryScheduled.compareAndSet(false, true)) return;
        try {
            partialRetryScheduler.schedule(() -> {
                partialRetryScheduled.set(false);
                String pending = pendingPartialText;
                if (pending != null && isActive(gen)) {
                    maybeRequestPartialTranslation(gen, pending, readTranslationConfig(), SystemClock.elapsedRealtime());
                }
            }, Math.max(1, delayMs), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            partialRetryScheduled.set(false);
        }
    }

    /** Caller must hold {@link #captionPublishLock}. */
    private void invalidatePartialTranslationsLocked() {
        segmentSequence.incrementAndGet();
        pendingPartialText = null;
        lastRequestedPartialText = "";
        segmentStartedAtMs = 0;
    }

    private static String joinSegments(String first, String second) {
        if (first.isEmpty()) return second;
        if (second.isEmpty()) return first;
        // CJK text has no word spaces; hard-joining with one corrupts
        // Japanese/Chinese sentences and their translations.
        boolean cjkBoundary = isCjkChar(first.codePointBefore(first.length()))
                && isCjkChar(second.codePointAt(0));
        return cjkBoundary ? first + second : first + " " + second;
    }

    private static boolean isFragment(String text) {
        String trimmed = text.strip();
        if (trimmed.length() >= FRAGMENT_MAX_CHARS) return false;
        // Space-less CJK is always one "word" by whitespace splitting,
        // so complete short Japanese/Chinese sentences were held as
        // fragments; judge them by length instead.
        if (!trimmed.contains(" ") && trimmed.codePoints().anyMatch(LocalSherpaAudioTranslation::isCjkChar)) {
            // Accumulate until the sentence ends or 16 characters collect; the
            // 1.5 s silence hold still flushes a short final sentence.
            return !endsSentence(trimmed)
                    && trimmed.codePointCount(0, trimmed.length()) < 16;
        }
        // Spaced languages accumulate too: sentence end, 40 chars or 8 words.
        if (endsSentence(trimmed) || trimmed.length() >= FRAGMENT_MAX_CHARS) return false;
        return trimmed.split("\\s+").length < 8;
    }

    private static boolean endsSentence(String text) {
        String t = text.strip();
        while (!t.isEmpty() && "」』）)\"".indexOf(t.charAt(t.length() - 1)) >= 0) t = t.substring(0, t.length() - 1);
        if (t.isEmpty()) return false;
        return "。！？!?…".indexOf(t.charAt(t.length() - 1)) >= 0;
    }

    private static boolean isCjkText(String text) {
        return !text.contains(" ") && text.codePoints().anyMatch(LocalSherpaAudioTranslation::isCjkChar);
    }

    private static boolean isCjkChar(int codePoint) {
        return codePoint >= 0x3400 && codePoint <= 0x4DBF
                || codePoint >= 0x4E00 && codePoint <= 0x9FFF
                || codePoint >= 0xF900 && codePoint <= 0xFAFF
                || codePoint >= 0x3040 && codePoint <= 0x30FF
                || codePoint >= 0xAC00 && codePoint <= 0xD7AF;
    }

    /**
     * Mostly-Han text with no kana/hangul. Japanese sentences are
     * kanji-heavy and used to pass the old Han-ratio test, skipping
     * the backend entirely and showing untranslated Japanese (then
     * blanked as an echo in translation-only mode).
     */
    private static boolean isChineseSource(String text) {
        boolean kanaOrHangul = text.codePoints().anyMatch(cp ->
                cp >= 0x3040 && cp <= 0x30FF || cp >= 0xAC00 && cp <= 0xD7AF);
        return !kanaOrHangul && cjkRatio(text) >= CJK_SKIP_RATIO;
    }

    private void publishFinal(int gen, String source) {
        publishFinal(gen, source, true);
    }

    /**
     * Final translation runs on the translation executor, never on
     * the recognizer worker: a slow backend used to stall PCM
     * feeding for the whole HTTP call, so continuous speech backed
     * up and captions arrived in rare bursts. Tasks queue in
     * submission order on the single translation thread, so finals
     * publish in order and a partial submitted after a final can
     * never overtake it; a partial already in flight is dropped by
     * the segment-sequence check. {@code async=false} is only for
     * end-of-playback drain, where the session finishes right after.
     */
    private void publishFinal(int gen, String source, boolean async) {
        // Invalidate any in-flight partial translation first so it
        // can never overwrite this final segment.
        synchronized (captionPublishLock) {
            invalidatePartialTranslationsLocked();
            if (source.isBlank()) captions.finishSegment();
        }
        if (source.isBlank()) return;
        // Backend, display mode and target language are read for
        // every final segment so changes saved during playback
        // (including zh-CN/zh-TW) apply immediately.
        TranslationConfig config = readTranslationConfig();
        int epoch = resetEpoch.get();
        long submittedAtMs = SystemClock.elapsedRealtime();
        Runnable task = () -> {
            // Check before the HTTP call, not only after it: a
            // session closed/reset while this final sat in the queue
            // (zap, stop, pack switch) must not spend a translation
            // round-trip on a caption that will be dropped anyway.
            // The synchronous end-of-playback drain (async=false)
            // runs immediately, so it is never stale here; a
            // finishing session is still ACTIVE, so its queued
            // finals keep publishing as before.
            if (!isActive(gen) || epoch != resetEpoch.get()) return;
            if (async && !collectTranscript && AudioCaptionBuffer.isStaleFinal(submittedAtMs, SystemClock.elapsedRealtime())) {
                Log.i(TAG, logPrefix() + " stage=final_dropped reason=stale");
                return;
            }
            @Nullable String translated = AudioTranslationSetting.BACKEND_OFF.equals(config.backend()) || "original".equals(config.mode())
                    ? null
                    : translateSegment(config.backend(), source, config.targetLanguage(), TRANSLATE_TIMEOUT_MS);
            if (!isActive(gen) || epoch != resetEpoch.get()) return;
            String display = displayText(translated, source, config.mode(), config.targetLanguage());
            synchronized (captionPublishLock) {
                if (epoch != resetEpoch.get()) return;
                lastCaptionAtMs = SystemClock.elapsedRealtime();
                captions.update(display, C.TIME_UNSET, SystemClock.elapsedRealtime(), AudioTranslationProtocol.Type.FINAL);
                captions.finishSegment();
            }
            if (collectTranscript) transcript.add(translated != null ? translated : source);
            if (firstTranslationAtNanos == C.TIME_UNSET) {
                firstTranslationAtNanos = System.nanoTime();
                Log.i(TAG, logPrefix() + " stage=first_caption");
            }
        };
        if (!async || collectTranscript) {
            if (!async) {
                task.run();
                return;
            }
            try {
                translationExecutor.execute(task);
            } catch (RejectedExecutionException e) {
                Log.i(TAG, logPrefix() + " stage=final_dropped reason=executor_shutdown");
            }
            return;
        }
        // Single worker, latest pending only: a slow backend must not
        // make every queued sentence run a full HTTP call in turn
        // (captions minutes behind, then stale-dropped). The newest
        // sentence replaces any still-waiting one.
        pendingFinal.set(task);
        if (!finalTranslationRunning.compareAndSet(false, true)) return;
        try {
            translationExecutor.execute(() -> {
                try {
                    Runnable next;
                    while ((next = pendingFinal.getAndSet(null)) != null) next.run();
                } finally {
                    finalTranslationRunning.set(false);
                    Runnable next = pendingFinal.get();
                    if (next != null && finalTranslationRunning.compareAndSet(false, true)) {
                        try {
                            translationExecutor.execute(() -> {
                                try {
                                    Runnable queued;
                                    while ((queued = pendingFinal.getAndSet(null)) != null) queued.run();
                                } finally {
                                    finalTranslationRunning.set(false);
                                }
                            });
                        } catch (RejectedExecutionException e) {
                            finalTranslationRunning.set(false);
                        }
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            finalTranslationRunning.set(false);
            Log.i(TAG, logPrefix() + " stage=final_dropped reason=executor_shutdown");
        }
    }

    private final AtomicBoolean backendFailureNotified = new AtomicBoolean();

    private String translateSegment(String backend, String source, String targetLanguage, long timeoutMs) {
        // The local simplified/traditional shortcut must not override
        // an explicitly selected large-model/MTranServer backend:
        // choosing it means every final segment goes to that backend,
        // even Chinese-to-Chinese.
        boolean explicitBackend = AudioTranslationSetting.BACKEND_LLM.equals(backend)
                || AudioTranslationSetting.BACKEND_MTRAN.equals(backend);
        if (!explicitBackend && isChineseTarget(targetLanguage) && isChineseSource(source)) {
            lastDiagnostic = "";
            return convertForTarget(source, targetLanguage);
        }
        try {
            String translated = FreeTextTranslation.translate(backend, source, targetLanguage, timeoutMs);
            if (translated != null && !translated.isBlank()) {
                lastDiagnostic = "";
                return convertForTarget(translated.strip(), targetLanguage);
            }
            Log.w(TAG, logPrefix() + " stage=translate_empty");
            lastDiagnostic = "即時翻譯失敗（" + backend + "：空譯文）";
            notifyBackendFailure();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, logPrefix() + " stage=translate_failed backend=" + backend + " failure=" + e.getClass().getSimpleName());
            String detail = e.getMessage();
            lastDiagnostic = "即時翻譯失敗（" + backend + "：" + (detail == null || detail.isBlank() ? e.getClass().getSimpleName() : detail) + "）";
            // Never fail silently back to the original: tell the user
            // once per session that the selected backend (e.g. the
            // large model) is not answering, so they can check its
            // address/key/model instead of seeing untranslated text
            // with no explanation.
            notifyBackendFailure();
        }
        // No real translation: return null so translation-only mode
        // stays blank instead of flashing the original; original and
        // bilingual modes still show the recognized text.
        return null;
    }

    private void notifyBackendFailure() {
        if (backendFailureNotified.compareAndSet(false, true)) {
            Notify.show(R.string.local_speech_backend_failed);
        }
    }

    /** Unknown/legacy values fall back to the Google free backend. */
    private static String normalizeBackend(@Nullable String backend) {
        if (backend == null) return AudioTranslationSetting.BACKEND_GOOGLE;
        String normalized = backend.strip().toLowerCase(java.util.Locale.ROOT);
        return AudioTranslationSetting.TRANSLATION_BACKENDS.contains(normalized) ? normalized : AudioTranslationSetting.BACKEND_GOOGLE;
    }

    /** Unknown values fall back to bilingual (translated + original). */
    private static String normalizeDisplayMode(@Nullable String mode) {
        if (mode == null) return "bilingual";
        String normalized = mode.strip().toLowerCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "translated", "original" -> normalized;
            default -> "bilingual";
        };
    }

    private static boolean isChineseTarget(String targetLanguage) {
        return "zh-TW".equals(targetLanguage) || "zh-CN".equals(targetLanguage);
    }

    private static String convertForTarget(String text, String targetLanguage) {
        if ("zh-TW".equals(targetLanguage)) return Trans.s2t(false, text);
        if ("zh-CN".equals(targetLanguage)) return Trans.t2s(false, text);
        return text;
    }

    private static double cjkRatio(String text) {
        int total = 0;
        int cjk = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            i += Character.charCount(codePoint);
            if (!Character.isLetterOrDigit(codePoint)) continue;
            total++;
            if (codePoint >= 0x3400 && codePoint <= 0x4DBF
                    || codePoint >= 0x4E00 && codePoint <= 0x9FFF
                    || codePoint >= 0xF900 && codePoint <= 0xFAFF) cjk++;
        }
        return total == 0 ? 0 : (double) cjk / total;
    }

    private void drainFinish(int gen) {
        appendPending(encoder.finish());
        feedPending(gen, true);
        OnlineRecognizer current = recognizer;
        OnlineStream currentStream = stream;
        if (current != null && currentStream != null && isActive(gen)) {
            String text;
            synchronized (current) {
                currentStream.inputFinished();
                while (current.isReady(currentStream)) current.decode(currentStream);
                text = current.getResult(currentStream).getText().strip();
            }
            String merged = joinSegments(carryText, text);
            carryText = "";
            carrySinceMs = 0;
            if (!merged.isBlank()) publishFinal(gen, merged, false);
            partialText = "";
        }
        if (!sessionState.compareAndSet(ACTIVE, FINISHED)) return;
        Log.i(TAG, logPrefix() + " stage=finished");
        queue.clearInputListener(audioInputListener);
        releaseResources();
        worker.shutdown();
    }

    private void resetStream(boolean soft) {
        OnlineRecognizer current = recognizer;
        OnlineStream currentStream = stream;
        if (current != null && currentStream != null) {
            synchronized (current) {
                current.reset(currentStream);
            }
        }
        encoder = new Pcm16MonoConverter(format, SAMPLE_RATE);
        pendingPcm = new byte[0];
        partialText = "";
        if (soft) {
            // Seek / loop replay: keep the session, queued finals and
            // on-screen captions; only the recognizer context resets
            // so recognition continues seamlessly after the jump.
            synchronized (captionPublishLock) {
                invalidatePartialTranslationsLocked();
            }
            return;
        }
        synchronized (captionPublishLock) {
            resetEpoch.incrementAndGet();
            invalidatePartialTranslationsLocked();
            captions.finishSegment();
        }
    }

    private void fail(int resource, String stage) {
        if (!sessionState.compareAndSet(ACTIVE, resource)) return;
        Log.w(TAG, logPrefix() + " stage=" + stage + " failure=local resource=" + resource);
        queue.clearInputListener(audioInputListener);
        releaseResources();
        worker.shutdown();
    }

    /** Worker thread only, except the post-finish no-op sweep in close(). */
    private void releaseResources() {
        translationExecutor.shutdown();
        partialTranslationExecutor.shutdown();
        partialRetryScheduler.shutdown();
        OnlineRecognizer current = recognizer;
        OnlineStream currentStream = stream;
        stream = null;
        recognizer = null;
        ready = false;
        if (current == null) return;
        if (currentStream != null) {
            synchronized (current) {
                currentStream.release();
            }
        }
        SherpaRecognizerPool.release(current);
    }

    private void appendPending(byte[] pcm) {
        if (pcm.length == 0) return;
        byte[] merged = Arrays.copyOf(pendingPcm, pendingPcm.length + pcm.length);
        System.arraycopy(pcm, 0, merged, pendingPcm.length, pcm.length);
        pendingPcm = merged;
    }

    private static float[] toFloatSamples(byte[] pcm16) {
        float[] samples = new float[pcm16.length / 2];
        for (int i = 0; i < samples.length; i++) {
            int value = (pcm16[i * 2] & 0xFF) | (pcm16[i * 2 + 1] << 8);
            samples[i] = value / 32768f;
        }
        return samples;
    }

    private void logStaleDrop(int dropped) {
        long nowMs = SystemClock.elapsedRealtime();
        if (nowMs - lastStaleLogAtMs < 5_000) return;
        lastStaleLogAtMs = nowMs;
        Log.i(TAG, logPrefix() + " stage=pcm_stale_dropped chunks=" + dropped);
    }

    private String logPrefix() {
        return "mode=audio provider=LOCAL session=" + sessionId + " elapsedMs=" + (SystemClock.elapsedRealtime() - openedAtMs);
    }
}
