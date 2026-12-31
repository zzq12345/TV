package com.fongmi.android.tv.player.subtitle;

import com.fongmi.android.tv.setting.AudioTranslationSetting;
import com.fongmi.android.tv.setting.SubtitleTranslationSetting;
import com.fongmi.android.tv.setting.SubtitleTranslationSetting.Config;
import com.fongmi.android.tv.setting.SubtitleTranslationSetting.Service;
import com.github.catvod.net.OkHttp;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Dispatcher;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.FormBody;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Key-free text translation for the on-device ASR route: recognized
 * speech is translated through the public Google (gtx) endpoint first
 * and MyMemory second, reusing the subtitle translation request /
 * response handling in {@link PublicSubtitleTranslationApi}.
 *
 * <p>A provider the user disabled in subtitle translation settings is
 * skipped, so turning both off disables free translation entirely.
 * Blocking; call from a background thread.
 */
public final class FreeTextTranslation {

    private static final List<Service> PROVIDERS = List.of(Service.GOOGLE_GTX, Service.MYMEMORY);

    private FreeTextTranslation() {
    }

    /**
     * Translates {@code text} into {@code target} (a language tag such
     * as {@code zh-TW}) within {@code timeoutMs} across all attempts.
     *
     * @throws IOException when every enabled provider fails, both are
     *                     disabled, or the timeout budget is exhausted
     */
    public static String translate(String text, String target, long timeoutMs) throws IOException {
        if (text == null || text.isBlank()) return text == null ? "" : text;
        if (target == null || target.isBlank()) throw new IOException("Missing target language");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1, timeoutMs));
        IOException failure = null;
        boolean attempted = false;
        for (Service service : PROVIDERS) {
            if (!SubtitleTranslationSetting.getOption(service).enabled()) continue;
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) break;
            attempted = true;
            try {
                String translated = translateWith(service, text, target, remainingMs);
                if (!translated.isBlank()) return translated;
                failure = new IOException(service.name() + " returned empty translation");
            } catch (IOException e) {
                failure = e;
            }
        }
        if (!attempted) throw new IOException("Free translation services are disabled");
        throw failure != null ? failure : new IOException("Free translation timed out");
    }


    /**
     * Translates with the user-selected backend. Google/MyMemory are
     * the free key-less services; LLM is any OpenAI-compatible chat
     * endpoint the user configured; MTranServer is their self-hosted
     * server. Missing connection details throw, and the caller falls
     * back to showing the recognized original text.
     */
    public static String translate(String backend, String text, String target, long timeoutMs) throws IOException {
        if (text == null || text.isBlank()) return text == null ? "" : text;
        if (target == null || target.isBlank()) throw new IOException("Missing target language");
        return translate(backend, text, target, timeoutMs,
                AudioTranslationSetting.getLlmUrl(), AudioTranslationSetting.getLlmKey(), AudioTranslationSetting.getLlmModel(),
                AudioTranslationSetting.getMtranUrl(), AudioTranslationSetting.getMtranToken());
    }

    /**
     * Same as {@link #translate(String, String, String, long)} but with
     * explicit LLM/MTranServer connection details, so the settings
     * page can test unsaved draft values.
     *
     * <p>Youdao/Bing/DeepL/Tencent/Doubao (Volcengine channel)/
     * Google/MyMemory are unofficial
     * free web endpoints: no key, but they may rate-limit, challenge
     * or stop working at any time. Every failure throws and the
     * caller falls back to the recognized original text.
     */
    public static String translate(String backend, String text, String target, long timeoutMs,
                                   String llmUrl, String llmKey, String llmModel,
                                   String mtranUrl, String mtranToken) throws IOException {
        return translate(backend, text, target, timeoutMs, llmUrl, llmKey, llmModel, mtranUrl, mtranToken, true);
    }

    /**
     * {@code allowFallback} affects the local offline, Tencent and
     * Doubao-free backends: playback falls back primary → Google
     * free → custom large model (when configured), while the
     * settings probe passes false so the test proves the selected
     * backend itself (and reports a not-downloaded local model as
     * the failure it is) instead of passing on Google's answer.
     */
    private static String translate(String backend, String text, String target, long timeoutMs,
                                    String llmUrl, String llmKey, String llmModel,
                                    String mtranUrl, String mtranToken,
                                    boolean allowFallback) throws IOException {
        if (text == null || text.isBlank()) return text == null ? "" : text;
        if (target == null || target.isBlank()) throw new IOException("Missing target language");
        return switch (backend == null ? "" : backend) {
            case AudioTranslationSetting.BACKEND_LOCAL_OFFLINE -> allowFallback
                    ? translateWithLocalOfflineFallback(text, target, timeoutMs, llmUrl, llmKey, llmModel)
                    : LocalOfflineTranslation.translate(text, AudioTranslationSetting.getSourceLanguagePack(), target, timeoutMs);
            case AudioTranslationSetting.BACKEND_YOUDAO -> translateWithYoudao(text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_BING -> translateWithBing(text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_DEEPL -> translateWithDeepl(text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_TENCENT -> allowFallback
                    ? translateWithFreeFallback("Tencent free",
                            budget -> translateWithTencent(text, target, budget),
                            text, target, timeoutMs, llmUrl, llmKey, llmModel)
                    : translateWithTencent(text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_DOUBAO_FREE -> allowFallback
                    ? translateWithFreeFallback("Doubao free (Volcengine)",
                            budget -> translateWithDoubaoFree(text, target, budget),
                            text, target, timeoutMs, llmUrl, llmKey, llmModel)
                    : translateWithDoubaoFree(text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_GOOGLE -> allowFallback
                    ? translateWithGoogleFallback(text, target, timeoutMs, llmUrl, llmKey, llmModel)
                    : translateWith(Service.GOOGLE_GTX, text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_MYMEMORY -> translateWith(Service.MYMEMORY, text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_LLM -> translateWithLlm(text, target, Math.max(timeoutMs, 15_000), llmUrl, llmKey, llmModel);
            case AudioTranslationSetting.BACKEND_MTRAN -> translateWithMtran(text, target, Math.max(timeoutMs, 10_000), mtranUrl, mtranToken);
            // Never silently substitute the free Google/MyMemory
            // route for a selected backend: an unknown/off value is
            // an explicit error the caller surfaces, not a fallback.
            default -> throw new IOException("Unknown translation backend: " + backend);
        };
    }

    /** Outcome of the settings page one-tap backend test. */
    public record ProbeResult(boolean ok, long elapsedMs, String detail) {
    }

    /**
     * Tests the selected backend with a sample sentence and reports
     * connectivity and latency. Blocking; call off the main thread.
     * The "off" backend always passes (nothing to test). The local
     * offline backend is tested as itself only, never through the
     * playback fallback chain, and a model that is not downloaded yet
     * for the current recognition pack / target pair fails the test
     * even when the English sample alone would need no model.
     */
    public static ProbeResult probe(String backend, String target,
                                    String llmUrl, String llmKey, String llmModel,
                                    String mtranUrl, String mtranToken) {
        if (AudioTranslationSetting.BACKEND_OFF.equals(backend)) return new ProbeResult(true, 0, "");
        long startedAt = System.nanoTime();
        try {
            if (AudioTranslationSetting.BACKEND_LOCAL_OFFLINE.equals(backend)) checkLocalModelDownloaded(target);
            String translated = translate(backend, "Hello, this is a translation test.", target, 10_000,
                    llmUrl, llmKey, llmModel, mtranUrl, mtranToken, false);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            if (translated == null || translated.isBlank()) return new ProbeResult(false, elapsedMs, "empty result");
            return new ProbeResult(true, elapsedMs, translated.strip());
        } catch (IOException | RuntimeException e) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            String detail = e.getMessage();
            return new ProbeResult(false, elapsedMs, detail == null ? e.getClass().getSimpleName() : detail);
        }
    }

    /**
     * Playback chain for the local offline backend: on-device first,
     * then Google free, then the custom large model when one is
     * configured. The local step keeps at most two thirds of the
     * budget (and at most the on-device default) so a slow box still
     * leaves time for Google; the large model, when reached, gets at
     * least the original budget because it is never fast. Every
     * step's failure is named in the final error.
     */
    private static String translateWithLocalOfflineFallback(String text, String target, long timeoutMs,
                                                            String llmUrl, String llmKey, String llmModel) throws IOException {
        long budgetMs = Math.max(1, timeoutMs);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        StringBuilder failures = new StringBuilder();
        long localBudgetMs = Math.min(LocalOfflineTranslation.DEFAULT_TRANSLATE_TIMEOUT_MS,
                Math.max(500, budgetMs * 2 / 3));
        try {
            String translated = LocalOfflineTranslation.translate(text,
                    AudioTranslationSetting.getSourceLanguagePack(), target, localBudgetMs);
            if (!translated.isBlank()) return translated;
            failures.append("local offline returned empty translation");
        } catch (IOException | RuntimeException e) {
            failures.append("local offline failed: ").append(messageOf(e));
        }
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remainingMs > 0) {
            try {
                String translated = translateWith(Service.GOOGLE_GTX, text, target, remainingMs);
                if (!translated.isBlank()) return translated;
                failures.append("; Google free returned empty translation");
            } catch (IOException | RuntimeException e) {
                failures.append("; Google free failed: ").append(messageOf(e));
            }
        } else {
            failures.append("; Google free skipped: no time left");
        }
        boolean llmConfigured = llmUrl != null && !llmUrl.isBlank() && llmModel != null && !llmModel.isBlank();
        if (llmConfigured) {
            remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            try {
                return translateWithLlm(text, target, Math.max(remainingMs, Math.min(15_000, budgetMs)),
                        llmUrl, llmKey, llmModel);
            } catch (IOException | RuntimeException e) {
                failures.append("; custom large model failed: ").append(messageOf(e));
            }
        }
        throw new IOException(failures.toString());
    }

    /**
     * Playback chain for the Google free backend: Google first, then
     * Doubao free, then the custom large model. Google's unofficial
     * endpoint rate-limits (HTTP 429) under live-caption request
     * rates; without this chain every sentence blanked until the
     * limit lifted.
     */
    private static String translateWithGoogleFallback(String text, String target, long timeoutMs,
                                                      String llmUrl, String llmKey, String llmModel) throws IOException {
        long budgetMs = Math.max(1, timeoutMs);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        StringBuilder failures = new StringBuilder();
        try {
            String translated = translateWith(Service.GOOGLE_GTX, text, target, Math.max(500, budgetMs * 2 / 3));
            if (translated != null && !translated.isBlank()) return translated;
            failures.append("Google free returned empty translation");
        } catch (IOException | RuntimeException e) {
            failures.append("Google free failed: ").append(messageOf(e));
        }
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remainingMs > 0) {
            try {
                String translated = translateWithDoubaoFree(text, target, remainingMs);
                if (translated != null && !translated.isBlank()) return translated;
                failures.append("; Doubao free returned empty translation");
            } catch (IOException | RuntimeException e) {
                failures.append("; Doubao free failed: ").append(messageOf(e));
            }
        } else {
            failures.append("; Doubao free skipped: no time left");
        }
        boolean llmConfigured = llmUrl != null && !llmUrl.isBlank() && llmModel != null && !llmModel.isBlank();
        if (llmConfigured) {
            remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            try {
                String translated = translateWithLlm(text, target, Math.max(remainingMs, Math.min(15_000, budgetMs)), llmUrl, llmKey, llmModel);
                if (translated != null && !translated.isBlank()) return translated;
                failures.append("; custom large model returned empty translation");
            } catch (IOException | RuntimeException e) {
                failures.append("; custom large model failed: ").append(messageOf(e));
            }
        }
        throw new IOException(failures.toString());
    }

    /** One primary free-backend attempt within a time budget. */
    private interface PrimaryAttempt {
        String run(long timeoutMs) throws IOException;
    }

    /**
     * Playback chain for the Tencent / Doubao-free backends: the
     * selected free endpoint first (at most two thirds of the
     * budget, so a hanging endpoint still leaves time), then Google
     * free, then the custom large model when one is configured.
     * Every step's failure is named in the final error. The
     * settings probe bypasses this chain and tests the selected
     * endpoint alone.
     */
    private static String translateWithFreeFallback(String name, PrimaryAttempt primary,
                                                    String text, String target, long timeoutMs,
                                                    String llmUrl, String llmKey, String llmModel) throws IOException {
        long budgetMs = Math.max(1, timeoutMs);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        StringBuilder failures = new StringBuilder();
        try {
            String translated = primary.run(Math.max(500, budgetMs * 2 / 3));
            if (translated != null && !translated.isBlank()) return translated;
            failures.append(name).append(" returned empty translation");
        } catch (IOException | RuntimeException e) {
            failures.append(name).append(" failed: ").append(messageOf(e));
        }
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remainingMs > 0) {
            try {
                String translated = translateWith(Service.GOOGLE_GTX, text, target, remainingMs);
                if (!translated.isBlank()) return translated;
                failures.append("; Google free returned empty translation");
            } catch (IOException | RuntimeException e) {
                failures.append("; Google free failed: ").append(messageOf(e));
            }
        } else {
            failures.append("; Google free skipped: no time left");
        }
        boolean llmConfigured = llmUrl != null && !llmUrl.isBlank() && llmModel != null && !llmModel.isBlank();
        if (llmConfigured) {
            remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            try {
                return translateWithLlm(text, target, Math.max(remainingMs, Math.min(15_000, budgetMs)),
                        llmUrl, llmKey, llmModel);
            } catch (IOException | RuntimeException e) {
                failures.append("; custom large model failed: ").append(messageOf(e));
            }
        }
        throw new IOException(failures.toString());
    }

    /**
     * Probe pre-check for the local offline backend: the model pair
     * the settings download row manages (recognition pack → target)
     * must really be on the device. Cantonese packs and unsupported
     * targets fail here instead of passing on the English sample.
     */
    private static void checkLocalModelDownloaded(String target) throws IOException {
        String pack = AudioTranslationSetting.getSourceLanguagePack();
        String targetTag = LocalOfflineTranslation.mlKitTag(target);
        if (targetTag == null) throw new IOException("local translation does not support target language " + target);
        String sourceTag = LocalOfflineTranslation.settingsSourceTag(pack, target);
        if (sourceTag == null) {
            throw new IOException("local translation does not support recognition pack " + pack
                    + " (Cantonese has no ML Kit model)");
        }
        for (String language : LocalOfflineTranslation.downloadable(sourceTag, targetTag)) {
            if (!LocalOfflineTranslation.isDownloaded(language)) {
                throw new IOException("local translation model for " + language + " is not downloaded"
                        + " (Settings → Live translation → Download local translation model)");
            }
        }
    }

    private static String messageOf(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36 Edg/126.0";

    /** Target language code per free backend ("zh-CN"/"zh-TW"/"en" in). */
    private static String targetCode(String backend, String target) {
        boolean traditional = "zh-TW".equals(target);
        boolean chinese = traditional || "zh-CN".equals(target) || target.startsWith("zh");
        return switch (backend) {
            case AudioTranslationSetting.BACKEND_BING -> chinese ? (traditional ? "zh-Hant" : "zh-Hans") : "en";
            case AudioTranslationSetting.BACKEND_DEEPL -> chinese ? (traditional ? "ZH-HANT" : "ZH") : "EN";
            case AudioTranslationSetting.BACKEND_YOUDAO -> chinese ? (traditional ? "zh-CHT" : "zh-CHS") : "en";
            default -> chinese ? "zh" : "en";
        };
    }

    private static String translateWithYoudao(String text, String target, long timeoutMs) throws IOException {
        Request request = new Request.Builder()
                .url("https://fanyi.youdao.com/translate?doctype=json&type=AUTO")
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://fanyi.youdao.com/")
                .post(new FormBody.Builder().add("i", text).build())
                .build();
        JsonElement root = executeJson(request, timeoutMs, "Youdao");
        try {
            JsonArray rows = root.getAsJsonObject().getAsJsonArray("translateResult");
            StringBuilder out = new StringBuilder();
            for (JsonElement row : rows) {
                for (JsonElement cell : row.getAsJsonArray()) {
                    String tgt = cell.getAsJsonObject().get("tgt").getAsString();
                    if (!tgt.isBlank()) out.append(tgt);
                }
            }
            if (out.length() == 0) throw new IOException("Youdao returned empty translation");
            return out.toString();
        } catch (RuntimeException e) {
            throw new IOException("Youdao returned invalid translation", e);
        }
    }

    private static volatile String bingToken;
    private static volatile long bingTokenAtMs;

    private static String translateWithBing(String text, String target, long timeoutMs) throws IOException {
        String token = bingToken;
        if (token == null || System.currentTimeMillis() - bingTokenAtMs > 8 * 60_000L) {
            Request auth = new Request.Builder().url("https://edge.microsoft.com/translate/auth")
                    .header("User-Agent", USER_AGENT).build();
            OkHttpClient client = client(timeoutMs);
            try (Response response = client.newCall(auth).execute()) {
                ResponseBody body = response.body();
                token = body == null ? "" : body.string().strip();
            } catch (RuntimeException e) {
                throw new IOException("Bing auth failed", e);
            }
            if (token.isEmpty()) throw new IOException("Bing auth returned no token");
            bingToken = token;
            bingTokenAtMs = System.currentTimeMillis();
        }
        JsonArray payload = new JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("Text", text);
        payload.add(item);
        String url = "https://api-edge.cognitive.microsofttranslator.com/translate?to="
                + targetCode(AudioTranslationSetting.BACKEND_BING, target) + "&api-version=3.0";
        Request request = new Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
                .header("Authorization", "Bearer " + token)
                .post(RequestBody.create(payload.toString(), MediaType.get("application/json")))
                .build();
        JsonElement root = executeJson(request, timeoutMs, "Bing");
        try {
            String translated = root.getAsJsonArray().get(0).getAsJsonObject()
                    .getAsJsonArray("translations").get(0).getAsJsonObject().get("text").getAsString();
            if (translated.isBlank()) throw new IOException("Bing returned empty translation");
            return translated;
        } catch (RuntimeException e) {
            bingToken = null;
            throw new IOException("Bing returned invalid translation", e);
        }
    }

    private static String translateWithDeepl(String text, String target, long timeoutMs) throws IOException {
        JsonObject textItem = new JsonObject();
        textItem.addProperty("text", text);
        JsonArray texts = new JsonArray();
        texts.add(textItem);
        JsonObject lang = new JsonObject();
        lang.addProperty("source_lang_user_selected", "auto");
        lang.addProperty("target_lang", targetCode(AudioTranslationSetting.BACKEND_DEEPL, target));
        JsonObject params = new JsonObject();
        params.add("texts", texts);
        params.addProperty("splitting", "newlines");
        params.add("lang", lang);
        JsonObject body = new JsonObject();
        body.addProperty("jsonrpc", "2.0");
        body.addProperty("method", "LMT_handle_texts");
        body.add("params", params);
        body.addProperty("id", 1);
        Request request = new Request.Builder().url("https://www2.deepl.com/jsonrpc")
                .header("User-Agent", USER_AGENT)
                .post(RequestBody.create(body.toString(), MediaType.get("application/json")))
                .build();
        JsonElement root = executeJson(request, timeoutMs, "DeepL");
        try {
            String translated = root.getAsJsonObject().getAsJsonObject("result")
                    .getAsJsonArray("texts").get(0).getAsJsonObject().get("text").getAsString();
            if (translated.isBlank() || translated.contains("older version of DeepL")) {
                throw new IOException("DeepL free endpoint rejected the request");
            }
            return translated;
        } catch (RuntimeException e) {
            throw new IOException("DeepL returned invalid translation", e);
        }
    }

    private static String translateWithTencent(String text, String target, long timeoutMs) throws IOException {
        JsonObject header = new JsonObject();
        header.addProperty("fn", "auto_translation");
        header.addProperty("client_key", "browser-chrome-126.0.0-Windows_10-"
                + Long.toHexString(System.nanoTime()) + "-" + System.currentTimeMillis());
        JsonArray textList = new JsonArray();
        textList.add(text);
        JsonObject source = new JsonObject();
        source.addProperty("lang", "auto");
        source.add("text_list", textList);
        JsonObject targetObject = new JsonObject();
        targetObject.addProperty("lang", targetCode(AudioTranslationSetting.BACKEND_TENCENT, target));
        JsonObject body = new JsonObject();
        body.add("header", header);
        body.addProperty("type", "plain");
        body.addProperty("model_category", "normal");
        body.addProperty("text_domain", "general");
        body.add("source", source);
        body.add("target", targetObject);
        Request request = new Request.Builder().url("https://transmart.qq.com/api/imt")
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://transmart.qq.com/")
                .header("Origin", "https://transmart.qq.com")
                .post(RequestBody.create(body.toString(), MediaType.get("application/json")))
                .build();
        JsonElement root = executeJson(request, timeoutMs, "Tencent");
        // TranSmart reports endpoint errors in header.ret_code even
        // on HTTP 200; surface that instead of an empty translation.
        if (root.isJsonObject() && root.getAsJsonObject().has("header")
                && root.getAsJsonObject().get("header").isJsonObject()) {
            JsonObject responseHeader = root.getAsJsonObject().getAsJsonObject("header");
            String retCode = responseHeader.has("ret_code") && responseHeader.get("ret_code").isJsonPrimitive()
                    ? responseHeader.get("ret_code").getAsString() : "";
            if (!retCode.isBlank() && !"succ".equals(retCode) && !"success".equals(retCode) && !"0".equals(retCode)) {
                String retMsg = responseHeader.has("ret_msg") && responseHeader.get("ret_msg").isJsonPrimitive()
                        ? responseHeader.get("ret_msg").getAsString() : "";
                throw new IOException("Tencent TranSmart error " + retCode
                        + (retMsg.isBlank() ? "" : ": " + retMsg));
            }
        }
        String translated = firstString(root, "auto_translation", "translation", "translatedText");
        if (translated == null || translated.isBlank()) throw new IOException("Tencent returned empty translation");
        return translated.strip();
    }

    /**
     * Doubao free through its built-in Volcengine channel: the
     * browser-extension endpoint needs no login, cookie or key.
     * Request {@code {source_language, target_language, text}};
     * the translation comes back in a {@code translation} field
     * (possibly nested under {@code data}). Unofficial endpoint:
     * it may rate-limit or stop working, and playback then falls
     * back to Google free / the custom large model.
     */
    private static String translateWithDoubaoFree(String text, String target, long timeoutMs) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("source_language", "auto");
        body.addProperty("target_language", targetCode(AudioTranslationSetting.BACKEND_DOUBAO_FREE, target));
        body.addProperty("text", text);
        Request request = new Request.Builder().url("https://translate.volcengine.com/crx/translate/v1/")
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://translate.volcengine.com/")
                .header("Origin", "https://translate.volcengine.com")
                .post(RequestBody.create(body.toString(), MediaType.get("application/json")))
                .build();
        JsonElement root = executeJson(request, timeoutMs, "Doubao free (Volcengine)");
        String translated = firstString(root, "translation", "translatedText", "translated_text", "result");
        if (translated == null || translated.isBlank()) {
            throw new IOException("Doubao free (Volcengine) returned empty translation");
        }
        return translated.strip();
    }

    private static OkHttpClient client(long timeoutMs) {
        return OkHttp.noRedirectBuilder()
                .dispatcher(new Dispatcher())
                .callTimeout(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build();
    }

    private static String translateWithLlm(String text, String target, long timeoutMs, String llmUrl, String llmKey, String llmModel) throws IOException {
        String base = llmUrl == null ? "" : llmUrl;
        String model = llmModel == null ? "" : llmModel;
        if (base.isBlank() || model.isBlank()) throw new IOException("LLM backend is not configured");
        String url = base.strip();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (!url.endsWith("/chat/completions")) url += url.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions";
        JsonObject system = new JsonObject();
        system.addProperty("role", "system");
        system.addProperty("content", "You are a subtitle translator. Translate the user text into " + target + ". Output only the translation, no explanations.");
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", text);
        JsonArray messages = new JsonArray();
        messages.add(system);
        messages.add(user);
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.add("messages", messages);
        body.addProperty("temperature", 0.2);
        Request.Builder request = new Request.Builder().url(url)
                .post(RequestBody.create(body.toString(), MediaType.get("application/json")));
        String key = llmKey == null ? "" : llmKey;
        if (!key.isBlank()) request.header("Authorization", "Bearer " + key);
        JsonElement root = executeJson(request.build(), timeoutMs, "LLM");
        try {
            String content = root.getAsJsonObject().getAsJsonArray("choices").get(0).getAsJsonObject()
                    .getAsJsonObject("message").get("content").getAsString().strip();
            if (content.isBlank()) throw new IOException("LLM returned empty translation");
            return content;
        } catch (RuntimeException e) {
            throw new IOException("LLM returned invalid translation", e);
        }
    }

    private static String translateWithMtran(String text, String target, long timeoutMs, String mtranUrl, String mtranToken) throws IOException {
        String base = mtranUrl == null ? "" : mtranUrl;
        if (base.isBlank()) throw new IOException("MTranServer backend is not configured");
        String url = base.strip();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (!url.endsWith("/translate")) url += "/translate";
        JsonObject body = new JsonObject();
        body.addProperty("from", "auto");
        body.addProperty("to", target);
        body.addProperty("text", text);
        Request.Builder request = new Request.Builder().url(url)
                .post(RequestBody.create(body.toString(), MediaType.get("application/json")));
        String token = mtranToken == null ? "" : mtranToken;
        if (!token.isBlank()) request.header("Authorization", "Bearer " + token);
        JsonElement root = executeJson(request.build(), timeoutMs, "MTranServer");
        String translated = firstString(root, "result", "translation", "translatedText", "data", "text");
        if (translated == null || translated.isBlank()) throw new IOException("MTranServer returned empty translation");
        return translated.strip();
    }

    private static String firstString(JsonElement root, String... keys) {
        if (root == null) return null;
        if (root.isJsonPrimitive()) return root.getAsString();
        if (root.isJsonArray()) {
            for (JsonElement item : root.getAsJsonArray()) {
                String found = firstString(item, keys);
                if (found != null && !found.isBlank()) return found;
            }
            return null;
        }
        if (!root.isJsonObject()) return null;
        JsonObject object = root.getAsJsonObject();
        for (String key : keys) {
            JsonElement value = object.get(key);
            if (value == null) continue;
            String found = firstString(value, keys);
            if (found != null && !found.isBlank()) return found;
        }
        return null;
    }

    private static JsonElement executeJson(Request request, long timeoutMs, String name) throws IOException {
        try (Response response = client(timeoutMs).newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException(name + " HTTP " + response.code());
            ResponseBody body = response.body();
            if (body == null) throw new IOException(name + " has no body");
            return JsonParser.parseString(body.string());
        } catch (RuntimeException e) {
            throw new IOException(name + " returned invalid translation", e);
        }
    }

    private static String translateWith(Service service, String text, String target, long timeoutMs) throws IOException {
        Config config = new Config(service, "", "", "");
        HttpUrl url = config.getUrl();
        if (url == null) throw new IOException(service.name() + " has no endpoint");
        Request request = PublicSubtitleTranslationApi.request(service, url, text, target);
        OkHttpClient client = OkHttp.noRedirectBuilder()
                .dispatcher(new Dispatcher())
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build();
        Call call = client.newCall(request);
        try (Response response = call.execute()) {
            if (service == Service.GOOGLE_GTX && PublicSubtitleTranslationApi.isGoogleChallenge(response)) {
                throw new IOException("Google translation challenge");
            }
            if (!response.isSuccessful()) throw new IOException(service.name() + " HTTP " + response.code());
            ResponseBody body = response.body();
            if (body == null) throw new IOException(service.name() + " has no body");
            return PublicSubtitleTranslationApi.read(service, JsonParser.parseString(body.string()));
        } catch (RuntimeException e) {
            throw new IOException(service.name() + " returned invalid translation", e);
        }
    }
}
