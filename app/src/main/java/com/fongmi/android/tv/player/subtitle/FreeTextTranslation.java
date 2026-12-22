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
     * <p>Youdao/Bing/DeepL/Tencent/Google/MyMemory are unofficial
     * free web endpoints: no key, but they may rate-limit, challenge
     * or stop working at any time. Every failure throws and the
     * caller falls back to the recognized original text.
     */
    public static String translate(String backend, String text, String target, long timeoutMs,
                                   String llmUrl, String llmKey, String llmModel,
                                   String mtranUrl, String mtranToken) throws IOException {
        if (text == null || text.isBlank()) return text == null ? "" : text;
        if (target == null || target.isBlank()) throw new IOException("Missing target language");
        return switch (backend == null ? "" : backend) {
            case AudioTranslationSetting.BACKEND_YOUDAO -> translateWithYoudao(text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_BING -> translateWithBing(text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_DEEPL -> translateWithDeepl(text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_TENCENT -> translateWithTencent(text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_GOOGLE -> translateWith(Service.GOOGLE_GTX, text, target, timeoutMs);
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
     * The "off" backend always passes (nothing to test).
     */
    public static ProbeResult probe(String backend, String target,
                                    String llmUrl, String llmKey, String llmModel,
                                    String mtranUrl, String mtranToken) {
        if (AudioTranslationSetting.BACKEND_OFF.equals(backend)) return new ProbeResult(true, 0, "");
        long startedAt = System.nanoTime();
        try {
            String translated = translate(backend, "Hello, this is a translation test.", target, 10_000,
                    llmUrl, llmKey, llmModel, mtranUrl, mtranToken);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            if (translated == null || translated.isBlank()) return new ProbeResult(false, elapsedMs, "empty result");
            return new ProbeResult(true, elapsedMs, translated.strip());
        } catch (IOException | RuntimeException e) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            String detail = e.getMessage();
            return new ProbeResult(false, elapsedMs, detail == null ? e.getClass().getSimpleName() : detail);
        }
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
                .post(RequestBody.create(body.toString(), MediaType.get("application/json")))
                .build();
        JsonElement root = executeJson(request, timeoutMs, "Tencent");
        String translated = firstString(root, "auto_translation", "translation", "translatedText");
        if (translated == null || translated.isBlank()) throw new IOException("Tencent returned empty translation");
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
