package com.fongmi.android.tv.ui.custom;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.ViewGroup;
import android.widget.Button;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ViewTranslationServiceBinding;
import com.fongmi.android.tv.player.audio.AudioTranslationService;
import com.fongmi.android.tv.setting.AudioTranslationSetting;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;
import java.util.Locale;

/**
 * Settings for local sherpa-onnx speech translation: the only
 * translation left. Shows just the enable switch, the recognition
 * model status/download/delete (via {@link AudioTranslationServiceForm}
 * for {@link AudioTranslationService#LOCAL}, which has no credentials)
 * and the target language. The old subtitle-translation and
 * audio-translation service lists and API-key forms are gone.
 */
public final class LocalSpeechTranslationSettings {

    private final Context context;
    private final Button targetLanguage;
    private final AudioTranslationServiceForm form;

    public LocalSpeechTranslationSettings(ViewGroup container, Button targetLanguage) {
        this.context = container.getContext();
        this.targetLanguage = targetLanguage;
        ViewTranslationServiceBinding binding = ViewTranslationServiceBinding.inflate(LayoutInflater.from(context), container, true);
        form = new AudioTranslationServiceForm(binding, AudioTranslationService.LOCAL);
        // No save button on this page: persist the switch immediately.
        binding.translationEnabled.setOnCheckedChangeListener((button, checked) -> AudioTranslationSetting.putEnabled(AudioTranslationService.LOCAL, checked));
        targetLanguage.setOnClickListener(view -> chooseTargetLanguage());
        refreshTargetLanguage();
    }

    private void refreshTargetLanguage() {
        targetLanguage.setText(context.getString(R.string.translation_target_language, languageName(AudioTranslationSetting.getTargetLanguage())));
    }

    private void chooseTargetLanguage() {
        List<String> languages = AudioTranslationService.TARGET_LANGUAGES;
        CharSequence[] names = languages.stream().map(this::languageName).toArray(CharSequence[]::new);
        int selected = languages.indexOf(AudioTranslationSetting.getTargetLanguage());
        new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.content_translation_language)
                .setSingleChoiceItems(names, selected, (dialog, which) -> {
                    AudioTranslationSetting.putTargetLanguage(languages.get(which));
                    refreshTargetLanguage();
                    dialog.dismiss();
                })
                .show();
    }

    private String languageName(String code) {
        return switch (code) {
            case "zh-TW" -> context.getString(R.string.content_translation_traditional_chinese);
            case "zh-CN" -> context.getString(R.string.content_translation_simplified_chinese);
            default -> Locale.forLanguageTag(code).getDisplayName(context.getResources().getConfiguration().getLocales().get(0));
        };
    }

    public void close() {
        form.close();
    }
}
