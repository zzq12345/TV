package com.fongmi.android.tv.ui.dialog;

import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.activity.ComponentDialog;
import androidx.activity.OnBackPressedCallback;
import androidx.annotation.IdRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.FragmentManager;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.media3.common.C;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.util.TrackSelectionUtil;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.DialogSubtitleTranslationBinding;
import com.fongmi.android.tv.databinding.ViewSettingSliderBinding;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.audio.AudioTranslationService;
import com.fongmi.android.tv.player.audio.AudioTranslationService.Route;
import com.fongmi.android.tv.player.audio.SherpaModelManager;
import com.fongmi.android.tv.setting.AudioTranslationSetting;
import com.fongmi.android.tv.ui.activity.PlaybackActivity;
import com.fongmi.android.tv.ui.activity.TranslationServicesActivity;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.SliderUtil;
import com.fongmi.android.tv.utils.SubtitleOffsetUtil;
import com.fongmi.android.tv.utils.Util;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Local speech translation only.
 *
 * <p>The original cloud subtitle translation and cloud audio-track
 * translation were removed. This dialog is just the on/off switch
 * (plus target language) for on-device sherpa-onnx recognition, so
 * it works with no subtitle track at all; when the recognition
 * model is not downloaded yet it guides the user to the download
 * in settings. Choosing a subtitle track itself is unaffected and
 * stays in {@link TrackDialog}.
 */
public final class TrackTranslationDialog {

    private static final String TAG = "TrackTranslationDialog";
    private static final int DEFAULT_FOCUS = -1;
    private static final long STATUS_UPDATE_MS = 350;
    private static final float AUDIO_OFFSET_STEP_MS = 100;

    private final PlaybackActivity activity;
    private final PlayerManager player;
    private final long playbackAttempt;
    @Nullable private final String playbackId;
    private final Deque<Step> history = new ArrayDeque<>();
    private final Runnable updateStatus = this::pollStatus;
    private final OnBackPressedCallback backCallback = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            goBack();
        }
    };
    private DialogFragment sheet;
    private DialogSubtitleTranslationBinding binding;
    private View stop;
    private Step step;
    private PlaybackState playbackState;

    private TrackTranslationDialog(PlaybackActivity activity, PlayerManager player) {
        this.activity = activity;
        this.player = player;
        this.playbackAttempt = player.getPlaybackAttempt();
        this.playbackId = player.getPlaybackId();
    }

    static boolean canShow(PlayerManager player, @C.TrackType int type) {
        if (player.isReleased()) return false;
        // Both the audio-track and the subtitle-track entries open
        // local speech translation; no subtitle track is required.
        if (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_TEXT) return false;
        return player.haveTrack(C.TRACK_TYPE_AUDIO) || player.isAudioSubtitleTranslationEnabled();
    }

    static boolean show(PlaybackActivity activity, PlayerManager player, @C.TrackType int type) {
        if (!canShow(player, type)) return false;
        TrackTranslationDialog picker = new TrackTranslationDialog(activity, player);
        picker.playbackState = picker.readPlaybackState();
        picker.open(picker.rootPage(picker.playbackState));
        return picker.sheet != null;
    }

    private void openLocalTranslationSettings() {
        if (sheet != null) sheet.dismiss();
        TranslationServicesActivity.start(activity, true);
    }

    private Page rootPage(PlaybackState state) {
        List<Choice> choices = new ArrayList<>();
        if (!state.translating()) {
            if (!SherpaModelManager.isInstalled(AudioTranslationSetting.getSourceLanguagePack())) {
                choices.add(new Choice(R.id.translationSetupService, activity.getString(R.string.audio_translation_local_model_download), this::openLocalTranslationSettings));
            } else if (state.service() != null || !state.enabled()) {
                choices.add(new Choice(R.id.translationCurrentAudio, activity.getString(R.string.translation_local_speech_start), this::startLocalSpeech));
            }
        }
        choices.add(new Choice(R.id.translationAudioTargetLanguage, activity.getString(R.string.translation_target_language, languageName(audioTargetLanguage())), this::onAudioTargetLanguage));
        return new Page(R.string.audio_translation_title, choices, state.help());
    }

    private void startLocalSpeech() {
        if (!isCurrentPlayback()) return;
        if (player.isAudioSubtitleTranslationEnabled()) {
            sheet.dismiss();
            return;
        }
        if (!SherpaModelManager.isInstalled(AudioTranslationSetting.getSourceLanguagePack())) {
            openLocalTranslationSettings();
            return;
        }
        // Turning it on here is the opt-in; it also re-enables the
        // local route if it was switched off in settings.
        AudioTranslationSetting.putEnabled(AudioTranslationService.LOCAL, true);
        AudioTranslationService service = player.getPreferredAudioTranslationService();
        TrackSelectionOverride track = getSelectedAudioTrack();
        if (service == null || !service.isLocal() || track == null) {
            renderRoot(View.NO_ID);
            return;
        }
        String target = audioTargetLanguage();
        List<Route> routes = player.getAudioTranslationRoutes(service, "", target);
        if (player.startAudioTranslation(routes, target)) sheet.dismiss();
        else Notify.show(R.string.audio_translation_start_failed);
    }

    private void onAudioTargetLanguage() {
        List<Choice> choices = new ArrayList<>();
        String selected = audioTargetLanguage();
        for (String code : AudioTranslationService.TARGET_LANGUAGES) {
            choices.add(new Choice(languageName(code), () -> setAudioTargetLanguage(code), View.NO_ID, code.equals(selected)));
        }
        open(new Page(R.string.content_translation_language, choices));
    }

    private String audioTargetLanguage() {
        String current = player.getAudioTranslationTargetLanguage();
        return current == null ? AudioTranslationSetting.getTargetLanguage() : current;
    }

    private void setAudioTargetLanguage(String language) {
        if (!isCurrentPlayback()) return;
        if (player.isAudioSubtitleTranslationEnabled() && !player.setAudioTranslationTargetLanguage(language)) {
            Notify.show(R.string.audio_translation_language_failed);
            return;
        }
        AudioTranslationSetting.putTargetLanguage(language);
        goBack();
    }

    private String languageName(String code) {
        return switch (code) {
            case "zh-TW" -> activity.getString(R.string.content_translation_traditional_chinese);
            case "zh-CN" -> activity.getString(R.string.content_translation_simplified_chinese);
            default -> Locale.forLanguageTag(code).getDisplayName(activity.getResources().getConfiguration().getLocales().get(0));
        };
    }

    @Nullable
    private TrackSelectionOverride getSelectedAudioTrack() {
        return isCurrentPlayback() ? TrackSelectionUtil.getFirstSelectedTrack(player.getCurrentTracks(), C.TRACK_TYPE_AUDIO) : null;
    }

    private boolean isCurrentPlayback() {
        return activity.getPlaybackPlayer() == player && !player.isReleased() && player.getPlaybackAttempt() == playbackAttempt && Objects.equals(player.getPlaybackId(), playbackId);
    }

    private void open(Page page) {
        if (sheet == null) {
            show(page);
        } else {
            history.push(step);
            render(new Step(page, DEFAULT_FOCUS));
        }
    }

    private void show(Page page) {
        FragmentManager manager = activity.getSupportFragmentManager();
        if (manager.isStateSaved() || manager.findFragmentByTag(TAG) != null) return;
        step = new Step(page, DEFAULT_FOCUS);
        sheet = PlaybackDialog.usesSideSheet(activity) ? new SideSheet(this) : new BottomSheet(this);
        sheet.showNow(manager, TAG);
    }

    private void bind(DialogFragment fragment) {
        binding = DialogSubtitleTranslationBinding.bind(fragment.requireView());
        fragment.getViewLifecycleOwner().getLifecycle().addObserver(new DefaultLifecycleObserver() {
            @Override
            public void onDestroy(@NonNull LifecycleOwner owner) {
                binding.getRoot().removeCallbacks(updateStatus);
            }
        });
        stop = PlaybackDialog.addActionRow(binding.statusAction, activity.getText(R.string.translation_stop), this::onStopTranslation);
        stop.setId(R.id.stop);
        if (fragment.requireDialog() instanceof ComponentDialog dialog) dialog.getOnBackPressedDispatcher().addCallback(fragment.getViewLifecycleOwner(), backCallback);
        render(step);
        binding.getRoot().postDelayed(updateStatus, STATUS_UPDATE_MS);
        activity.getPlaybackPlayerState().observe(fragment.getViewLifecycleOwner(), current -> {
            if (current != player) fragment.dismiss();
        });
    }

    private void onStopTranslation(View view) {
        if (isCurrentPlayback()) player.stopAudioSubtitleTranslationAndForgetLive();
        if (sheet != null) sheet.dismiss();
    }

    private void goBack() {
        if (history.isEmpty()) {
            sheet.dismiss();
            return;
        }
        Step previous = history.pop();
        if (history.isEmpty()) renderRoot(previous.actionId());
        else render(previous);
    }

    private void renderRoot(@IdRes int actionId) {
        renderRoot(readPlaybackState(), actionId);
    }

    private void renderRoot(PlaybackState state, @IdRes int actionId) {
        playbackState = state;
        Page page = rootPage(state);
        render(new Step(page, page.positionOf(actionId)));
    }

    private void render(Step next) {
        step = next;
        Page page = next.page();
        binding.title.setText(page.title());
        backCallback.setEnabled(!history.isEmpty());
        binding.options.removeAllViews();
        List<Choice> choices = page.choices();
        for (int i = 0; i < choices.size(); i++) addOption(choices.get(i), i);
        boolean active = history.isEmpty() && playbackState.translating();
        if (active) addAudioOffset();
        binding.scroll.setVisibility(active || !choices.isEmpty() ? View.VISIBLE : View.GONE);
        binding.scroll.scrollTo(0, 0);
        updateTranslationStatus();
        if (Util.isLeanback()) focusOption(next.position());
    }

    private void addAudioOffset() {
        ViewSettingSliderBinding offset = ViewSettingSliderBinding.inflate(LayoutInflater.from(binding.options.getContext()), binding.options, true);
        offset.title.setText(R.string.audio_translation_offset);
        offset.slider.setContentDescription(offset.title.getText());
        long limit = SubtitleOffsetUtil.MAX_AUDIO_TRANSLATION_OFFSET_MS;
        offset.slider.setValueFrom(-limit);
        offset.slider.setValueTo(limit);
        offset.slider.setStepSize(AUDIO_OFFSET_STEP_MS);
        offset.slider.setLabelFormatter(this::formatAudioOffset);
        updateAudioOffset(offset);
        offset.slider.addOnChangeListener((slider, value, fromUser) -> {
            if (fromUser) setAudioOffset(offset, Math.round(value));
        });
        View reset = PlaybackDialog.addActionRow(binding.options, activity.getText(R.string.subtitle_offset_reset), view -> setAudioOffset(offset, 0));
        layoutAudioOffset(offset, reset);
    }

    private static void layoutAudioOffset(ViewSettingSliderBinding offset, View reset) {
        int start = reset.getPaddingStart();
        int end = reset.getPaddingEnd();
        View labels = (View) offset.title.getParent();
        labels.setPaddingRelative(start, labels.getPaddingTop(), end, labels.getPaddingBottom());

        int trackInset = offset.slider.getTrackSidePadding() - offset.slider.getTrackCornerSize();
        ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) offset.slider.getLayoutParams();
        margins.setMarginStart(start - trackInset);
        margins.setMarginEnd(end - trackInset);
        offset.slider.setLayoutParams(margins);

        if (Util.isLeanback()) spaceLeanbackAudioOffset(offset.getRoot(), reset);
    }

    private static void spaceLeanbackAudioOffset(View offset, View reset) {
        ViewGroup.MarginLayoutParams offsetMargins = (ViewGroup.MarginLayoutParams) offset.getLayoutParams();
        offsetMargins.topMargin = reset.getResources().getDimensionPixelSize(R.dimen.playback_dialog_spacing);
        offset.setLayoutParams(offsetMargins);
        ViewGroup.MarginLayoutParams resetMargins = (ViewGroup.MarginLayoutParams) reset.getLayoutParams();
        resetMargins.topMargin = 0;
        reset.setLayoutParams(resetMargins);
    }

    private void setAudioOffset(ViewSettingSliderBinding offset, long valueMs) {
        if (!isCurrentPlayback() || !player.isAudioSubtitleTranslationEnabled()) return;
        player.setAudioSubtitleOffsetMs(valueMs);
        updateAudioOffset(offset);
    }

    private void updateAudioOffset(ViewSettingSliderBinding offset) {
        long valueMs = player.getAudioSubtitleOffsetMs();
        SliderUtil.setValue(offset.slider, valueMs);
        offset.value.setText(formatAudioOffset(valueMs));
    }

    private String formatAudioOffset(float valueMs) {
        return String.format(Locale.getDefault(), "%+.3fs", valueMs / 1000.0f);
    }

    private void focusOption(int position) {
        View option = binding.options.getChildAt(position);
        if (option == null) option = binding.statusAction.getVisibility() == View.VISIBLE ? stop : binding.options.getChildAt(0);
        if (option != null) option.post(option::requestFocusFromTouch);
    }

    private void pollStatus() {
        if (!isCurrentPlayback()) {
            sheet.dismiss();
            return;
        }
        PlaybackState state = readPlaybackState();
        if (history.isEmpty()) {
            refreshRoot(state);
        } else if (!state.tracks().equals(playbackState.tracks())) {
            int action = history.getLast().actionId();
            history.clear();
            renderRoot(state, action);
        }
        binding.getRoot().postDelayed(updateStatus, STATUS_UPDATE_MS);
    }

    private void refreshRoot(PlaybackState state) {
        if (!state.equals(playbackState)) {
            View focused = binding.options.getFocusedChild();
            renderRoot(state, focused == null ? View.NO_ID : focused.getId());
        } else {
            updateTranslationStatus();
        }
    }

    private PlaybackState readPlaybackState() {
        boolean translating = player.isAudioSubtitleTranslationEnabled();
        AudioTranslationService service = player.getPreferredAudioTranslationService();
        boolean enabled = AudioTranslationSetting.getOption(AudioTranslationService.LOCAL).enabled();
        int help = translating ? 0 : localTranslationHelp(service, enabled);
        return new PlaybackState(translating, service, enabled, help, player.getCurrentTracks());
    }

    @StringRes
    private int localTranslationHelp(@Nullable AudioTranslationService service, boolean enabled) {
        if (!SherpaModelManager.isInstalled(AudioTranslationSetting.getSourceLanguagePack())) return R.string.audio_translation_local_model_missing;
        if (!enabled) return R.string.translation_local_speech_disabled;
        if (service != null) return 0;
        if (!player.isAudioSubtitleTranslationPending()) {
            int error = player.getAudioSubtitleTranslationError();
            if (error != 0) return error;
        }
        return R.string.audio_translation_pcm;
    }

    private void updateTranslationStatus() {
        boolean root = history.isEmpty();
        bindTranslationStatus(binding, stop, root ? translationStatus() : "", root && playbackState.translating());
    }

    static void bindTranslationStatus(DialogSubtitleTranslationBinding binding, View stop, String status, boolean active) {
        boolean restoreFocus = !active && stop.hasFocus();
        if (!TextUtils.equals(binding.description.getText(), status)) binding.description.setText(status);
        binding.description.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);
        updateStopAction(binding, active);
        View first = binding.options.getChildAt(0);
        if (first != null) {
            first.setNextFocusUpId(active ? R.id.stop : View.NO_ID);
            if (restoreFocus) first.requestFocus();
        }
    }

    private static void updateStopAction(DialogSubtitleTranslationBinding binding, boolean active) {
        int visibility = active ? View.VISIBLE : View.GONE;
        if (binding.statusAction.getVisibility() == visibility) return;
        binding.statusAction.setVisibility(visibility);
        View options = binding.options;
        int spacing = options.getResources().getDimensionPixelSize(R.dimen.playback_dialog_spacing);
        options.setPaddingRelative(options.getPaddingStart(), spacing, options.getPaddingEnd(), options.getPaddingBottom());
    }

    private String translationStatus() {
        if (playbackState.translating()) {
            return activity.getString(R.string.translation_active_source, activity.getString(R.string.translation_local_asr));
        }
        int help = step.page().help();
        return help == 0 ? "" : activity.getString(help);
    }

    private void addOption(Choice choice, int position) {
        View option = PlaybackDialog.addActionRow(binding.options, choice.label(), view -> selectOption(choice, position));
        if (choice.id() != View.NO_ID) option.setId(choice.id());
        if (choice.selected()) PlaybackDialog.markActionSelected(option);
    }

    private void selectOption(Choice choice, int position) {
        if (!isCurrentPlayback()) return;
        step = new Step(step.page(), position);
        choice.action().run();
    }

    private record Choice(String label, Runnable action, @IdRes int id, boolean selected) {

        private Choice(@IdRes int id, String label, Runnable action) {
            this(label, action, id, false);
        }
    }

    private record Page(@StringRes int title, List<Choice> choices, @StringRes int help) {

        private Page(@StringRes int title, List<Choice> choices) {
            this(title, choices, 0);
        }

        int positionOf(@IdRes int actionId) {
            if (actionId == View.NO_ID) return DEFAULT_FOCUS;
            for (int i = 0; i < choices.size(); i++) if (choices.get(i).id() == actionId) return i;
            return DEFAULT_FOCUS;
        }
    }

    private record Step(Page page, int position) {

        @IdRes int actionId() {
            return position == DEFAULT_FOCUS ? View.NO_ID : page.choices().get(position).id();
        }
    }

    private record PlaybackState(boolean translating, @Nullable AudioTranslationService service, boolean enabled, @StringRes int help, Tracks tracks) {
    }

    public static final class BottomSheet extends BaseBottomSheetDialog {

        private TrackTranslationDialog picker;

        public BottomSheet() {
        }

        private BottomSheet(TrackTranslationDialog picker) {
            this.picker = picker;
        }

        @Override
        protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
            return DialogSubtitleTranslationBinding.inflate(inflater, container, false);
        }

        @Override
        protected boolean limitsHeightToHalf() {
            return true;
        }

        @Override
        protected boolean fillsMaxHeight() {
            return false;
        }

        @Override
        protected void initView() {
            if (picker != null) picker.bind(this);
        }

        @Override
        public void onStart() {
            super.onStart();
            if (picker == null) dismiss();
        }
    }

    public static final class SideSheet extends BaseSideSheetDialog {

        private TrackTranslationDialog picker;

        public SideSheet() {
        }

        private SideSheet(TrackTranslationDialog picker) {
            this.picker = picker;
        }

        @Override
        protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
            return DialogSubtitleTranslationBinding.inflate(inflater, container, false);
        }

        @Override
        protected void initView() {
            if (picker != null) picker.bind(this);
        }

        @Override
        public void onStart() {
            super.onStart();
            if (picker == null) dismiss();
        }
    }
}
