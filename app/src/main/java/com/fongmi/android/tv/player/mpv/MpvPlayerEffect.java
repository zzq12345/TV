package com.fongmi.android.tv.player.mpv;

import androidx.media3.mpvplayer.MpvPlayer;
import androidx.media3.mpvplayer.video.MpvVideoEqualizer;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;

/**
 * Degraded against the NewTV2 mpv AAR: it has no
 * MpvVideoEqualizer.fromSdrAdjustments (a custom video profile cannot
 * be constructed), no setAudioEffectParameters and no
 * setAudioFilterListener (audio EQ cannot be applied or confirmed).
 * Video/audio effect panels therefore report unsupported on mpv and
 * apply* only resets the equalizer to DEFAULT, which the old AAR does
 * support. Playback itself is unaffected. Upstream 5.9.8 renamed the
 * direct-output constant/string and moved audio-effect failure state
 * into the player (hasAudioEffectError); the old AAR has neither, so
 * the old constant is kept with the new string resource.
 */
public final class MpvPlayerEffect implements PlayerEffect {

    private final MpvPlayer player;

    public MpvPlayerEffect(MpvPlayer player) {
        this.player = player;
    }

    @Override
    public boolean supportsVideoEffect() {
        return false;
    }

    @Override
    public int getVideoEffectError() {
        return player.getVideoEffectsSupport() == MpvPlayer.VIDEO_EFFECTS_UNSUPPORTED_DIRECT_DOLBY_VISION_OUTPUT
                ? R.string.error_video_effect_mpv_direct_output
                : R.string.error_video_effect_unsupported;
    }

    @Override
    public boolean supportsVideoSharpness() {
        return false;
    }

    @Override
    public void applyVideoEffect() {
        player.setVideoEqualizer(MpvVideoEqualizer.DEFAULT);
    }

    @Override
    public void previewVideoEffect(boolean original) {
        applyVideoEffect();
    }

    @Override
    public boolean supportsAudioEffect() {
        return false;
    }

    @Override
    public AudioEffectBands getAudioEffectBands() {
        return AudioEffectBands.STANDARD;
    }

    @Override
    public int getAudioEffectError() {
        return player.getAudioEffectsSupport() == MpvPlayer.AUDIO_EFFECTS_UNSUPPORTED_PASSTHROUGH
                ? R.string.error_audio_effect_passthrough
                : R.string.error_audio_effect_unsupported;
    }

    @Override
    public void applyAudioEffect() {
        // Degraded: no setAudioEffectParameters on the old AAR.
    }

    public void clearAudioEffect() {
        // Degraded: nothing was ever applied, nothing to clear.
    }

    @Override
    public void previewAudioEffect(boolean original) {
        // Degraded: see applyAudioEffect.
    }
}
