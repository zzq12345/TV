package com.fongmi.android.tv.ui.custom;

import android.content.Context;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ViewTranslationServiceBinding;
import com.fongmi.android.tv.player.audio.AudioTranslationProbe;
import com.fongmi.android.tv.player.audio.AudioTranslationService;
import com.fongmi.android.tv.player.audio.SherpaModelManager;
import com.fongmi.android.tv.setting.AudioTranslationSetting;
import com.fongmi.android.tv.setting.AudioTranslationSetting.Credentials;
import com.fongmi.android.tv.setting.AudioTranslationSetting.ServiceOption;
import com.fongmi.android.tv.setting.AudioTranslationSetting.ValidationError;
import com.fongmi.android.tv.setting.CustomTranslationSetting.Mode;
import com.fongmi.android.tv.utils.Util;
import com.google.android.material.textfield.TextInputEditText;

import java.io.IOException;
import java.util.Locale;

public final class AudioTranslationServiceForm {

    private final ViewTranslationServiceBinding binding;
    private final AudioTranslationService service;
    private final Credentials original;
    private final Credentials displayed;
    private final boolean initiallyEnabled;
    @Nullable private final CustomTranslationServiceForm custom;
    @Nullable private TextView testAction;
    @Nullable private AudioTranslationProbe probe;
    private boolean modelErrorVisible;
    private boolean closed;
    private boolean downloading;

    public AudioTranslationServiceForm(ViewTranslationServiceBinding binding, AudioTranslationService service) {
        this.binding = binding;
        this.service = service;
        ServiceOption option = AudioTranslationSetting.getOption(service);
        original = AudioTranslationSetting.getLocalCredentials(service);
        displayed = option.credentials();
        initiallyEnabled = option.enabled();
        custom = service.isCustom() ? new CustomTranslationServiceForm(binding, Mode.AUDIO) : null;
        bindEnabled();
        bindCredentials();
        bindEdits();
        if (service.isLocal()) bindLocalModel();
    }

    private void bindEnabled() {
        if (custom == null) binding.translationEnabled.setChecked(initiallyEnabled);
        binding.translationEnabledRow.setOnClickListener(view -> binding.translationEnabled.performClick());
        binding.translationEnabled.setOnCheckedChangeListener((button, checked) -> clearValidationErrors());
    }

    private void bindCredentials() {
        if (service.isLocal()) binding.translationCredentials.setVisibility(View.GONE);
        if (custom == null) binding.translationKey.setText(displayed.key());
        if (service == AudioTranslationService.CLOUDFLARE) bindCloudflareCredentials();
    }

    private void bindEdits() {
        TranslationServiceControls.watchTextChanges(this::onCredentialsChanged, binding.translationKey, binding.translationAccount);
    }

    private void onCredentialsChanged() {
        clearTest();
        clearValidationErrors();
    }

    private void bindCloudflareCredentials() {
        binding.translationKeyInput.setHint(R.string.translation_cloudflare_token);
        binding.translationAccountInput.setVisibility(View.VISIBLE);
        binding.translationAccount.setText(displayed.account());
    }

    private Credentials readCredentials() {
        Credentials draft = new Credentials(value(binding.translationKey), value(binding.translationAccount));
        return custom == null && draft.equals(displayed) ? original : draft;
    }

    public boolean save() {
        boolean enabled = binding.translationEnabled.isChecked();
        if (service.isLocal()) {
            if (enabled != initiallyEnabled) AudioTranslationSetting.putEnabled(service, enabled);
            return true;
        }
        if (custom != null) return custom.save(enabled);
        Credentials draft = readCredentials();
        if ((enabled || !draft.key().isEmpty()) && !validate(AudioTranslationSetting.resolveOption(service, draft), enabled)) return false;
        boolean credentialsChanged = !draft.equals(original);
        if (credentialsChanged) AudioTranslationSetting.putCredentials(service, draft);
        if (credentialsChanged || enabled != initiallyEnabled) AudioTranslationSetting.putEnabled(service, enabled);
        return true;
    }

    public void bindTestAction(TextView button) {
        if (service.isLocal()) {
            button.setVisibility(View.GONE);
            return;
        }
        testAction = button;
        button.setOnClickListener(this::onTest);
        updateTestAction();
    }

    private void onTest(View view) {
        boolean running = probe != null;
        clearTest();
        if (running) return;
        if (custom != null && !custom.checkCurrent()) return;
        ServiceOption option = AudioTranslationSetting.resolveOption(service, readCredentials());
        if (!validate(option, true)) return;
        Util.hideKeyboard(view);
        var selection = option.selection("en").withTargetLanguage(AudioTranslationSetting.getTargetLanguage());
        AudioTranslationProbe task = new AudioTranslationProbe(view.getResources());
        probe = task;
        updateTestAction();
        showFeedback(view.getContext().getString(R.string.module_testing), false);
        new Thread(() -> runTest(task, selection), "Audio translation test").start();
    }

    private void runTest(AudioTranslationProbe task, AudioTranslationService.Selection selection) {
        AudioTranslationProbe.Result result = task.run(selection);
        App.post(() -> showTestResult(task, result));
    }

    private void showTestResult(AudioTranslationProbe task, AudioTranslationProbe.Result result) {
        if (probe != task) return;
        probe = null;
        updateTestAction();
        Context context = binding.getRoot().getContext();
        if (result.error() != 0) showFeedback(context.getString(result.error()), true);
        else showFeedback(context.getString(R.string.audio_translation_test_result, result.translation(), result.elapsedNanos() / 1_000_000_000.0), false);
    }

    private void showFeedback(CharSequence message, boolean error) {
        TranslationServiceControls.showFeedback(binding.translationTestResult, message, error);
    }

    private void updateTestAction() {
        if (testAction != null) testAction.setText(probe == null ? R.string.module_test : R.string.translation_stop_test);
    }

    private void clearTest() {
        if (probe != null) probe.cancel();
        probe = null;
        updateTestAction();
        hideFeedback();
    }

    public void close() {
        closed = true;
        clearTest();
        testAction = null;
    }


    private void bindLocalModel() {
        binding.localModel.setVisibility(View.VISIBLE);
        binding.localModelDownload.setOnClickListener(view -> onLocalModelAction());
        binding.localModelDelete.setOnClickListener(view -> {
            if (SherpaModelManager.delete(AudioTranslationSetting.getSourceLanguagePack())) refreshLocalModel();
        });
        refreshLocalModel();
    }

    private void onLocalModelAction() {
        if (downloading) {
            SherpaModelManager.cancelDownload();
            return;
        }
        downloading = true;
        refreshLocalModel();
        new Thread(this::downloadLocalModel, "Sherpa model download").start();
    }

    private void downloadLocalModel() {
        IOException failure = null;
        try {
            SherpaModelManager.download(AudioTranslationSetting.getSourceLanguagePack(), (downloaded, total) -> App.post(() -> showLocalProgress(downloaded, total)));
        } catch (IOException e) {
            failure = e;
        }
        IOException result = failure;
        App.post(() -> {
            downloading = false;
            if (closed) return;
            refreshLocalModel();
            if (result != null && !SherpaModelManager.isInstalled(AudioTranslationSetting.getSourceLanguagePack())) {
                showFeedback(binding.getRoot().getContext().getString(R.string.audio_translation_local_model_download_failed), true);
            }
        });
    }

    private void showLocalProgress(long downloaded, long total) {
        if (closed || !downloading) return;
        int percent = total > 0 ? (int) Math.min(100, downloaded * 100 / total) : 0;
        binding.localModelProgress.setVisibility(View.VISIBLE);
        binding.localModelProgress.setProgress(percent);
        binding.localModelStatus.setText(binding.getRoot().getContext().getString(R.string.audio_translation_local_model_downloading, percent));
    }

    private void refreshLocalModel() {
        boolean installed = SherpaModelManager.isInstalled(AudioTranslationSetting.getSourceLanguagePack());
        Context context = binding.getRoot().getContext();
        if (!downloading) binding.localModelProgress.setVisibility(View.GONE);
        binding.localModelStatus.setText(installed
                ? context.getString(R.string.audio_translation_local_model_installed, formatMegabytes(SherpaModelManager.installedBytes(AudioTranslationSetting.getSourceLanguagePack())))
                : context.getString(R.string.audio_translation_local_description));
        binding.localModelDownload.setText(downloading ? R.string.audio_translation_local_model_cancel : R.string.audio_translation_local_model_download);
        binding.localModelDownload.setVisibility(installed && !downloading ? View.GONE : View.VISIBLE);
        binding.localModelDelete.setVisibility(installed && !downloading ? View.VISIBLE : View.GONE);
    }

    private static String formatMegabytes(long bytes) {
        return String.format(Locale.getDefault(), "%.0f MB", bytes / 1_000_000.0);
    }

    private boolean validate(ServiceOption option, boolean checkModel) {
        clearValidationErrors();
        ValidationError error = option.validate();
        if (error == null || !checkModel && error == ValidationError.MODEL) return true;
        switch (error) {
            case KEY -> TranslationServiceControls.showFieldError(binding.translationKeyInput, R.string.translation_invalid_key);
            case KEY_TYPE -> TranslationServiceControls.showFieldError(binding.translationKeyInput, R.string.audio_translation_doubao_key_required);
            case ACCOUNT -> TranslationServiceControls.showFieldError(binding.translationAccountInput, R.string.translation_cloudflare_invalid_account);
            case MODEL -> showModelError();
            case ENDPOINT -> TranslationServiceControls.showFieldError(binding.translationAccountInput, R.string.translation_custom_invalid_url);
        }
        return false;
    }

    private void showModelError() {
        clearTest();
        modelErrorVisible = true;
        showFeedback(binding.getRoot().getContext().getString(R.string.audio_translation_cloudflare_invalid_model), true);
    }

    private void clearValidationErrors() {
        binding.translationKeyInput.setError(null);
        binding.translationAccountInput.setError(null);
        if (modelErrorVisible) hideFeedback();
    }

    private void hideFeedback() {
        modelErrorVisible = false;
        binding.translationTestResult.setVisibility(View.GONE);
    }

    private static String value(TextInputEditText field) {
        return field.getText() == null ? "" : field.getText().toString().strip();
    }
}
