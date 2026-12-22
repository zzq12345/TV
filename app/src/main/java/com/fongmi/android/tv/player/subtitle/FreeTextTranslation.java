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

Service service, String text, String target, long timeoutMs) throws IOException {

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
        return switch (backend == null ? "" : backend) {
            case AudioTranslationSetting.BACKEND_GOOGLE -> translateWith(Service.GOOGLE_GTX, text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_MYMEMORY -> translateWith(Service.MYMEMORY, text, target, timeoutMs);
            case AudioTranslationSetting.BACKEND_LLM -> translateWithLlm(text, target, Math.max(timeoutMs, 15_000));
            case AudioTranslationSetting.BACKEND_MTRAN -> translateWithMtran(text, target, Math.max(timeoutMs, 10_000));
            default -> translate(text, target, timeoutMs);
        };
    }

    private static String translateWithLlm(String text, String target, long timeoutMs) throws IOException {
        String base = AudioTranslationSetting.getLlmUrl();
        String model = AudioTranslationSetting.getLlmModel();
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
        String key = AudioTranslationSetting.getLlmKey();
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

    private static String translateWithMtran(String text, String target, long timeoutMs) throws IOException {
        String base = AudioTranslationSetting.getMtranUrl();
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
        String token = AudioTranslationSetting.getMtranToken();
        if (!token.isBlank()) request.header("Authorization", "Bearer " + token);
        JsonElement root = executeJson(request.build(), timeoutMs, "MTranServer");
        String translated = firstString(root, "result", "translation", "translatedText", "data", "text");
        if (translated == null || translated.isBlank()) throw new IOException("MTranServer returned empty translation");
        return translated.strip();
    }

    private static String firstString(JsonElement root, String... keys) {
        if (root == null) return null;
        if (root.isJsonPrimitive()) return root.getAsString();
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
        OkHttpClient client = OkHttp.noRedirectBuilder()
                .dispatcher(new Dispatcher())
                .callTimeout(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build();
        try (Response response = client.newCall(request).execute()) {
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
