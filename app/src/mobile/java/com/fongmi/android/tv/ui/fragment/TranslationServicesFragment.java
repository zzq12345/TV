package com.fongmi.android.tv.ui.fragment;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.databinding.ViewLocalSpeechTranslationBinding;
import com.fongmi.android.tv.ui.activity.TranslationServicesActivity;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.custom.LocalSpeechTranslationSettings;

/**
 * Realtime speech subtitles and translation settings: on-device
 * recognition language packs, target language, translation backend
 * and subtitle display. The old cloud service lists are gone.
 */
public final class TranslationServicesFragment extends BaseFragment {

    private ViewLocalSpeechTranslationBinding binding;
    private LocalSpeechTranslationSettings settings;

    public static TranslationServicesFragment newInstance() {
        return newInstance(false);
    }

    public static TranslationServicesFragment newInstance(boolean audio) {
        return new TranslationServicesFragment();
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = ViewLocalSpeechTranslationBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        settings = new LocalSpeechTranslationSettings(binding.localTranslationContent);
        if (requireActivity() instanceof TranslationServicesActivity activity) {
            binding.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material);
            binding.toolbar.setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description);
            binding.toolbar.setNavigationOnClickListener(view -> activity.finish());
        }
    }

    @Override
    public void onDestroyView() {
        if (settings != null) settings.close();
        settings = null;
        binding = null;
        super.onDestroyView();
    }
}
