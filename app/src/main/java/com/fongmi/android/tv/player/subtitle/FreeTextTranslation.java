package com.fongmi.android.tv.player.subtitle;

import com.fongmi.android.tv.setting.SubtitleTranslationSetting;
import com.fongmi.android.tv.setting.SubtitleTranslationSetting.Config;
import com.fongmi.android.tv.setting.SubtitleTranslationSetting.Service;
import com.github.catvod.net.OkHttp;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Dispatcher;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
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
