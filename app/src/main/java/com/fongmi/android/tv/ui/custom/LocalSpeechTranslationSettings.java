package com.fongmi.android.tv.ui.custom;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.annotation.StringRes;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ViewLocalSpeechTranslationSettingsBinding;
import com.fongmi.android.tv.player.audio.AudioTranslationService;
import com.fongmi.android.tv.player.audio.SherpaModelManager;
import com.fongmi.android.tv.player.subtitle.FreeTextTranslation;
import com.fongmi.android.tv.player.subtitle.LocalOfflineTranslation;
import com.fongmi.android.tv.setting.AudioTranslationSetting;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;

/**
 * "Realtime speech subtitles and translation" settings, written for
 * this app: an enable switch for playback-audio recognition, a
 * recognition-language (language pack) picker with download/delete,
 * the subtitle target language, the translation backend and the
 * subtitle display mode.
 *
 * <p>Every choice is a draft held in this object; nothing is
 * persisted until the user presses "Save and apply". Downloading or
 * deleting a language pack is the one immediate action, because it
 * manages files on disk rather than a preference.
 */
public final class LocalSpeechTranslationSettings {

    private static final List<String> BACKENDS = backends();

    /**
     * Backend picker order: whatever
     * {@link AudioTranslationSetting#TRANSLATION_BACKENDS} declares,
     * with the local offline backend guaranteed present (right after
     * "off") even if that list has not picked it up yet.
     */
    private static List<String> backends() {
        List<String> backends = new java.util.ArrayList<>(AudioTranslationSetting.TRANSLATION_BACKENDS);
        if (!backends.contains(AudioTranslationSetting.BACKEND_LOCAL_OFFLINE)) {
            int off = backends.indexOf(AudioTranslationSetting.BACKEND_OFF);
            backends.add(off >= 0 ? off + 1 : 0, AudioTranslationSetting.BACKEND_LOCAL_OFFLINE);
        }
        return List.copyOf(backends);
    }
    private static final List<String> DISPLAY_MODES = List.of(AudioTranslationSetting.DISPLAY_BILINGUAL, AudioTranslationSetting.DISPLAY_TRANSLATED, AudioTranslationSetting.DISPLAY_ORIGINAL);
    // Simplified Chinese first, then Traditional Chinese, then English:
    // the two Chinese variants are the point of this setting, so they
    // are listed explicitly instead of relying on locale display names.
    private static final List<String> TARGET_LANGUAGES = List.of("zh-CN", "zh-TW", "en");

    private final Context context;
    private final ViewLocalSpeechTranslationSettingsBinding binding;

    private boolean draftEnabled;
    private String draftSourcePack;
    private String draftTargetLanguage;
    private String draftBackend;
    private String draftDisplayMode;

    private boolean closed;
    private boolean downloading;
    private int downloadPercent;
    // A local offline model download/delete is running on a thread.
    private boolean localOfflineBusy;
    private boolean localOfflineDeleting;

    public LocalSpeechTranslationSettings(ViewGroup container) {
        this.context = container.getContext();
        binding = ViewLocalSpeechTranslationSettingsBinding.inflate(LayoutInflater.from(context), container, true);
        draftEnabled = AudioTranslationSetting.getOption(AudioTranslationService.LOCAL).enabled();
        draftSourcePack = AudioTranslationSetting.getSourceLanguagePack();
        draftTargetLanguage = AudioTranslationSetting.getTargetLanguage();
        if (!TARGET_LANGUAGES.contains(draftTargetLanguage)) draftTargetLanguage = "zh-CN";
        draftBackend = AudioTranslationSetting.getTranslationBackend();
        draftDisplayMode = AudioTranslationSetting.getSubtitleDisplayMode();
        // A download started on a previous visit may still be running.
        downloading = SherpaModelManager.isDownloading();
        bind();
        refresh();
    }

    private void bind() {
        binding.localSpeechEnabled.setChecked(draftEnabled);
        binding.localSpeechEnabled.setOnCheckedChangeListener((button, checked) -> draftEnabled = checked);
        binding.localSpeechEnabledRow.setOnClickListener(view -> binding.localSpeechEnabled.performClick());
        binding.localSpeechSourceLanguage.setOnClickListener(view -> chooseSourcePack());
        binding.localSpeechPackDownload.setOnClickListener(view -> onPackDownload());
        binding.localSpeechPackDelete.setOnClickListener(view -> onPackDelete());
        binding.localSpeechTargetLanguage.setOnClickListener(view -> chooseTargetLanguage());
        binding.localSpeechBackend.setOnClickListener(view -> chooseBackend());
        binding.localSpeechLocalOfflineDownload.setOnClickListener(view -> onLocalOfflineDownload());
        binding.localSpeechLocalOfflineDelete.setOnClickListener(view -> onLocalOfflineDelete());
        binding.localSpeechDisplayMode.setOnClickListener(view -> chooseDisplayMode());
        binding.localSpeechLlmUrl.setText(AudioTranslationSetting.getLlmUrl());
        binding.localSpeechLlmKey.setText(AudioTranslationSetting.getLlmKey());
        binding.localSpeechLlmModel.setText(AudioTranslationSetting.getLlmModel());
        binding.localSpeechMtranUrl.setText(AudioTranslationSetting.getMtranUrl());
        binding.localSpeechMtranToken.setText(AudioTranslationSetting.getMtranToken());
        binding.localSpeechTest.setOnClickListener(view -> testBackend());
        binding.localSpeechSave.setOnClickListener(view -> save());
    }

    /** First remote-control stop: the enable switch. */
    public void requestInitialFocus() {
        binding.localSpeechEnabled.requestFocus();
    }

    public void close() {
        // Do not cancel a running download: it keeps going in the
        // background and the pack is ready next time this page opens.
        closed = true;
    }

    private boolean testing;

    /** One-tap test of the draft backend config and its latency. */
    private void testBackend() {
        if (testing) return;
        testing = true;
        binding.localSpeechTest.setEnabled(false);
        binding.localSpeechTestResult.setVisibility(View.VISIBLE);
        binding.localSpeechTestResult.setText(R.string.local_speech_test_running);
        String backend = draftBackend;
        String target = draftTargetLanguage;
        String llmUrl = text(binding.localSpeechLlmUrl);
        String llmKey = text(binding.localSpeechLlmKey);
        String llmModel = text(binding.localSpeechLlmModel);
        String mtranUrl = text(binding.localSpeechMtranUrl);
        String mtranToken = text(binding.localSpeechMtranToken);
        new Thread(() -> {
            FreeTextTranslation.ProbeResult result = FreeTextTranslation.probe(backend, target,
                    llmUrl, llmKey, llmModel, mtranUrl, mtranToken);
            App.post(() -> {
                testing = false;
                if (closed) return;
                binding.localSpeechTest.setEnabled(true);
                binding.localSpeechTestResult.setText(result.ok()
                        ? context.getString(R.string.local_speech_test_ok, backendName(backend), result.elapsedMs(), result.detail())
                        : context.getString(R.string.local_speech_test_failed, backendName(backend), result.elapsedMs(), result.detail()));
            });
        }, "Translation backend test").start();
    }

    private void save() {
        AudioTranslationSetting.putEnabled(AudioTranslationService.LOCAL, draftEnabled);
        AudioTranslationSetting.putSourceLanguagePack(draftSourcePack);
        AudioTranslationSetting.putTargetLanguage(draftTargetLanguage);
        AudioTranslationSetting.putTranslationBackend(draftBackend);
        AudioTranslationSetting.putBackendConnection(text(binding.localSpeechLlmUrl), text(binding.localSpeechLlmKey), text(binding.localSpeechLlmModel), text(binding.localSpeechMtranUrl), text(binding.localSpeechMtranToken));
        AudioTranslationSetting.putSubtitleDisplayMode(draftDisplayMode);
        boolean packMissing = draftEnabled && !SherpaModelManager.isInstalled(draftSourcePack);
        boolean backendMissing = (AudioTranslationSetting.BACKEND_LLM.equals(draftBackend)
                && (text(binding.localSpeechLlmUrl).isEmpty() || text(binding.localSpeechLlmModel).isEmpty()))
                || (AudioTranslationSetting.BACKEND_MTRAN.equals(draftBackend) && text(binding.localSpeechMtranUrl).isEmpty());
        // Local offline selected but its model is not on the device
        // (or the recognition language has no local model at all,
        // e.g. Cantonese): say so instead of a plain "saved", since
        // subtitles would silently stay on the recognized original.
        boolean localOfflineMissing = AudioTranslationSetting.BACKEND_LOCAL_OFFLINE.equals(draftBackend)
                && !LocalOfflineTranslation.isReady(draftSourcePack, draftTargetLanguage);
        int message = backendMissing ? R.string.local_speech_saved_backend_missing
                : packMissing && localOfflineMissing ? R.string.local_speech_saved_pack_and_local_offline_missing
                : localOfflineMissing ? R.string.local_speech_saved_local_offline_missing
                : packMissing ? R.string.local_speech_saved_pack_missing : R.string.local_speech_saved;
        int duration = backendMissing || packMissing || localOfflineMissing ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT;
        App.post(() -> Toast.makeText(context, message, duration).show());
    }

    private void chooseSourcePack() {
        List<String> packs = AudioTranslationSetting.SOURCE_LANGUAGE_PACKS;
        choose(R.string.local_speech_choose_source, packs, this::sourcePackName, draftSourcePack, which -> {
            draftSourcePack = packs.get(which);
            hidePackFeedback();
            hideLocalOfflineFeedback();
            refresh();
        });
    }

    private void chooseTargetLanguage() {
        choose(R.string.local_speech_choose_target, TARGET_LANGUAGES, this::targetLanguageName, draftTargetLanguage, which -> {
            draftTargetLanguage = TARGET_LANGUAGES.get(which);
            hideLocalOfflineFeedback();
            refresh();
        });
    }

    private void chooseBackend() {
        choose(R.string.local_speech_choose_backend, BACKENDS, this::backendName, draftBackend, which -> {
            draftBackend = BACKENDS.get(which);
            hideLocalOfflineFeedback();
            refresh();
        });
    }

    private void chooseDisplayMode() {
        choose(R.string.local_speech_choose_display, DISPLAY_MODES, this::displayModeName, draftDisplayMode, which -> {
            draftDisplayMode = DISPLAY_MODES.get(which);
            refresh();
        });
    }

    private void choose(@StringRes int title, List<String> values, java.util.function.Function<String, String> name, String selected, IntConsumer onPicked) {
        CharSequence[] names = values.stream().map(name).toArray(CharSequence[]::new);
        new MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setSingleChoiceItems(names, values.indexOf(selected), (dialog, which) -> {
                    onPicked.accept(which);
                    dialog.dismiss();
                })
                .show();
    }

    private void onPackDownload() {
        if (downloading) {
            SherpaModelManager.cancelDownload();
            watchDownloadEnd();
            return;
        }
        String pack = draftSourcePack;
        downloading = true;
        downloadPercent = 0;
        hidePackFeedback();
        refresh();
        new Thread(() -> downloadPack(pack), "Sherpa language pack download").start();
    }

    private void downloadPack(String pack) {
        IOException failure = null;
        try {
            SherpaModelManager.download(pack, (downloaded, total) -> App.post(() -> showDownloadProgress(downloaded, total)));
        } catch (IOException e) {
            failure = e;
        }
        IOException result = failure;
        App.post(() -> {
            downloading = false;
            if (closed) return;
            refresh();
            if (result != null && !SherpaModelManager.isInstalled(pack)) showPackFeedback(R.string.local_speech_pack_download_failed);
        });
    }

    /** After cancelling a download this page did not start, wait for it to actually stop. */
    private void watchDownloadEnd() {
        new Thread(() -> {
            while (SherpaModelManager.isDownloading()) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            App.post(() -> {
                downloading = false;
                if (!closed) refresh();
            });
        }, "Sherpa language pack download watch").start();
    }

    private void showDownloadProgress(long downloaded, long total) {
        if (closed || !downloading) return;
        long expected = total > 0 ? total : SherpaModelManager.downloadBytes(draftSourcePack);
        downloadPercent = expected > 0 ? (int) Math.min(100, downloaded * 100 / expected) : 0;
        binding.localSpeechPackProgress.setVisibility(View.VISIBLE);
        binding.localSpeechPackProgress.setProgress(downloadPercent);
        binding.localSpeechPackStatus.setText(context.getString(R.string.local_speech_pack_downloading, sourcePackName(draftSourcePack), downloadPercent));
    }

    private void onPackDelete() {
        if (downloading) return;
        hidePackFeedback();
        if (SherpaModelManager.delete(draftSourcePack)) refresh();
        else showPackFeedback(R.string.local_speech_pack_delete_failed);
    }

    private void refresh() {
        binding.localSpeechSourceLanguage.setText(context.getString(R.string.local_speech_source_language, sourcePackName(draftSourcePack)));
        binding.localSpeechTargetLanguage.setText(context.getString(R.string.local_speech_target_language, targetLanguageName(draftTargetLanguage)));
        binding.localSpeechBackend.setText(context.getString(R.string.local_speech_backend, backendName(draftBackend)));
        binding.localSpeechDisplayMode.setText(context.getString(R.string.local_speech_display_mode, displayModeName(draftDisplayMode)));
        binding.localSpeechLlmFields.setVisibility(AudioTranslationSetting.BACKEND_LLM.equals(draftBackend) ? View.VISIBLE : View.GONE);
        binding.localSpeechMtranFields.setVisibility(AudioTranslationSetting.BACKEND_MTRAN.equals(draftBackend) ? View.VISIBLE : View.GONE);
        binding.localSpeechLocalOfflineFields.setVisibility(AudioTranslationSetting.BACKEND_LOCAL_OFFLINE.equals(draftBackend) ? View.VISIBLE : View.GONE);
        refreshPack();
        refreshLocalOffline();
    }

    /**
     * Local offline model state for the draft recognition pack and
     * target language. Only shown while that backend is selected;
     * the caveats (one-time ~30 MB download through the Google model
     * service, no Google services on e.g. the N1 may fail, ML Kit
     * models cannot be imported manually, no Cantonese, offline
     * afterwards) are the static description under the status line.
     */
    private void refreshLocalOffline() {
        if (!AudioTranslationSetting.BACKEND_LOCAL_OFFLINE.equals(draftBackend)) return;
        if (localOfflineBusy) {
            binding.localSpeechLocalOfflineStatus.setText(localOfflineDeleting
                    ? R.string.local_speech_local_offline_deleting
                    : R.string.local_speech_local_offline_downloading);
            binding.localSpeechLocalOfflineDownload.setEnabled(false);
            binding.localSpeechLocalOfflineDelete.setEnabled(false);
            return;
        }
        String sourceTag = LocalOfflineTranslation.settingsSourceTag(draftSourcePack, draftTargetLanguage);
        if (sourceTag == null || sourceTag.isEmpty()) {
            // No local model for this recognition language (Cantonese).
            binding.localSpeechLocalOfflineStatus.setText(R.string.local_speech_local_offline_unsupported);
            binding.localSpeechLocalOfflineDownload.setEnabled(false);
            binding.localSpeechLocalOfflineDelete.setEnabled(false);
            return;
        }
        boolean ready = LocalOfflineTranslation.isReady(draftSourcePack, draftTargetLanguage);
        binding.localSpeechLocalOfflineStatus.setText(context.getString(ready
                ? R.string.local_speech_local_offline_ready
                : R.string.local_speech_local_offline_not_downloaded, sourceTag, targetLanguageName(draftTargetLanguage)));
        binding.localSpeechLocalOfflineDownload.setEnabled(!ready);
        binding.localSpeechLocalOfflineDelete.setEnabled(ready);
    }

    private void onLocalOfflineDownload() {
        runLocalOffline(false);
    }

    private void onLocalOfflineDelete() {
        runLocalOffline(true);
    }

    /** Download/delete is immediate (files on disk), like language packs; both calls block, so they run off the UI thread. */
    private void runLocalOffline(boolean delete) {
        if (localOfflineBusy) return;
        String pack = draftSourcePack;
        String target = draftTargetLanguage;
        localOfflineBusy = true;
        localOfflineDeleting = delete;
        hideLocalOfflineFeedback();
        refresh();
        new Thread(() -> {
            boolean failed = false;
            try {
                if (delete) LocalOfflineTranslation.delete(pack, target);
                else LocalOfflineTranslation.download(pack, target);
            } catch (Exception | LinkageError e) {
                // Includes the no-Google-services download failure;
                // the feedback line explains it instead of crashing.
                failed = true;
            }
            boolean result = failed;
            App.post(() -> {
                localOfflineBusy = false;
                localOfflineDeleting = false;
                if (closed) return;
                refresh();
                boolean done = delete
                        ? !LocalOfflineTranslation.isReady(pack, target)
                        : LocalOfflineTranslation.isReady(pack, target);
                if (result || !done) showLocalOfflineFeedback(delete
                        ? R.string.local_speech_local_offline_delete_failed
                        : R.string.local_speech_local_offline_download_failed);
            });
        }, delete ? "Local offline model delete" : "Local offline model download").start();
    }

    private void showLocalOfflineFeedback(@StringRes int message) {
        binding.localSpeechLocalOfflineFeedback.setText(message);
        binding.localSpeechLocalOfflineFeedback.setVisibility(View.VISIBLE);
    }

    private void hideLocalOfflineFeedback() {
        binding.localSpeechLocalOfflineFeedback.setVisibility(View.GONE);
    }

    private void refreshPack() {
        boolean installed = SherpaModelManager.isInstalled(draftSourcePack);
        String packName = sourcePackName(draftSourcePack);
        if (downloading) {
            binding.localSpeechPackStatus.setText(context.getString(R.string.local_speech_pack_downloading, packName, downloadPercent));
            binding.localSpeechPackProgress.setVisibility(View.VISIBLE);
            binding.localSpeechPackProgress.setProgress(downloadPercent);
        } else {
            binding.localSpeechPackProgress.setVisibility(View.GONE);
            if (installed) {
                binding.localSpeechPackStatus.setText(context.getString(R.string.local_speech_pack_installed, packName, formatBytes(SherpaModelManager.installedBytes(draftSourcePack))));
            } else {
                long bytes = SherpaModelManager.downloadBytes(draftSourcePack);
                binding.localSpeechPackStatus.setText(bytes > 0
                        ? context.getString(R.string.local_speech_pack_not_installed, packName, formatBytes(bytes))
                        : context.getString(R.string.local_speech_pack_not_installed_no_size, packName));
            }
        }
        binding.localSpeechSourceLanguage.setEnabled(!downloading);
        binding.localSpeechPackDownload.setText(downloading ? R.string.audio_translation_local_model_cancel : R.string.local_speech_pack_download);
        binding.localSpeechPackDownload.setEnabled(downloading || !installed);
        binding.localSpeechPackDelete.setEnabled(!downloading && installed);
    }

    private void showPackFeedback(@StringRes int message) {
        binding.localSpeechPackFeedback.setText(message);
        binding.localSpeechPackFeedback.setVisibility(View.VISIBLE);
    }

    private void hidePackFeedback() {
        binding.localSpeechPackFeedback.setVisibility(View.GONE);
    }

    private String sourcePackName(String pack) {
        int name = switch (pack) {
            case "zh" -> R.string.local_speech_source_zh;
            case "yue" -> R.string.local_speech_source_yue;
            case "en" -> R.string.local_speech_source_en;
            case "fr" -> R.string.local_speech_source_fr;
            case "es" -> R.string.local_speech_source_es;
            case "ja" -> R.string.local_speech_source_ja;
            case "de" -> R.string.local_speech_source_de;
            case "ko" -> R.string.local_speech_source_ko;
            default -> R.string.local_speech_source_zh_en;
        };
        return context.getString(name);
    }

    private String targetLanguageName(String code) {
        return switch (code) {
            case "zh-CN" -> context.getString(R.string.content_translation_simplified_chinese);
            case "zh-TW" -> context.getString(R.string.content_translation_traditional_chinese);
            default -> Locale.forLanguageTag(code).getDisplayName(context.getResources().getConfiguration().getLocales().get(0));
        };
    }

    private String backendName(String backend) {
        int name = switch (backend) {
            case AudioTranslationSetting.BACKEND_OFF -> R.string.local_speech_backend_off;
            case AudioTranslationSetting.BACKEND_YOUDAO -> R.string.local_speech_backend_youdao;
            case AudioTranslationSetting.BACKEND_BING -> R.string.local_speech_backend_bing;
            case AudioTranslationSetting.BACKEND_DEEPL -> R.string.local_speech_backend_deepl;
            case AudioTranslationSetting.BACKEND_TENCENT -> R.string.local_speech_backend_tencent;
            case AudioTranslationSetting.BACKEND_DOUBAO_FREE -> R.string.local_speech_backend_doubao_free;
            case AudioTranslationSetting.BACKEND_MYMEMORY -> R.string.local_speech_backend_mymemory;
            case AudioTranslationSetting.BACKEND_LLM -> R.string.local_speech_backend_llm;
            case AudioTranslationSetting.BACKEND_MTRAN -> R.string.local_speech_backend_mtran;
            case AudioTranslationSetting.BACKEND_LOCAL_OFFLINE -> R.string.local_speech_backend_local_offline;
            default -> R.string.local_speech_backend_google;
        };
        return context.getString(name);
    }

    private static String text(android.widget.EditText edit) {
        return edit.getText() == null ? "" : edit.getText().toString().strip();
    }

    private String displayModeName(String mode) {
        int name = switch (mode) {
            case AudioTranslationSetting.DISPLAY_TRANSLATED -> R.string.local_speech_display_translated;
            case AudioTranslationSetting.DISPLAY_ORIGINAL -> R.string.local_speech_display_original;
            default -> R.string.local_speech_display_bilingual;
        };
        return context.getString(name);
    }

    private static String formatBytes(long bytes) {
        if (bytes >= 1_000_000_000L) return String.format(Locale.getDefault(), "%.1f GB", bytes / 1_000_000_000.0);
        if (bytes >= 1_000_000L) return String.format(Locale.getDefault(), "%.0f MB", bytes / 1_000_000.0);
        return String.format(Locale.getDefault(), "%.0f KB", bytes / 1_000.0);
    }
}
