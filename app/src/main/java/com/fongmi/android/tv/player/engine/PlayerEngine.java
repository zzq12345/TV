package com.fongmi.android.tv.player.engine;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DecoderMode;
import androidx.media3.common.DiscMenuController;
import androidx.media3.common.DiscMenuState;
import androidx.media3.common.Format;
import androidx.media3.common.MediaChapter;
import androidx.media3.common.MediaEdition;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.text.SubtitleContent;
import androidx.media3.common.text.SubtitleOffsets;
import androidx.media3.common.text.SubtitleSelectionState;
import androidx.media3.common.util.Consumer;
import androidx.media3.common.util.NullableType;
import androidx.media3.exoplayer.text.SubtitleTrackInfo;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.player.audio.AudioSubtitleTranslation;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.google.gson.JsonObject;

import java.util.List;

public interface PlayerEngine {

    @Nullable
    default DiscMenuController getDiscMenuController() {
        return null;
    }

    // --- Private-Player-interface compatibility ---------------------------
    // The 5.9.3 app was written against a private media3 variant whose
    // Player interface carried disc-menu / chapter / edition / offset
    // members. Public media3 Player has none of them, so they live here
    // on the engine instead; PlayerManager delegates and call sites never
    // touch the private members. Defaults are the degraded behavior
    // (empty lists, no offsets) until an engine batch implements them.

    default DiscMenuState getDiscMenuState() {
        return DiscMenuState.EMPTY;
    }

    default List<MediaChapter> getCurrentMediaChapters() {
        return List.of();
    }

    default List<MediaEdition> getCurrentMediaEditions() {
        return List.of();
    }

    /** Seeks to the chapter start; false if the chapter has no time. */
    default boolean selectChapter(MediaChapter chapter) {
        if (chapter.timeUs == C.TIME_UNSET) return false;
        getPlayer().seekTo(chapter.timeUs / 1_000);
        return true;
    }

    default void selectEdition(MediaEdition edition) {
    }

    default boolean supportsTextOffset() {
        return false;
    }

    default long getTextOffsetMs() {
        return 0;
    }

    default void setTextOffsetMs(long offsetMs) {
    }

    default boolean supportsAudioOffset() {
        return false;
    }

    default long getAudioOffsetMs() {
        return 0;
    }

    default void setAudioOffsetMs(long offsetMs) {
    }

    /**
     * Callbacks that were Player.Listener methods in the private
     * variant. Engines that can produce them dispatch through here;
     * with the default no-op registration they simply never fire, and
     * the UI refreshes disc-menu/chapter/edition state on the next
     * ordinary player event instead.
     */
    interface Listener {

        default void onDiscMenuStateChanged(DiscMenuState state) {
        }

        default void onMediaChaptersChanged(List<MediaChapter> chapters) {
        }

        default void onMediaEditionsChanged(List<MediaEdition> editions) {
        }
    }

    default void addListener(Listener listener) {
    }

    default void removeListener(Listener listener) {
    }

    Type getType();

    default boolean needsRebuild() {
        return false;
    }

    default boolean canReuseForPreload() {
        return false;
    }

    Player getPlayer();

    @Nullable
    default JsonObject getPlaybackLog() {
        return null;
    }

    int getAudioChannelCount();

    default void setAudioOutputListener(@Nullable Runnable listener) {
    }

    @Nullable
    default AudioSubtitleTranslation getAudioSubtitleTranslation() {
        return null;
    }

    default int getAudioSubtitleTranslationError() {
        return R.string.audio_translation_pcm;
    }

    void release();

    default List<DecoderMode> getSupportedDecoderModes(@C.TrackType int trackType) {
        return List.of();
    }

    @Nullable
    default DecoderMode getDecoderMode(@C.TrackType int trackType) {
        return null;
    }

    default void setDecoderMode(@C.TrackType int trackType, DecoderMode mode) {
    }

    default void prepareForNewMedia() {
    }

    default PlayerEffect getEffect() {
        return PlayerEffect.NONE;
    }

    boolean setMediaItem(PlaySpec spec, long startPositionMs);

    default void start(PlaySpec spec, long startPositionMs) {
        if (!setMediaItem(spec, startPositionMs)) return;
        getPlayer().prepare();
        getPlayer().play();
    }

    default void setEnding(long endingMs) {
    }

    default boolean isEndingManaged() {
        return false;
    }

    default long getOriginalDurationMs() {
        return C.TIME_UNSET;
    }

    default boolean preload(PlaySpec spec, long startPositionMs, Runnable onError) {
        return false;
    }

    @Nullable
    default PlaySpec consumePreload(MediaItem mediaItem) {
        return null;
    }

    default boolean seekToNext() {
        return false;
    }

    default void clearPreload() {
    }

    default void onTrackRestoreRequested() {
    }

    default void bindPlayerView(PlayerView playerView) {
    }

    void stop();

    default void applySubtitleStyle() {
    }

    default void setSubtitleOutputVisibility(boolean primaryVisible, boolean secondaryVisible) {
    }

    default SubtitleSelectionState getSubtitleSelectionState() {
        return SubtitleSelectionState.EMPTY;
    }

    default SubtitleContent getSubtitleContent(TrackSelectionOverride selection) {
        return SubtitleContent.UNSUPPORTED;
    }

    default void setSubtitleContentEnabled(boolean enabled) {
    }

    default boolean canRetrySubtitleContent(Format format) {
        return false;
    }

    default void retrySubtitleContent(Format format) {
    }

    default boolean supportsSubtitleTranscript() {
        return false;
    }

    SubtitleOffsets getSubtitleOffsets();

    void setSubtitleOffsets(SubtitleOffsets offsets);

    boolean supportsSubtitleOffsets();

    void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection);

    void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection);

    @Nullable
    SubtitleTrackInfo getSubtitleTrackInfo(TrackSelectionOverride selection);

    SubtitleTrackInfo.LiveOutput getSubtitleLiveOutput(TrackSelectionOverride selection);

    Runnable observeSubtitleText(TrackSelectionOverride selection, Consumer<String> listener);

    Runnable observeBitmapSubtitleOutput(TrackSelectionOverride selection, Consumer<CueGroup> listener);

    @Nullable
    default Uri getExternalSubtitleUri(TrackSelectionOverride selection) {
        return null;
    }

    default boolean canAddTranslatedSubtitle() {
        return false;
    }

    boolean addTranslatedSubtitle(MediaItem.SubtitleConfiguration subtitle, Consumer<@NullableType TrackSelectionOverride> onCompleted);

    SubtitleAddition addSubtitle(Sub sub, Consumer<Boolean> onCompleted);

    enum SubtitleAddition {
        SUBMITTED,
        MEDIA_ITEM_CONFIGURATION,
        REJECTED
    }

    default void cancelPendingSubtitleSelection() {
    }

    String getErrorMessage(PlaybackException e);

    ErrorAction handleError(PlaybackException e);

    enum ErrorAction {
        RECOVERED,
        REFRESH,
        FATAL
    }

    enum Type {
        EXO,
        MPV
    }
}
