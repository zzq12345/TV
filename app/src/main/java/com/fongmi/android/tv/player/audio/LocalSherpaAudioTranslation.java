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
import com.github.catvod.utils.Trans;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineStream;

import java.io.IOException;
import java.util.Arrays;
import java.util.StringJoiner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local realtime speech translation: on-device sherpa-onnx streaming
 * ASR (the selected {@link LanguagePack}) for recognition, then
 * {@link FreeTextTranslation} for the final segment text. No API key
 * and no audio leaves the device; only final segment text is sent to
 * the free translation endpoint, and mostly-Chinese segments skip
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
    /** Feed the recognizer in 100 ms slices. */
    private static final int FEED_SAMPLES = SAMPLE_RATE / 10;
    private static final int FEED_BYTES = FEED_SAMPLES * 2;
    /** Drop PCM that ends more than this far behind playback. */
    private static final long MAX_AUDIO_DELAY_US = 1_500_000;
    /** Chunk start further than this from the previous chunk end is a discontinuity. */
    private static final long CONTINUITY_TOLERANCE_US = 500_000;
    private static final int MAX_SEGMENT_CHARS = 240;
    private static final long TRANSLATE_TIMEOUT_MS = 6_000;
    private static final double CJK_SKIP_RATIO = 0.5;
    // Shown as the subtitle while the model loads so the default
    // local path never looks silently dead. Not a string resource:
    // sessions have no Context, same constraint as caption text.
    private static final String LOADING_TEXT = "本地語音辨識模型載入中…";

    private final TimedPcmBuffer queue;
    private final AudioFormat format;
    /** Fallback only; the live target language is read per final segment. */
    private final String initialTargetLanguage;
    private final boolean collectTranscript;
    private final int sessionId = NEXT_SESSION.incrementAndGet();
    private final long openedAtMs = SystemClock.elapsedRealtime();
    private final AudioCaptionBuffer captions = new AudioCaptionBuffer();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Local audio translation");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicInteger sessionState = new AtomicInteger(ACTIVE);
    private final AtomicInteger generation = new AtomicInteger();
    private final AtomicBoolean pumpRequested = new AtomicBoolean();
    private final TimestampConsumer audioInputListener = firstEndUs -> requestPump();
    private final StringJoiner transcript = new StringJoiner(" ");

    private volatile long playbackPositionUs = C.TIME_UNSET;
    private volatile long finishingAtMs = -1;
    private volatile boolean ready;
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
        if (!ready && getError() == 0 && !isFinished() && sessionState.get() != CLOSED) return LOADING_TEXT;
        long nowMs = SystemClock.elapsedRealtime();
        long endedAtMs = finishingAtMs;
        long positionUs = playbackPositionUs;
        if (endedAtMs >= 0 && positionUs != C.TIME_UNSET) positionUs += (nowMs - endedAtMs) * 1_000L;
        return captions.getSubtitle(positionUs, nowMs, endedAtMs >= 0, isFinished());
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
                queue.remove();
                dropped++;
                continue;
            }
            queue.remove();
            feedChunk(gen, chunk);
        }
        if (dropped > 0) logStaleDrop(dropped);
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
        captions.finishSegment();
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
            Log.i(TAG, logPrefix() + " stage=pcm_discontinuity_reset gapMs=" + (chunk.startUs() - lastFedEndUs) / 1_000L);
            resetStream();
        }
        lastFedEndUs = chunk.endUs();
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
            if (endpoint || text.length() >= MAX_SEGMENT_CHARS) current.reset(currentStream);
        }
        if (!isActive(gen)) return;
        if (endpoint || text.length() >= MAX_SEGMENT_CHARS) {
            if (!endpoint) Log.i(TAG, logPrefix() + " stage=segment_forced length=" + text.length());
            publishFinal(gen, text);
            partialText = "";
        } else if (!text.isEmpty() && !text.equals(partialText)) {
            partialText = text;
            captions.update(text, lastFedEndUs, SystemClock.elapsedRealtime(), AudioTranslationProtocol.Type.UPDATE);
        }
    }

    private void publishFinal(int gen, String source) {
        if (source.isBlank()) {
            captions.finishSegment();
            return;
        }
        // Backend, display mode and target language are read for
        // every final segment so changes saved during playback
        // (including zh-CN/zh-TW) apply immediately.
        String backend = normalizeBackend(AudioTranslationSetting.getTranslationBackend());
        String mode = normalizeDisplayMode(AudioTranslationSetting.getSubtitleDisplayMode());
        String targetLanguage = AudioTranslationSetting.getTargetLanguage();
        if (targetLanguage == null || targetLanguage.isBlank()) targetLanguage = initialTargetLanguage;
        @Nullable String translated = "off".equals(backend) || "original".equals(mode)
                ? null
                : translateSegment(backend, source, targetLanguage);
        if (!isActive(gen)) return;
        String display;
        if (translated == null || "original".equals(mode)) {
            // Backend off (or original-only): show the recognized text.
            display = source;
        } else if ("translated".equals(mode) || translated.equals(source)) {
            display = translated;
        } else {
            display = translated + "\n" + source;
        }
        captions.update(display, lastFedEndUs, SystemClock.elapsedRealtime(), AudioTranslationProtocol.Type.FINAL);
        captions.finishSegment();
        if (collectTranscript) transcript.add(translated != null ? translated : source);
        if (firstTranslationAtNanos == C.TIME_UNSET) {
            firstTranslationAtNanos = System.nanoTime();
            Log.i(TAG, logPrefix() + " stage=first_caption");
        }
    }

    private final AtomicBoolean backendFailureNotified = new AtomicBoolean();

    private String translateSegment(String backend, String source, String targetLanguage) {
        // The local simplified/traditional shortcut must not override
        // an explicitly selected large-model/MTranServer backend:
        // choosing it means every final segment goes to that backend,
        // even Chinese-to-Chinese.
        boolean explicitBackend = AudioTranslationSetting.BACKEND_LLM.equals(backend)
                || AudioTranslationSetting.BACKEND_MTRAN.equals(backend);
        if (!explicitBackend && isChineseTarget(targetLanguage) && cjkRatio(source) >= CJK_SKIP_RATIO) return convertForTarget(source, targetLanguage);
        try {
            String translated = FreeTextTranslation.translate(backend, source, targetLanguage, TRANSLATE_TIMEOUT_MS);
            if (translated != null && !translated.isBlank()) return convertForTarget(translated.strip(), targetLanguage);
            Log.w(TAG, logPrefix() + " stage=translate_empty");
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, logPrefix() + " stage=translate_failed backend=" + backend + " failure=" + e.getClass().getSimpleName());
            // Never fail silently back to the original: tell the user
            // once per session that the selected backend (e.g. the
            // large model) is not answering, so they can check its
            // address/key/model instead of seeing untranslated text
            // with no explanation.
            if (backendFailureNotified.compareAndSet(false, true)) {
                Notify.show(R.string.local_speech_backend_failed);
            }
        }
        // Never lose the segment: show the recognized text as-is.
        return convertForTarget(source, targetLanguage);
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
            if (!text.isBlank()) publishFinal(gen, text);
            partialText = "";
        }
        if (!sessionState.compareAndSet(ACTIVE, FINISHED)) return;
        Log.i(TAG, logPrefix() + " stage=finished");
        queue.clearInputListener(audioInputListener);
        releaseResources();
        worker.shutdown();
    }

    private void resetStream() {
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
        captions.finishSegment();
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
