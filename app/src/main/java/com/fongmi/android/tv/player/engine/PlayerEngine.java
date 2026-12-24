package com.fongmi.android.tv.player.engine;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DecoderMode;
import androidx.media3.common.DiscMenuController;
import androidx.media3.common.DiscMenuState;
import androidx.media3.common.DolbyVisionOutputPolicy;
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
import androidx.media3.common.text.SubtitleSelection.PrimaryResult;
import androidx.media3.common.text.SubtitleSelectionState;
import androidx.media3.common.util.Consumer;
import androidx.media3.exoplayer.text.SubtitleTrackInfo;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.audio.AudioSubtitleTranslation;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.google.common.util.concurrent.ListenableFuture;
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

    ListenableFuture<Void> setAudioPassThrough(boolean enabled);

    ListenableFuture<Boolean> setDolbyVisionOutputPolicy(@DolbyVisionOutputPolicy.Mode int policy);

    default void setAudioOutputListener(@Nullable Runnable listener) {
    }

    @Nullable
    default AudioSubtitleTranslation getAudioSubtitleTranslation() {
        return null;
    }

    default int getAudioSubtitleTranslationError() {
        return R.string.audio_translation_pcm;
    }

    /**
     * True when realtime audio translation cannot report a final PCM
     * status yet (the audio sink has not been configured with a PCM
     * format), as opposed to PCM capture being unavailable. Starting
     * translation is still allowed: the capture session waits for the
     * first PCM stream instead of failing up front.
     */
    default boolean isAudioSubtitleTranslationPending() {
        return false;
    }

    void release();

    default List<DecoderMode> getAvailableDecoderModes(@C.TrackType int trackType) {
        return List.of();
    }

    @Nullable
    default DecoderMode getDecoderMode(@C.TrackType int trackType) {
        return null;
    }

    default void setDecoderMode(@C.TrackType int trackType, DecoderMode mode) {
    }

    default List<String> getDecoderNames(@C.TrackType int trackType) {
        return List.of();
    }

    default void setPreferredDecoderName(@C.TrackType int trackType, String name) {
    }

    default boolean canRetryAfterDecoderNameChange(@Nullable PlaybackException error, @C.TrackType int trackType) {
        return false;
    }

    default boolean canRetryAfterDecoderChange(@Nullable PlaybackException error, @C.TrackType int trackType, DecoderMode mode) {
        return false;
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

    default void consumePreload(Player.PositionInfo previousPosition, Player.PositionInfo position, Runnable onPromoted, Consumer<PreloadTransition> onPrepared) {
    }

    record PreloadTransition(long previousPositionMs, long previousDurationMs) {
    }

    default boolean seekToNext() {
        return false;
    }

    default boolean updatePreloadedStartPosition(long positionMs) {
        return false;
    }

    default void updatePreloadedEnding(long endingMs) {
    }

    default void clearPreload() {
    }

    default void onTrackRestoreRequested() {
    }

    default void bindPlayerView(PlayerView playerView) {
    }

    void stop();

    default void stopForEpisodeTransition() {
        stop();
    }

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

    PrimaryResult setPrimarySubtitleSelection(TrackSelectionOverride selection);

    void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection);

    void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection);

    @Nullable
    SubtitleTrackInfo getSubtitleTrackInfo(TrackSelectionOverride selection);

    SubtitleTrackInfo.LiveOutput getSubtitleLiveOutput(TrackSelectionOverride selection);

    Runnable observeSubtitleText(TrackSelectionOverride selection, Consumer<String> listener);

    default long getCurrentSubtitleEndTimeUs(TrackSelectionOverride selection, String text) {
        return C.TIME_UNSET;
    }

    Runnable observeBitmapSubtitleOutput(TrackSelectionOverride selection, Consumer<CueGroup> listener);

    @Nullable
    default Uri getExternalSubtitleUri(TrackSelectionOverride selection) {
        return null;
    }

    // Degraded: upstream returns MediaSource.SideloadedSubtitleSupport
    // and delegates to a private SideloadedSubtitlePlayer interface.
    // Public media3 MediaSource has no such nested type (it cannot be
    // shimmed without replacing the public class), so the support enum
    // lives here -- same pattern as the 5.9.3 SubtitleAddition enum --
    // and engines override both methods. UNAVAILABLE is the safe
    // default: PlayerManager then reports the subtitle-add error
    // instead of attempting a dynamic addition the engine cannot do.
    enum SideloadedSubtitleSupport {
        UNAVAILABLE,
        MEDIA_ITEM_CONFIGURATION,
        DYNAMIC_ADDITION
    }

    default SideloadedSubtitleSupport getSubtitleAdditionSupport(boolean select) {
        return SideloadedSubtitleSupport.UNAVAILABLE;
    }

    // Callback type follows upstream (java.util.function.Consumer +
    // JSpecify, plain Java -- no private media3 API). The addition
    // itself stays degraded as described above: engines override
    // this instead of delegating to a private SideloadedSubtitlePlayer.
    default boolean addSubtitleTrack(MediaItem.SubtitleConfiguration subtitle, boolean select, java.util.function.Consumer<@org.jspecify.annotations.Nullable TrackSelectionOverride> onCompleted) {
        return false;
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
