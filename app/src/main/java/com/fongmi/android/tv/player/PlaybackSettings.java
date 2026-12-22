package com.fongmi.android.tv.player;

import androidx.annotation.Nullable;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.text.SubtitleOffsets;

import java.util.function.Consumer;

/**
 * App-side replacement for the private media3
 * {@code PlayerTransferState.PlaybackSettings}, which the public
 * {@code PlayerTransferState} does not contain.
 *
 * <p>Captures the user-visible playback settings that must survive an
 * engine replacement / restart (speed, repeat, shuffle, volume,
 * playWhenReady and subtitle offsets) through the public {@link Player}
 * interface only. Track selection is deliberately not captured here: it is
 * restored separately once the new engine reports its tracks, and stale
 * track-group overrides from the old engine would not apply cleanly.
 */
final class PlaybackSettings {

    private final PlaybackParameters playbackParameters;
    private final int repeatMode;
    private final boolean shuffleModeEnabled;
    private final float volume;
    private final boolean playWhenReady;
    @Nullable
    private final SubtitleOffsets subtitleOffsets;

    private PlaybackSettings(PlaybackParameters playbackParameters, int repeatMode, boolean shuffleModeEnabled, float volume, boolean playWhenReady, @Nullable SubtitleOffsets subtitleOffsets) {
        this.playbackParameters = playbackParameters;
        this.repeatMode = repeatMode;
        this.shuffleModeEnabled = shuffleModeEnabled;
        this.volume = volume;
        this.playWhenReady = playWhenReady;
        this.subtitleOffsets = subtitleOffsets;
    }

    static PlaybackSettings fromPlayer(@Nullable Player player, @Nullable SubtitleOffsets subtitleOffsets) {
        if (player == null) return new PlaybackSettings(PlaybackParameters.DEFAULT, Player.REPEAT_MODE_OFF, false, 1.0f, true, subtitleOffsets);
        return new PlaybackSettings(player.getPlaybackParameters(), player.getRepeatMode(), player.getShuffleModeEnabled(), player.getVolume(), player.getPlayWhenReady(), subtitleOffsets);
    }

    void applyTo(@Nullable Player player, @Nullable Consumer<SubtitleOffsets> subtitleOffsetsConsumer) {
        if (player == null) return;
        player.setPlaybackParameters(playbackParameters);
        player.setRepeatMode(repeatMode);
        player.setShuffleModeEnabled(shuffleModeEnabled);
        player.setVolume(volume);
        player.setPlayWhenReady(playWhenReady);
        if (subtitleOffsets != null && subtitleOffsetsConsumer != null) subtitleOffsetsConsumer.accept(subtitleOffsets);
    }
}
