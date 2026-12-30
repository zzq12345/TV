package com.fongmi.android.tv.player.subtitle;

import com.google.android.gms.tasks.Task;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.TranslateRemoteModel;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lightweight on-device subtitle translation, ported from Xivimate's
 * {@code LocalTranslation.kt}: ML Kit Translation runs the model on
 * the box/TV itself, so after the one-time model download (about
 * 30 MB per language, into app storage) translation needs no network
 * and no key.
 *
 * <p>Honest boundaries: the first download needs the network and
 * Google's model service to be reachable — on a box/TV where Google
 * services are blocked or absent the download fails and this backend
 * cannot start. The model is in Google's proprietary format, so it
 * cannot be downloaded or imported by hand either. Nothing here
 * downloads a model silently during playback: {@link #translate}
 * throws {@link IOException} when the model is not downloaded yet,
 * and the caller ({@link FreeTextTranslation}) falls back to Google
 * free translation, then the custom large model when one is set. The
 * viewer downloads the model explicitly from settings via
 * {@link #download(String, String)}.
 *
 * <p>Except for the cached {@link #isReady(String, String)}, every
 * method here blocks on an ML Kit {@link Task} with a timeout; call
 * from a background thread, never the main thread.
 */
public final class LocalOfflineTranslation {

    /** Model state for one language pair, for the settings row. */
    public enum ModelState {
        NOT_DOWNLOADED,
        DOWNLOADING,
        READY,
        FAILED
    }

    /** One sentence on-device by default; past this the fallback chain takes over. */
    public static final long DEFAULT_TRANSLATE_TIMEOUT_MS = 4_000L;
    private static final long DOWNLOAD_TIMEOUT_MS = 10 * 60_000L;
    private static final long MODEL_CHECK_TIMEOUT_MS = 10_000L;

    // Latest pair state, updated by refresh/download/delete so the
    // settings page can render it without re-querying ML Kit.
    private static final Object STATE_LOCK = new Object();
    private static ModelState state;
    private static String stateSource;
    private static String stateTarget;
    private static String stateMessage = "";

    // One Translator per language pair; switching pair closes the old
    // client (ML Kit clients hold native resources and must be
    // closed). The lock is held across the blocking translate so a
    // concurrent pair switch or delete cannot close the client
    // mid-sentence; translations are one caption at a time anyway.
    private static final Object CLIENT_LOCK = new Object();
    private static Translator client;
    private static String clientSource;
    private static String clientTarget;

    private LocalOfflineTranslation() {
    }

    /**
     * ML Kit language tag for an app tag (zh / zh-TW / en / ja / …),
     * or null when ML Kit has no model for it (Cantonese "yue"
     * included). Traditional Chinese maps to ML Kit's "zh" model; the
     * result is converted to Traditional afterwards (see
     * {@link #isTraditional(String)}).
     */
    public static String mlKitTag(String appTag) {
        String tag = appTag == null ? "" : appTag.strip().replace('_', '-').toLowerCase(Locale.ROOT);
        if (tag.isEmpty()) return null;
        if (tag.equals("yue") || tag.startsWith("yue-")) return null;
        if (tag.startsWith("zh")) return TranslateLanguage.CHINESE;
        String primary = tag.split("-", 2)[0];
        primary = switch (primary) {
            case "nb", "nn" -> "no";
            case "iw" -> "he";
            case "in" -> "id";
            case "fil" -> "tl";
            default -> primary;
        };
        return SUPPORTED.contains(primary) ? primary : null;
    }

    /** Whether the app target tag asks for Traditional Chinese characters. */
    public static boolean isTraditional(String appTag) {
        String tag = appTag == null ? "" : appTag.strip().replace('_', '-').toLowerCase(Locale.ROOT);
        return tag.equals("zh-hant") || tag.equals("zh-tw") || tag.equals("zh-hk") || tag.equals("zh-mo");
    }

    /**
     * Source language (ML Kit tag) for recognised/subtitle text: the
     * script decides where it can (kana → Japanese, hangul → Korean,
     * han → Chinese unless the recognition pack is Japanese, whose
     * kanji-only lines are Japanese), Latin text follows the
     * recognition pack ({@code packCode}: zh-en/zh/yue/en/fr/es/ja/
     * de/ko) and defaults to English for the bilingual packs, whose
     * Latin lines are the English half. Null when nothing usable is
     * recognised.
     */
    public static String detectSourceTag(String text, String packCode) {
        if (text == null) return null;
        String pack = packCode == null ? null : packCode.strip().toLowerCase(Locale.ROOT);
        boolean latin = false;
        boolean han = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if ((ch >= 0x3040 && ch <= 0x30FF) || (ch >= 0xFF66 && ch <= 0xFF9D)) return TranslateLanguage.JAPANESE;
            if ((ch >= 0xAC00 && ch <= 0xD7AF) || (ch >= 0x1100 && ch <= 0x11FF)) return TranslateLanguage.KOREAN;
            if (ch >= 0x0E00 && ch <= 0x0E7F) return "th";
            if (ch >= 0x0400 && ch <= 0x04FF) return "ru";
            if (ch >= 0x0600 && ch <= 0x06FF) return "ar";
            if (ch >= 0x0900 && ch <= 0x097F) return "hi";
            if ((ch >= 0x4E00 && ch <= 0x9FFF) || (ch >= 0x3400 && ch <= 0x4DBF)) han = true;
            else if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= 0x00C0 && ch <= 0x024F)) latin = true;
        }
        if (han) return "ja".equals(pack) ? TranslateLanguage.JAPANESE : TranslateLanguage.CHINESE;
        if (!latin) return null;
        return switch (pack == null ? "" : pack) {
            case "fr" -> "fr";
            case "es" -> "es";
            case "de" -> "de";
            case "ja" -> TranslateLanguage.JAPANESE;
            case "ko" -> TranslateLanguage.KOREAN;
            // en, zh-en, zh, yue: Latin lines are English.
            default -> TranslateLanguage.ENGLISH;
        };
    }

    /**
     * The source language the settings download row manages: from the
     * recognition pack, picking the pack language that is not already
     * the target (zh-en pack + Chinese target → English). Null for
     * Cantonese, which ML Kit cannot translate, and for an
     * unsupported target.
     */
    public static String settingsSourceTag(String packCode, String targetTag) {
        String target = mlKitTag(targetTag);
        if (target == null) return null;
        String pack = packCode == null ? "" : packCode.strip().toLowerCase(Locale.ROOT);
        List<String> candidates = switch (pack) {
            case "zh-en" -> List.of(TranslateLanguage.ENGLISH, TranslateLanguage.CHINESE);
            case "zh" -> List.of(TranslateLanguage.CHINESE);
            case "yue" -> List.of();
            case "en" -> List.of(TranslateLanguage.ENGLISH);
            case "fr" -> List.of("fr");
            case "es" -> List.of("es");
            case "ja" -> List.of(TranslateLanguage.JAPANESE);
            case "de" -> List.of("de");
            case "ko" -> List.of(TranslateLanguage.KOREAN);
            default -> List.of(TranslateLanguage.ENGLISH);
        };
        if (candidates.isEmpty()) return null;
        for (String candidate : candidates) if (!candidate.equals(target)) return candidate;
        return candidates.get(0);
    }

    /** True when {@code text} is already in the target language and needs no model at all. */
    public static boolean alreadyTarget(String text, String packCode, String targetTag) {
        String target = mlKitTag(targetTag);
        if (target == null) return false;
        String source = detectSourceTag(text, packCode);
        if (source == null) return false;
        // Simplified Chinese into a Traditional target still wants
        // the character conversion.
        if (TranslateLanguage.CHINESE.equals(source) && TranslateLanguage.CHINESE.equals(target) && isTraditional(targetTag)) return false;
        return source.equals(target);
    }

    /** Languages of a pair that need a downloaded model (English is built into the SDK). */
    public static List<String> downloadable(String source, String target) {
        List<String> languages = new ArrayList<>(2);
        if (source != null && !TranslateLanguage.ENGLISH.equals(source)) languages.add(source);
        if (target != null && !TranslateLanguage.ENGLISH.equals(target) && !languages.contains(target)) languages.add(target);
        return languages;
    }

    /** Latest known pair state, or null before the first refresh/download/delete. */
    public static ModelState getState() {
        synchronized (STATE_LOCK) {
            return state;
        }
    }

    public static String getStateSource() {
        synchronized (STATE_LOCK) {
            return stateSource;
        }
    }

    public static String getStateTarget() {
        synchronized (STATE_LOCK) {
            return stateTarget;
        }
    }

    /** Failure detail for {@link ModelState#FAILED}, empty otherwise. */
    public static String getStateMessage() {
        synchronized (STATE_LOCK) {
            return stateMessage;
        }
    }

    private static ModelState setState(ModelState newState, String source, String target, String message) {
        synchronized (STATE_LOCK) {
            state = newState;
            stateSource = source;
            stateTarget = target;
            stateMessage = message == null ? "" : message;
            return state;
        }
    }

    /**
     * Resolves a settings pair to ML Kit tags: {@code packOrSource}
     * may be a recognition pack code (zh-en/zh/yue/en/fr/es/ja/de/ko,
     * resolved through {@link #settingsSourceTag}) or an ML Kit
     * source tag, and {@code targetTag} an app target tag (zh-TW) or
     * an ML Kit tag. The settings page passes pack + app target;
     * playback-side callers may pass the resolved pair. Null when
     * either side is unsupported (Cantonese included).
     */
    private static String[] resolvePair(String packOrSource, String targetTag) {
        String target = mlKitTag(targetTag);
        if (target == null || packOrSource == null) return null;
        String key = packOrSource.strip().toLowerCase(Locale.ROOT);
        String source = PACK_CODES.contains(key)
                ? settingsSourceTag(key, targetTag)
                : mlKitTag(packOrSource);
        return source == null ? null : new String[]{source, target};
    }

    private static final Set<String> PACK_CODES = Set.of("zh", "yue", "de", "en", "fr", "es", "ja", "ko", "zh-en");

    // Downloaded-model cache for isReady(), which the settings page
    // calls on the UI thread: a hit answers at once, a miss blocks
    // briefly on ML Kit's local check (capped, see isReady) and is
    // then cached. download/delete/refresh keep it current.
    private static final long READY_CACHE_TTL_MS = 30_000L;
    private static final long READY_CHECK_TIMEOUT_MS = 2_000L;
    private static final Map<String, long[]> downloadedCache = new HashMap<>();

    private static Boolean cachedDownloaded(String language) {
        synchronized (downloadedCache) {
            long[] entry = downloadedCache.get(language);
            if (entry == null || System.currentTimeMillis() - entry[1] > READY_CACHE_TTL_MS) return null;
            return entry[0] == 1;
        }
    }

    private static void cacheDownloaded(String language, boolean downloaded) {
        synchronized (downloadedCache) {
            downloadedCache.put(language, new long[]{downloaded ? 1 : 0, System.currentTimeMillis()});
        }
    }

    /**
     * Whether the model pair for this recognition pack and target is
     * on the device and translation can run offline. Safe to call on
     * the UI thread: answers come from a short-lived cache, and a
     * cache miss blocks at most {@value #READY_CHECK_TIMEOUT_MS} ms
     * on ML Kit's local model check. Unsupported pairs (Cantonese)
     * and check failures read as not ready.
     */
    public static boolean isReady(String packCode, String targetTag) {
        String[] pair = resolvePair(packCode, targetTag);
        if (pair == null) return false;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READY_CHECK_TIMEOUT_MS);
        for (String language : downloadable(pair[0], pair[1])) {
            Boolean cached = cachedDownloaded(language);
            if (cached != null) {
                if (!cached) return false;
                continue;
            }
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) return false;
            try {
                boolean downloaded = isDownloaded(language, remaining);
                cacheDownloaded(language, downloaded);
                if (!downloaded) return false;
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }
        return true;
    }

    /**
     * Re-reads whether the pair's models are on the device and
     * updates the state. Blocking. A download already in progress is
     * left alone and its state returned. Failures land in
     * {@link ModelState#FAILED} instead of throwing, so the settings
     * row can show the reason.
     */
    public static ModelState refresh(String packOrSource, String targetTag) {
        synchronized (STATE_LOCK) {
            if (state == ModelState.DOWNLOADING) return state;
        }
        String[] pair = resolvePair(packOrSource, targetTag);
        if (pair == null) {
            return setState(ModelState.FAILED, packOrSource, targetTag,
                    "local translation does not support " + packOrSource + " -> " + targetTag);
        }
        try {
            for (String language : downloadable(pair[0], pair[1])) {
                boolean downloaded = isDownloaded(language, MODEL_CHECK_TIMEOUT_MS);
                cacheDownloaded(language, downloaded);
                if (!downloaded) return setState(ModelState.NOT_DOWNLOADED, pair[0], pair[1], "");
            }
            return setState(ModelState.READY, pair[0], pair[1], "");
        } catch (IOException | RuntimeException e) {
            return setState(ModelState.FAILED, pair[0], pair[1], messageOf(e));
        }
    }

    /** Whether one language model is already on the device. Blocking. */
    public static boolean isDownloaded(String language) throws IOException {
        return isDownloaded(language, MODEL_CHECK_TIMEOUT_MS);
    }

    private static boolean isDownloaded(String language, long timeoutMs) throws IOException {
        Boolean downloaded = await(
                RemoteModelManager.getInstance().isModelDownloaded(new TranslateRemoteModel.Builder(language).build()),
                timeoutMs, "local translation model check for " + language);
        return Boolean.TRUE.equals(downloaded);
    }

    /**
     * Really downloads the pair's models (about 30 MB per language)
     * into app storage. No Wi-Fi requirement: a TV on wired ethernet
     * has no Wi-Fi to require. Blocking until done (up to ten minutes
     * per language); progress is the {@link ModelState#DOWNLOADING}
     * state — ML Kit reports no percentage. On failure the state is
     * {@link ModelState#FAILED} and the reason is also thrown.
     */
    public static ModelState download(String packOrSource, String targetTag) throws IOException {
        String[] pair = resolvePair(packOrSource, targetTag);
        if (pair == null) {
            setState(ModelState.FAILED, packOrSource, targetTag,
                    "local translation does not support " + packOrSource + " -> " + targetTag);
            throw new IOException("local translation does not support " + packOrSource + " -> " + targetTag
                    + " (Cantonese has no ML Kit model)");
        }
        setState(ModelState.DOWNLOADING, pair[0], pair[1], "");
        try {
            DownloadConditions conditions = new DownloadConditions.Builder().build();
            for (String language : downloadable(pair[0], pair[1])) {
                await(RemoteModelManager.getInstance().download(new TranslateRemoteModel.Builder(language).build(), conditions),
                        DOWNLOAD_TIMEOUT_MS, "local translation model download for " + language);
                cacheDownloaded(language, true);
            }
            return setState(ModelState.READY, pair[0], pair[1], "");
        } catch (IOException | RuntimeException e) {
            setState(ModelState.FAILED, pair[0], pair[1], messageOf(e));
            if (e instanceof IOException io) throw io;
            throw new IOException("local translation model download failed: " + messageOf(e), e);
        }
    }

    /** Alias of {@link #download(String, String)}. */
    public static ModelState downloadModels(String packOrSource, String targetTag) throws IOException {
        return download(packOrSource, targetTag);
    }

    /**
     * Deletes the pair's downloaded models (English is built in and
     * stays) and closes the cached client. Blocking. On failure the
     * state is {@link ModelState#FAILED} and the reason is also
     * thrown.
     */
    public static ModelState delete(String packOrSource, String targetTag) throws IOException {
        String[] pair = resolvePair(packOrSource, targetTag);
        if (pair == null) {
            setState(ModelState.FAILED, packOrSource, targetTag,
                    "local translation does not support " + packOrSource + " -> " + targetTag);
            throw new IOException("local translation does not support " + packOrSource + " -> " + targetTag
                    + " (Cantonese has no ML Kit model)");
        }
        try {
            for (String language : downloadable(pair[0], pair[1])) {
                await(RemoteModelManager.getInstance().deleteDownloadedModel(new TranslateRemoteModel.Builder(language).build()),
                        MODEL_CHECK_TIMEOUT_MS, "local translation model delete for " + language);
                cacheDownloaded(language, false);
            }
            closeClient();
            return setState(ModelState.NOT_DOWNLOADED, pair[0], pair[1], "");
        } catch (IOException | RuntimeException e) {
            setState(ModelState.FAILED, pair[0], pair[1], messageOf(e));
            if (e instanceof IOException io) throw io;
            throw new IOException("local translation model delete failed: " + messageOf(e), e);
        }
    }

    /** Alias of {@link #delete(String, String)}. */
    public static ModelState deleteModels(String packOrSource, String targetTag) throws IOException {
        return delete(packOrSource, targetTag);
    }

    /**
     * Translates {@code text} on-device into the app target tag
     * within {@code timeoutMs} across the model checks and the
     * translation itself ({@code timeoutMs <= 0} uses
     * {@link #DEFAULT_TRANSLATE_TIMEOUT_MS}). {@code packCode} is the
     * recognition pack, used to judge the source language.
     * Already-target text returns unchanged, and Simplified →
     * Traditional is a character conversion needing no model.
     *
     * @throws IOException when the language is unsupported (Cantonese
     *                     included), the source language cannot be
     *                     told, the model is not downloaded yet — it
     *                     never downloads a model silently during
     *                     playback — or the timeout is exhausted
     */
    public static String translate(String text, String packCode, String targetTag, long timeoutMs) throws IOException {
        if (text == null || text.isBlank()) return text == null ? "" : text;
        String target = mlKitTag(targetTag);
        if (target == null) throw new IOException("local translation does not support target language " + targetTag);
        String source = detectSourceTag(text, packCode);
        if (source == null) throw new IOException("local translation could not tell the source language");
        if (alreadyTarget(text, packCode, targetTag)) return text;
        if (TranslateLanguage.CHINESE.equals(source) && TranslateLanguage.CHINESE.equals(target)) {
            // Simplified → Traditional is a character conversion, no model needed.
            return toTraditional(text);
        }
        long budgetMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TRANSLATE_TIMEOUT_MS;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        for (String language : downloadable(source, target)) {
            boolean downloaded = isDownloaded(language, remainingMs(deadline, budgetMs));
            cacheDownloaded(language, downloaded);
            if (!downloaded) {
                throw new IOException("local translation model for " + language + " is not downloaded"
                        + " (Settings → Live translation → Download local translation model)");
            }
        }
        String out;
        synchronized (CLIENT_LOCK) {
            out = await(clientFor(source, target).translate(text), remainingMs(deadline, budgetMs), "local translation");
        }
        if (out == null || out.isBlank()) throw new IOException("local translation returned empty translation");
        return TranslateLanguage.CHINESE.equals(target) && isTraditional(targetTag) ? toTraditional(out) : out;
    }

    private static long remainingMs(long deadline, long budgetMs) throws IOException {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining <= 0) throw new IOException("local translation timed out after " + budgetMs + " ms");
        return remaining;
    }

    /** Caller must hold {@link #CLIENT_LOCK}. */
    private static Translator clientFor(String source, String target) {
        if (client != null && source.equals(clientSource) && target.equals(clientTarget)) return client;
        closeClientLocked();
        client = Translation.getClient(new TranslatorOptions.Builder()
                .setSourceLanguage(source)
                .setTargetLanguage(target)
                .build());
        clientSource = source;
        clientTarget = target;
        return client;
    }

    private static void closeClient() {
        synchronized (CLIENT_LOCK) {
            closeClientLocked();
        }
    }

    /** Caller must hold {@link #CLIENT_LOCK}. */
    private static void closeClientLocked() {
        if (client != null) {
            try {
                client.close();
            } catch (RuntimeException ignored) {
                // Closing a dead client must not block the pair switch.
            }
        }
        client = null;
        clientSource = null;
        clientTarget = null;
    }

    /**
     * Simplified → Traditional via the platform ICU transliterator
     * (Android 7+ has android.icu; minSdk is 24). Any failure returns
     * the text unchanged rather than losing the subtitle.
     */
    private static String toTraditional(String text) {
        try {
            return android.icu.text.Transliterator.getInstance("Simplified-Traditional").transliterate(text);
        } catch (Throwable e) {
            return text;
        }
    }

    // Listeners run inline on whichever thread completes the task
    // instead of being posted to the main thread, so a blocked
    // caller can never deadlock waiting for the main looper.
    private static final Executor DIRECT = Runnable::run;

    /** Blocking Task await with a timeout; failures become {@link IOException}. */
    private static <T> T await(Task<T> task, long timeoutMs, String what) throws IOException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        task.addOnSuccessListener(DIRECT, value -> {
            result.set(value);
            latch.countDown();
        });
        task.addOnFailureListener(DIRECT, e -> {
            failure.set(e);
            latch.countDown();
        });
        task.addOnCanceledListener(DIRECT, () -> {
            failure.set(new IOException(what + " was canceled"));
            latch.countDown();
        });
        boolean done;
        try {
            done = latch.await(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(what + " interrupted", e);
        }
        if (!done) throw new IOException(what + " timed out after " + timeoutMs + " ms");
        Exception e = failure.get();
        if (e != null) throw new IOException(what + " failed: " + messageOf(e), e);
        return result.get();
    }

    private static String messageOf(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /** ML Kit Translate language tags (TranslateLanguage.fromLanguageTag values). */
    private static final Set<String> SUPPORTED = Set.of(
            "af", "ar", "be", "bg", "bn", "ca", "cs", "cy", "da", "de", "el", "en", "eo", "es",
            "et", "fa", "fi", "fr", "ga", "gl", "gu", "he", "hi", "hr", "ht", "hu", "id", "is",
            "it", "ja", "ka", "kn", "ko", "lt", "lv", "mr", "ms", "mt", "nl", "no", "pl", "pt",
            "ro", "ru", "sk", "sl", "sq", "sv", "sw", "ta", "te", "th", "tl", "tr", "uk", "ur",
            "vi", "zh");
}
