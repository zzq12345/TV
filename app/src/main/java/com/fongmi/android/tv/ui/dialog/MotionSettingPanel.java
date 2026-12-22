package com.fongmi.android.tv.ui.dialog;

import android.text.TextUtils;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.decoder.ffmpeg.FfmpegMotionInterpolationController;
import androidx.media3.decoder.ffmpeg.FfmpegMotionInterpolationController.FormatSupport;
import androidx.media3.decoder.ffmpeg.FfmpegMotionInterpolationController.OutputState;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ViewMotionSettingBinding;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.utils.Task;
import com.google.android.material.chip.Chip;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;

import java.util.concurrent.CancellationException;

// Degraded: the NewTV2 MpvPlayer has no motion-interpolation API
// (no listener, fps getter/setter, pending or effective-fps
// queries), so mpv frame interpolation is unsupported and this
// panel is hidden on the mpv engine. The Exo ffmpeg interpolation
// path below is unchanged.
final class MotionSettingPanel {

    private final ViewMotionSettingBinding binding;
    private final Chip[] options;
    @Nullable
    private final FfmpegMotionInterpolationController exo;
    private final Runnable motionListener = this::updateMotion;
    @Nullable private Integer pendingFps;
    private boolean released;

    MotionSettingPanel(ViewMotionSettingBinding binding, @Nullable Player eventSource, @Nullable FfmpegMotionInterpolationController exo) {
        this.binding = binding;
        this.options = new Chip[]{binding.motionOff, binding.motion60, binding.motion120};
        // eventSource only identified the mpv player; see class note.
        this.exo = exo;
    }

    void bind() {
        boolean available = hasController();
        binding.getRoot().setVisibility(available ? View.VISIBLE : View.GONE);
        if (!available) return;
        bindOptions();
        exo.addListener(motionListener);
        updateMotion();
    }

    private void bindOptions() {
        String[] labels = ResUtil.getStringArray(R.array.select_motion);
        for (int i = 0; i < options.length; i++) {
            int index = i;
            options[i].setText(labels[i]);
            options[i].setOnClickListener(view -> applyMotion(index));
        }
    }

    void release() {
        released = true;
        for (Chip option : options) option.setOnClickListener(null);
        if (exo != null) exo.removeListener(motionListener);
    }

    private void applyMotion(int index) {
        int fps = OutputSetting.getMotionFps(index);
        if (!canChangeMotion(fps) || fps == getTargetFps()) {
            updateMotion();
            return;
        }
        pendingFps = fps;
        updateMotion();
        ListenableFuture<Void> update = exo.setTargetFps(fps);
        Futures.addCallback(update, Task.callback(result -> onApplied(index), this::onFailed), MoreExecutors.directExecutor());
    }

    private void onApplied(int index) {
        pendingFps = null;
        OutputSetting.putMotion(index);
        updateMotion();
    }

    private void onFailed(Throwable error) {
        pendingFps = null;
        if (!(error instanceof CancellationException)) Notify.show(Notify.getError(R.string.player_motion_failed, error));
        updateMotion();
    }

    void updateMotion() {
        if (released || !hasController()) return;
        if (isUpdatePending()) {
            if (pendingFps != null) checkOption(getOptionIndex(pendingFps));
            else if (binding.motionGroup.getCheckedChipId() == View.NO_ID) checkOption(getOptionIndex(getTargetFps()));
            for (Chip option : options) option.setClickable(false);
            return;
        }
        updateExoMotion();
    }

    private void updateExoMotion() {
        FormatSupport support = exo.getFormatSupport();
        OutputState output = exo.getOutputState();
        int fps = exo.getTargetFps();
        int index = getOptionIndex(fps);
        checkOption(index);
        for (int i = 0; i < options.length; i++) {
            // Upstream 5.9.8: exo.canSetTargetFps(fps); the shim controller
            // has no such method, canSetExoTarget is the equivalent check.
            boolean enabled = canSetExoTarget(OutputSetting.getMotionFps(i), support);
            if (support != FormatSupport.UNKNOWN) options[i].setEnabled(enabled);
            options[i].setClickable(enabled);
        }
        if (support != FormatSupport.SUPPORTED || output == OutputState.SWITCHING || output == OutputState.INACTIVE) updateStatus("");
        else updateStatus(index < 0 ? formatRate(fps) : "");
    }

    private void checkOption(int index) {
        int checkedId = index < 0 ? View.NO_ID : options[index].getId();
        if (binding.motionGroup.getCheckedChipId() == checkedId) return;
        if (checkedId == View.NO_ID) binding.motionGroup.clearCheck();
        else binding.motionGroup.check(checkedId);
    }

    private int getOptionIndex(int fps) {
        for (int i = 0; i < options.length; i++) if (OutputSetting.getMotionFps(i) == fps) return i;
        return -1;
    }

    private boolean hasController() {
        return exo != null;
    }

    private boolean canChangeMotion(int fps) {
        if (released || isUpdatePending()) return false;
        return exo != null && canSetExoTarget(fps, exo.getFormatSupport());
    }

    private boolean canSetExoTarget(int fps, FormatSupport support) {
        return support == FormatSupport.SUPPORTED || (fps == 0 && exo.getTargetFps() > 0 && exo.isSupported());
    }

    private boolean isUpdatePending() {
        return pendingFps != null || (exo != null && exo.isUpdatePending());
    }

    private int getTargetFps() {
        return exo.getTargetFps();
    }

    private String formatRate(int fps) {
        return ResUtil.getString(R.string.player_motion_fps, fps);
    }

    private void updateStatus(String text) {
        if (!TextUtils.equals(binding.motionStatus.getText(), text)) binding.motionStatus.setText(text);
        binding.motionStatus.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }
}
