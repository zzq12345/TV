package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.databinding.ViewLocalSpeechTranslationBinding;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.custom.LocalSpeechTranslationSettings;

/**
 * Local speech translation settings. The subtitle-translation and
 * audio-translation cloud service lists (and their API-key forms)
 * were removed; only the on-device sherpa-onnx model and the
 * target language remain.
 */
public final class TranslationServicesActivity extends BaseActivity {

    private ViewLocalSpeechTranslationBinding binding;
    private LocalSpeechTranslationSettings settings;

    public static void start(Activity activity) {
        start(activity, false);
    }

    public static void start(Activity activity, boolean audio) {
        activity.startActivity(new Intent(activity, TranslationServicesActivity.class));
    }

    @Override
    protected ViewBinding getBinding() {
        binding = ViewLocalSpeechTranslationBinding.inflate(getLayoutInflater());
        binding.getRoot().setFitsSystemWindows(true);
        return binding;
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        settings = new LocalSpeechTranslationSettings(binding.localTranslationContent, binding.localTranslationTargetLanguage);
        binding.localTranslationTargetLanguage.requestFocus();
    }

    @Override
    protected void onDestroy() {
        if (settings != null) settings.close();
        settings = null;
        super.onDestroy();
    }
}
