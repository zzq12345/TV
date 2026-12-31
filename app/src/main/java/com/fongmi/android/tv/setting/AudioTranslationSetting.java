package com.fongmi.android.tv.setting;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Service;
import com.fongmi.android.tv.bean.Service.Group;
import com.fongmi.android.tv.bean.Service.Provider;
import com.fongmi.android.tv.player.audio.AudioTranslationService;
import com.fongmi.android.tv.player.audio.SherpaModelManager;
import com.fongmi.android.tv.player.track.LangUtil;
import com.fongmi.android.tv.setting.CustomTranslationSetting.Mode;
import com.fongmi.android.tv.setting.SubtitleTranslationSetting.Config;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class AudioTranslationSetting {

    private static final String PRIORITY = "priority";
    private static final String TARGET_LANGUAGE = "target_language";
    private static final String SOURCE_LANGUAGE_PACK = "source_language_pack";
    private static final String TRANSLATION_BACKEND = "translation_backend";
    private static final String SUBTITLE_DISPLAY_MODE = "subtitle_display_mode";
    /** One-time migration marker: live voice translation defaults off (27 Dec 2026). */
    private static final String LIVE_TRANSLATION_DEFAULT_OFF_MIGRATED = "live_translation_default_off_migrated_v1";

    /** Recognition language packs offered by the local speech settings. */
    public static final List<String> SOURCE_LANGUAGE_PACKS = List.of("zh", "yue", "de", "en", "fr", "es", "ja", "ko", "zh-en");
    public static final String DEFAULT_SOURCE_LANGUAGE_PACK = "zh-en";
    public static final String BACKEND_OFF = "off";
    /** On-device ML Kit translation; needs its model downloaded once. */
    public static final String BACKEND_LOCAL_OFFLINE = "local_offline";
    /** Legacy value from before backends were split; read as Google. */
    public static final String BACKEND_FREE = "free";
    public static final String BACKEND_YOUDAO = "youdao";
    public static final String BACKEND_BING = "bing";
    public static final String BACKEND_DEEPL = "deepl";
    public static final String BACKEND_TENCENT = "tencent";
    /** Doubao free via its built-in Volcengine channel; no login/key. */
    public static final String BACKEND_DOUBAO_FREE = "doubao_free";
    public static final String BACKEND_GOOGLE = "google";
    public static final String BACKEND_MYMEMORY = "mymemory";
    public static final String BACKEND_LLM = "llm";
    public static final String BACKEND_MTRAN = "mtran";
    public static final List<String> TRANSLATION_BACKENDS = List.of(BACKEND_OFF, BACKEND_LOCAL_OFFLINE, BACKEND_YOUDAO, BACKEND_BING, BACKEND_DEEPL, BACKEND_TENCENT, BACKEND_DOUBAO_FREE, BACKEND_GOOGLE, BACKEND_MYMEMORY, BACKEND_MTRAN, BACKEND_LLM);
    public static final String DISPLAY_BILINGUAL = "bilingual";
    public static final String DISPLAY_TRANSLATED = "translated";
    public static final String DISPLAY_ORIGINAL = "original";

    /** Selected recognition language pack code; defaults to bilingual zh/en. */
    public static String getSourceLanguagePack() {
        String pack = preferences().getString(SOURCE_LANGUAGE_PACK, DEFAULT_SOURCE_LANGUAGE_PACK);
        return pack != null && SOURCE_LANGUAGE_PACKS.contains(pack) ? pack : DEFAULT_SOURCE_LANGUAGE_PACK;
    }

    public static void putSourceLanguagePack(String pack) {
        if (pack == null || !SOURCE_LANGUAGE_PACKS.contains(pack)) return;
        preferences().edit().putString(SOURCE_LANGUAGE_PACK, pack).apply();
    }

    /** Translation backend, one of {@link #TRANSLATION_BACKENDS}. */
    public static String getTranslationBackend() {
        String backend = preferences().getString(TRANSLATION_BACKEND, BACKEND_GOOGLE);
        if (BACKEND_FREE.equals(backend)) return BACKEND_GOOGLE;
        return backend != null && TRANSLATION_BACKENDS.contains(backend) ? backend : BACKEND_GOOGLE;
    }

    public static void putTranslationBackend(String backend) {
        if (backend == null || !TRANSLATION_BACKENDS.contains(backend)) return;
        preferences().edit().putString(TRANSLATION_BACKEND, backend).apply();
    }

    // User-supplied backend connection details, stored only in the
    // app's private preferences; never baked into the APK.
    public static String getLlmUrl() { return preferences().getString("llm_url", ""); }
    public static String getLlmKey() { return preferences().getString("llm_key", ""); }
    public static String getLlmModel() { return preferences().getString("llm_model", ""); }
    public static String getMtranUrl() { return preferences().getString("mtran_url", ""); }
    public static String getMtranToken() { return preferences().getString("mtran_token", ""); }

    public static void putBackendConnection(String llmUrl, String llmKey, String llmModel, String mtranUrl, String mtranToken) {
        preferences().edit()
                .putString("llm_url", trim(llmUrl))
                .putString("llm_key", trim(llmKey))
                .putString("llm_model", trim(llmModel))
                .putString("mtran_url", trim(mtranUrl))
                .putString("mtran_token", trim(mtranToken))
                .apply();
    }

    private static String trim(String value) {
        return value == null ? "" : value.strip();
    }

    /** Subtitle display: {@link #DISPLAY_BILINGUAL}, {@link #DISPLAY_TRANSLATED} or {@link #DISPLAY_ORIGINAL}. */
    public static String getSubtitleDisplayMode() {
        String mode = preferences().getString(SUBTITLE_DISPLAY_MODE, DISPLAY_BILINGUAL);
        return DISPLAY_TRANSLATED.equals(mode) || DISPLAY_ORIGINAL.equals(mode) ? mode : DISPLAY_BILINGUAL;
    }

    public static void putSubtitleDisplayMode(String mode) {
        if (!DISPLAY_BILINGUAL.equals(mode) && !DISPLAY_TRANSLATED.equals(mode) && !DISPLAY_ORIGINAL.equals(mode)) return;
        preferences().edit().putString(SUBTITLE_DISPLAY_MODE, mode).apply();
    }

    /** Whether the user switched local speech recognition on in settings. */
    public static boolean isLocalSpeechEnabled() {
        return getOption(AudioTranslationService.LOCAL).enabled();
    }

    /** Whether the selected recognition language pack is downloaded. */
    public static boolean isLocalSpeechPackInstalled() {
        return SherpaModelManager.isInstalled(getSourceLanguagePack());
    }

    /**
     * Whether the selected translation backend can actually translate.
     * Off, the local offline backend and the free backends need no
     * connection details (a not-yet-downloaded local model falls back
     * at translate time instead of disabling the backend here); the
     * large-model and MTranServer backends need their address (and
     * model) filled in, otherwise subtitles show the original only.
     */
    public static boolean isTranslationBackendConfigured() {
        String backend = getTranslationBackend();
        if (BACKEND_LOCAL_OFFLINE.equals(backend)) return true;
        if (BACKEND_LLM.equals(backend)) return !getLlmUrl().isBlank() && !getLlmModel().isBlank();
        if (BACKEND_MTRAN.equals(backend)) return !getMtranUrl().isBlank();
        return true;
    }

    public static String getTargetLanguage() {
        String language = preferences().getString(TARGET_LANGUAGE, "");
        List<String> targets = AudioTranslationService.TARGET_LANGUAGES;
        if (!targets.contains(language)) language = configuredServices().getAudioTranslation().getTargetLanguage();
        return targets.contains(language) ? language : LangUtil.getDeviceTranslationLanguage(App.get(), targets);
    }

    public static void putTargetLanguage(String language) {
        preferences().edit().putString(TARGET_LANGUAGE, language).apply();
    }

    public record Credentials(String key, String account) {

        @Override
        public String toString() {
            return AudioTranslationSetting.Credentials.class.getSimpleName();
        }
    }

    public record ServiceOption(AudioTranslationService service, Credentials credentials, boolean enabled, String model) {

        public boolean isReady() {
            // LOCAL needs no credentials, but the selected recognition
            // language pack must be downloaded before it can recognize.
            if (service.isLocal()) return enabled && SherpaModelManager.isInstalled(getSourceLanguagePack());
            return enabled && validate() == null;
        }

        private boolean canTranslate(boolean canPrefetch, boolean canRealtime) {
            return service.canTranslate(canPrefetch, canRealtime) && isReady();
        }

        @Nullable
        public ValidationError validate() {
            if (service.isLocal()) return null;
            if (service == AudioTranslationService.CLOUDFLARE) return validateCloudflare();
            if (service.isCustom()) return validateCustom();
            if (credentials.key().isEmpty() || !credentials.key().chars().allMatch(value -> value > 32 && value < 127)) return ValidationError.KEY;
            return service == AudioTranslationService.DOUBAO && credentials.key().startsWith("ark-") ? ValidationError.KEY_TYPE : null;
        }

        @Nullable
        private ValidationError validateCustom() {
            SubtitleTranslationSetting.Field error = CustomTranslationSetting.config(credentials.account(), credentials.key()).validate();
            if (error == null) return null;
            return error == SubtitleTranslationSetting.Field.KEY ? ValidationError.KEY : ValidationError.ENDPOINT;
        }

        @Nullable
        private ValidationError validateCloudflare() {
            SubtitleTranslationSetting.Field error = cloudflareConfig(normalizedAccount(), credentials.key(), model).validate();
            if (error == null) return null;
            return switch (error) {
                case KEY -> ValidationError.KEY;
                case ENDPOINT -> ValidationError.ACCOUNT;
                case MODEL -> ValidationError.MODEL;
            };
        }

        public AudioTranslationService.Selection selection(String sourceLanguage) {
            String account = service.isCustom() ? credentials.account() : normalizedAccount();
            return new AudioTranslationService.Selection(service, credentials.key(), sourceLanguage, account, model);
        }

        private String normalizedAccount() {
            return credentials.account().toLowerCase(Locale.ROOT);
        }
    }

    private AudioTranslationSetting() {
    }

    public static List<AudioTranslationService> getReadyServices(boolean canPrefetch, boolean canRealtime) {
        // Local sherpa-onnx speech translation is the only route.
        // The cloud subtitle/audio translation services were removed
        // from the UI and must never enter routing again, even if
        // old keys or enabled flags are still stored; their code is
        // kept only as unused legacy. LOCAL is realtime-only, so a
        // prefetch-only context cannot use it either.
        if (!canRealtime) return List.of();
        ServiceOption local = getOption(AudioTranslationService.LOCAL);
        return local.isReady() ? List.of(AudioTranslationService.LOCAL) : List.of();
    }

    private static boolean isEnabled(SharedPreferences values, AudioTranslationService service, boolean defaultEnabled) {
        String enabled = values.getString(enabledKey(service), null);
        return enabled == null ? defaultEnabled : Boolean.parseBoolean(enabled);
    }

    public static void putEnabled(AudioTranslationService service, boolean enabled) {
        if (service.isCustom()) {
            CustomTranslationSetting.current().saveEnabled(Mode.AUDIO, enabled);
            return;
        }
        preferences().edit().putString(enabledKey(service), Boolean.toString(enabled)).apply();
    }

    private static String enabledKey(AudioTranslationService service) {
        return service.name() + "_enabled";
    }

    public static List<ServiceOption> getOptions() {
        return options().toList();
    }

    private static Stream<ServiceOption> options() {
        SharedPreferences values = preferences();
        CustomTranslationSetting custom = CustomTranslationSetting.current();
        List<String> priority = custom.priority(Mode.AUDIO, values.getString(PRIORITY, ""));
        return TranslationServiceOrder.orderedServices(priority, AudioTranslationService.values(), AudioTranslationService::find, service -> service.label)
                .map(service -> resolveOption(values, service, custom, null));
    }

    public static ServiceOption getOption(AudioTranslationService service) {
        return resolveOption(preferences(), service, CustomTranslationSetting.current(), null);
    }

    public static ServiceOption resolveOption(AudioTranslationService service, Credentials draft) {
        return resolveOption(preferences(), service, CustomTranslationSetting.current(), draft);
    }

    private static ServiceOption resolveOption(SharedPreferences values, AudioTranslationService service, CustomTranslationSetting custom, @Nullable Credentials draft) {
        // Local speech is opt-in: playback auto-starts recognition
        // when this is on, so the default must be off until the user
        // enables it in settings (or starts it from the track dialog,
        // which stores an explicit true). A pack downloaded without
        // saving the switch therefore does not silently turn it on;
        // playback instead prompts that it is not enabled yet.
        if (service.isLocal()) return new ServiceOption(service, new Credentials("", ""), isEnabled(values, service, false), "");
        if (service.isCustom()) return resolveCustomOption(custom, draft);
        Service config = custom.service();
        Provider provider = config.getAudioTranslation().getProvider(service.name());
        Group subtitles = config.getSubtitleTranslation();
        if (service == AudioTranslationService.CLOUDFLARE) return resolveCloudflare(values, subtitles, provider, draft);
        String key = provider.getKey();
        Credentials credentials = draft == null ? getStoredCredentials(values, service) : draft;
        if (credentials.key().isEmpty() && !key.isEmpty()) credentials = new Credentials(key, "");
        if (service == AudioTranslationService.GEMINI) return resolveGemini(values, subtitles, provider, credentials);
        if (service == AudioTranslationService.OPENAI) return resolveOpenAi(values, subtitles, provider, credentials);
        return new ServiceOption(service, credentials, isEnabled(values, service, !key.isEmpty()), "");
    }

    private static ServiceOption resolveOpenAi(SharedPreferences values, Group subtitles, Provider provider, Credentials credentials) {
        boolean defaultEnabled = !provider.getKey().isEmpty();
        if (credentials.key().isEmpty()) {
            credentials = getOpenAiCredentials(subtitles);
            defaultEnabled = !credentials.key().isEmpty();
        }
        return new ServiceOption(AudioTranslationService.OPENAI, credentials, isEnabled(values, AudioTranslationService.OPENAI, defaultEnabled), "");
    }

    private static ServiceOption resolveGemini(SharedPreferences values, Group subtitles, Provider provider, Credentials credentials) {
        Config shared = SubtitleTranslationSetting.getConfig(SubtitleTranslationSetting.Service.GEMINI, subtitles);
        boolean official = Config.isOfficialGemini(shared.getUrl());
        boolean inheritedKey = credentials.key().isEmpty() && official && shared.validate() == null;
        if (inheritedKey) credentials = new Credentials(shared.key(), "");
        String model = provider.getModel();
        if (model.isEmpty() && official) model = shared.getModel();
        boolean enabled = isEnabled(values, AudioTranslationService.GEMINI, inheritedKey || !provider.getKey().isEmpty());
        return new ServiceOption(AudioTranslationService.GEMINI, credentials, enabled, model);
    }

    private static ServiceOption resolveCustomOption(CustomTranslationSetting custom, @Nullable Credentials draft) {
        Config connection = draft == null ? custom.connection(Mode.AUDIO) : CustomTranslationSetting.config(draft.account(), draft.key());
        return new ServiceOption(AudioTranslationService.CUSTOM, credentialsOf(connection), custom.isEnabled(Mode.AUDIO), "");
    }

    private static ServiceOption resolveCloudflare(SharedPreferences values, Group subtitles, Provider provider, @Nullable Credentials draft) {
        var subtitleService = SubtitleTranslationSetting.Service.CLOUDFLARE;
        Config local = SubtitleTranslationSetting.getLocalConfig(subtitleService);
        if (draft != null) local = cloudflareConfig(draft.account(), draft.key(), local.model());
        Config shared = SubtitleTranslationSetting.resolve(local, subtitles.getProvider(subtitleService.name()));
        Credentials configured = new Credentials(provider.getKey(), provider.getAccountId());
        boolean hasAudioConnection = !configured.key().isEmpty() || !configured.account().isEmpty();
        Credentials credentials = !local.hasConnection() && hasAudioConnection ? configured : credentialsOf(shared);
        String audioModel = provider.getModel();
        String model = audioModel.isEmpty() ? shared.getModel() : audioModel;
        boolean defaultEnabled = !configured.key().isEmpty() || cloudflareConfig(credentials.account(), credentials.key(), model).validate() == null;
        boolean enabled = isEnabled(values, AudioTranslationService.CLOUDFLARE, defaultEnabled);
        return new ServiceOption(AudioTranslationService.CLOUDFLARE, credentials, enabled, model);
    }

    public static void putPriority(List<AudioTranslationService> services) {
        String priority = services.stream().map(AudioTranslationService::name).collect(Collectors.joining(","));
        preferences().edit().putString(PRIORITY, priority).apply();
    }

    public static boolean applyProbeOrder(List<ServiceOption> options, Map<AudioTranslationService, Long> timings) {
        if (usesConfiguredOrder() || timings.isEmpty() || !getOptions().equals(options)) return false;
        List<AudioTranslationService> order = TranslationServiceOrder.byProbeTime(options, ServiceOption::service, ServiceOption::isReady, timings);
        if (order.isEmpty()) return false;
        putPriority(order);
        return true;
    }

    @Nullable
    public static AudioTranslationService.Selection select(AudioTranslationService service, String sourceLanguage) {
        // Belt and braces for stale carry-over routes: only LOCAL
        // may ever be selected for playback.
        if (!service.isLocal()) return null;
        ServiceOption option = getOption(service);
        return option.isReady() ? option.selection(sourceLanguage) : null;
    }

    public enum ValidationError {
        KEY, KEY_TYPE, ACCOUNT, MODEL, ENDPOINT
    }

    public static Credentials getLocalCredentials(AudioTranslationService service) {
        if (service.isLocal()) return new Credentials("", "");
        if (service.isCustom()) return credentialsOf(CustomTranslationSetting.current().connection(Mode.AUDIO));
        if (service == AudioTranslationService.CLOUDFLARE) {
            Config local = SubtitleTranslationSetting.getLocalConfig(SubtitleTranslationSetting.Service.CLOUDFLARE);
            return credentialsOf(local);
        }
        return getStoredCredentials(preferences(), service);
    }

    private static Credentials getStoredCredentials(SharedPreferences values, AudioTranslationService service) {
        return new Credentials(values.getString(keyFor(service), ""), "");
    }

    private static Credentials credentialsOf(Config config) {
        return new Credentials(config.key(), config.endpoint());
    }

    private static Credentials getOpenAiCredentials(Group subtitles) {
        Config config = SubtitleTranslationSetting.getConfig(SubtitleTranslationSetting.Service.OPENAI, subtitles);
        var url = config.getUrl();
        if (config.validate() != null || !Config.isOfficialOpenAi(url) || !url.isHttps() || url.port() != 443) return new Credentials("", "");
        return new Credentials(config.key(), "");
    }

    public static void putCredentials(AudioTranslationService service, Credentials credentials) {
        if (service.isLocal()) return;
        if (service.isCustom()) {
            CustomTranslationSetting custom = CustomTranslationSetting.current();
            custom.save(Mode.AUDIO, CustomTranslationSetting.config(credentials.account(), credentials.key()), custom.isEnabled(Mode.AUDIO));
            return;
        }
        if (service == AudioTranslationService.CLOUDFLARE) {
            SubtitleTranslationSetting.putConnection(cloudflareConfig(credentials.account(), credentials.key(), ""));
            return;
        }
        preferences().edit().putString(keyFor(service), credentials.key()).apply();
    }

    public static Config prefetchConfig(AudioTranslationService.Selection selection) {
        if (selection.service().isLocal()) throw new IllegalStateException("Local recognition has no prefetch config");
        if (selection.service() == AudioTranslationService.CUSTOM) return CustomTranslationSetting.config(selection.account(), selection.key());
        if (selection.service() == AudioTranslationService.CLOUDFLARE) return cloudflareConfig(selection.account(), selection.key(), selection.model());
        if (selection.service() == AudioTranslationService.GEMINI) return new Config(SubtitleTranslationSetting.Service.GEMINI, "", selection.key(), selection.model());
        return new Config(SubtitleTranslationSetting.Service.OPENAI, "", selection.key(), "");
    }

    public static List<String> getGeminiVocabulary() {
        return configuredServices().getAudioTranslation().getProvider(AudioTranslationService.GEMINI.name()).getCustomVocabulary();
    }

    public static boolean usesConfiguredOrder() {
        return CustomTranslationSetting.current().usesConfiguredOrder(Mode.AUDIO);
    }

    private static Config cloudflareConfig(String account, String key, String model) {
        return new Config(SubtitleTranslationSetting.Service.CLOUDFLARE, account, key, model);
    }

    private static String keyFor(AudioTranslationService service) {
        return service == AudioTranslationService.DOUBAO ? "doubao_voice_key" : service.name() + "_key";
    }

    private static Service configuredServices() {
        return VodConfig.get().getService();
    }

    private static SharedPreferences preferences() {
        SharedPreferences values = App.get().getSharedPreferences("audio_translation_service", Context.MODE_PRIVATE);
        // Owner (27 Dec 2026): live voice translation is off by
        // default. A new install already defaults off (see
        // resolveOption); an earlier install that saved local speech
        // recognition on is turned off once here, on the first access
        // after the update, and turning it on afterwards stays on
        // (the marker is written in the same edit, before any later
        // putEnabled can store an explicit true).
        if (!values.contains(LIVE_TRANSLATION_DEFAULT_OFF_MIGRATED)) {
            values.edit()
                    .putString(enabledKey(AudioTranslationService.LOCAL), Boolean.toString(false))
                    .putBoolean(LIVE_TRANSLATION_DEFAULT_OFF_MIGRATED, true)
                    .apply();
        }
        return values;
    }
}
