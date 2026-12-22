package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.databinding.ViewLocalSpeechTranslationBinding;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.custom.LocalSpeechTranslationSettings;

/**
 * Realtime speech subtitles and translation settings: on-device
 * recognition language packs, target language, translation backend
 * and subtitle display. The old cloud service lists are gone.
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
        settings = new LocalSpeechTranslationSettings(binding.localTranslationContent);
        settings.requestInitialFocus();
    }

    @Override
    protected void onDestroy() {
        if (settings != null) settings.close();
        settings = null;
        super.onDestroy();
    }
}
