package com.fongmi.android.tv.player.exo;

import androidx.media3.common.Format;
import androidx.media3.common.audio.AudioEffectParameters;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.effect.VideoAdjustmentController;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.ExoAudioEffectController;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;
import com.fongmi.android.tv.player.effect.audio.AudioEffectConfig;
import com.fongmi.android.tv.player.effect.video.VideoEffectProfile;
import com.fongmi.android.tv.setting.VideoSetting;

public final class ExoPlayerEffect implements PlayerEffect {

    private final ExoAudioEffectController audioEffectController;

    private boolean previewVideoEffect;
    private boolean previewAudioEffect;
    // Upstream 5.9.8 moved this into ExoAudioEffectController
    // (hasApplyError); the shim controller has no such state, so the
    // apply result is tracked here as in the 5.9.3 custom build.
    private boolean audioEffectFailed;
    private ExoPlayer player;
    private VideoAdjustmentController videoAdjustmentController;

    public ExoPlayerEffect() {
        this.audioEffectController = new ExoAudioEffectController(App.get());
    }

    public AudioProcessor getAudioProcessor() {
        return audioEffectController.getProcessor();
    }

    public void setPlayer(ExoPlayer player) {
        this.player = player;
        this.videoAdjustmentController = new VideoAdjustmentController(player::setVideoEffects);
    }

    public void release() {
        audioEffectController.release();
    }

    @Override
    public boolean supportsVideoEffect() {
        // Degraded: public ExoPlayer has no getVideoEffectsSupport, so
        // DRM/tunneling restrictions cannot be detected up front. Video
        // effects are always attempted via setVideoEffects; on content
        // where they cannot apply they simply have no visible effect
        // instead of reporting the DRM/tunneling error.
        return true;
    }

    @Override
    public int getVideoEffectError() {
        // Degraded: see supportsVideoEffect; no specific error is known.
        return 0;
    }

    @Override
    public void applyVideoEffect() {
        if (supportsVideoEffect()) videoAdjustmentController.setAdjustment(getVideoProfile().toAdjustment(), player.getPlayWhenReady());
        else videoAdjustmentController.clear();
    }

    @Override
    public void previewVideoEffect(boolean original) {
        if (previewVideoEffect == original) return;
        previewVideoEffect = original;
        applyVideoEffect();
    }

    @Override
    public boolean supportsAudioEffect() {
        // Degraded: public ExoPlayer has no getAudioProcessingSupport,
        // so passthrough/offload restrictions cannot be detected up
        // front; support is assumed until applying the effect fails.
        return !audioEffectFailed;
    }

    @Override
    public AudioEffectBands getAudioEffectBands() {
        return AudioEffectBands.STANDARD;
    }

    @Override
    public int getAudioEffectError() {
        // Degraded: see supportsAudioEffect; only an apply failure is
        // reported, the passthrough-specific error is unavailable.
        return audioEffectFailed ? R.string.error_audio_effect_apply : 0;
    }

    @Override
    public void applyAudioEffect() {
        // Degraded: see supportsAudioEffect; always attempt to apply.
        applyAudioConfig(getAudioChannelCount());
    }

    public void clearAudioEffect() {
        audioEffectController.release();
        audioEffectFailed = false;
    }

    @Override
    public void previewAudioEffect(boolean original) {
        if (previewAudioEffect == original) return;
        previewAudioEffect = original;
        applyAudioEffect();
    }

    @Override
    public boolean supportsSkipSilence() {
        // Degraded: public ExoPlayer has no isSkipSilenceSupported;
        // setSkipSilenceEnabled is public, so support is assumed (it may
        // still be a no-op for formats where silence skipping cannot run).
        return true;
    }

    @Override
    public void setSkipSilenceEnabled(boolean enabled) {
        player.setSkipSilenceEnabled(enabled);
    }

    private VideoEffectProfile getVideoProfile() {
        return previewVideoEffect ? VideoEffectProfile.off() : VideoSetting.getAppliedProfile();
    }

    private AudioEffectParameters getAudioConfig(int channelCount) {
        return previewAudioEffect ? AudioEffectParameters.DEFAULT : AudioEffectConfig.from(getAudioEffectBands(), channelCount);
    }

    private int getAudioChannelCount() {
        Format format = player.getAudioFormat();
        return format == null ? Format.NO_VALUE : format.channelCount;
    }

    private void applyAudioConfig(int channelCount) {
        if (channelCount == Format.NO_VALUE) return;
        AudioEffectParameters config = getAudioConfig(channelCount);
        audioEffectFailed = !audioEffectController.apply(player, config);
    }
}
