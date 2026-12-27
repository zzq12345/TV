package com.fongmi.android.tv.player.exo;

import android.net.Uri;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.DecoderMode;
import androidx.media3.common.DiscMenuController;
import androidx.media3.common.DolbyVisionOutputPolicy;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.PriorityTaskManager;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.audio.BufferedPlaybackPcmCapture;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.text.SubtitleContent;
import androidx.media3.common.text.SubtitleOffsets;
import androidx.media3.common.text.SubtitleSelection.PrimaryResult;
import androidx.media3.common.text.SubtitleSelectionState;
import androidx.media3.common.util.Consumer;
import androidx.media3.decoder.ffmpeg.FfmpegMotionInterpolationController;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.ActivePlaybackResources;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.audio.CapturingAudioProcessor;
import androidx.media3.exoplayer.iso.IsoDiscPreparation;
import androidx.media3.exoplayer.iso.IsoNavigationPlayerController;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.preload.NextMediaItemPreload;
import androidx.media3.exoplayer.text.SubtitleTrackInfo;
import androidx.media3.exoplayer.util.EventLogger;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.audio.AudioSubtitleTranslation;
import com.fongmi.android.tv.player.audio.RealtimeAudioTranslation;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.extractor.SabrSource;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.server.LogSession;
import com.fongmi.android.tv.setting.OutputSetting;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import okhttp3.WebSocket;

public class ExoPlayerEngine implements PlayerEngine, AnalyticsListener {

    private final ExoErrorMessageProvider provider;
    private final ExoSubtitleController subtitles;
    private final ExoPlayerSession session;
    private final ExoPlayerEffect effect;
    private final ExoDiskPreload preload;
    private final ExoPlayer player;
    private final AudioSubtitleTranslation audioTranslation;
    private final CapturingAudioProcessor translationTap;
    private final IsoNavigationPlayerController navigation;
    private final ActivePlaybackResources playbackResources = new ActivePlaybackResources(this::onAudioOutputChanged);
    private final Runnable updateLog = this::updateEventLogger;
    private final Runnable logListener = () -> App.post(updateLog);
    @Nullable private Runnable audioOutputListener;
    private EventLogger eventLogger;
    // Degraded subtitle offsets are kept app-side (see
    // setSubtitleOffsets); preload/end-trim state lives in
    // NextMediaItemPreload, not in engine fields.
    private SubtitleOffsets subtitleOffsets = SubtitleOffsets.ZERO;

    public ExoPlayerEngine(Player.Listener listener) {
        this(listener, RealtimeAudioTranslation::openSocket);
    }

    ExoPlayerEngine(Player.Listener listener, WebSocket.Factory translationSocket) {
        this.effect = new ExoPlayerEffect();
        PriorityTaskManager priorityTaskManager = new PriorityTaskManager();
        this.preload = new ExoDiskPreload(priorityTaskManager);
        this.provider = new ExoErrorMessageProvider();
        this.translationTap = new CapturingAudioProcessor(effect.getAudioProcessor());
        this.session = new ExoPlayerSession(translationTap, priorityTaskManager);
        this.player = session.player();
        this.translationTap.bindToPlayer(player);
        this.audioTranslation = new AudioSubtitleTranslation(player, new BufferedPlaybackPcmCapture(translationTap), translationSocket, this::getAudioTranslationOutputError);
        this.navigation = new IsoNavigationPlayerController(player);
        this.subtitles = new ExoSubtitleController(session, navigation.getPlayer());
        this.navigation.getPlayer().addListener(listener);
        this.player.addAnalyticsListener(this);
        this.player.addAnalyticsListener(playbackResources);
        this.effect.setPlayer(player);
        LogSession.get().addListener(logListener);
        updateEventLogger();
        // Overlap first-start disk/SSL setup with the detail and
        // playerContent waits instead of paying it serially inside
        // the first createMediaSource on the main thread.
        ExoMediaSourceFactory.warmUpAsync();
    }

    private void updateEventLogger() {
        boolean enabled = LogSession.get().isRunning();
        if (enabled && eventLogger == null) {
            eventLogger = new EventLogger("EventLogger-" + Integer.toHexString(System.identityHashCode(navigation.getPlayer())));
            player.addAnalyticsListener(eventLogger);
        } else if (!enabled && eventLogger != null) {
            player.removeAnalyticsListener(eventLogger);
            eventLogger = null;
        }
    }

    private void onAudioOutputChanged() {
        effect.applyAudioEffect();
        audioTranslation.onOutputChanged();
        if (audioOutputListener != null) audioOutputListener.run();
    }

    @Override
    public void setAudioOutputListener(@Nullable Runnable listener) {
        audioOutputListener = listener;
    }

    @Override
    public void onAudioSinkError(@NonNull EventTime eventTime, @NonNull Exception error) {
        if (eventLogger == null) return;
        String message = String.valueOf(error.getMessage());
        int end = message.offsetByCodePoints(0, Math.min(1024, message.codePointCount(0, message.length())));
        AudioAttributes attributes = player.getAudioAttributes();
        Log.e("TV-Playback", "player=" + Integer.toHexString(System.identityHashCode(navigation.getPlayer())) + " event=audioSinkError"
                + " elapsedRealtimeMs=" + eventTime.realtimeMs + " positionMs=" + eventTime.currentPlaybackPositionMs
                + " playerAudioSessionId=" + player.getAudioSessionId() + " tunnelingSettingEnabled=" + OutputSetting.isTunnelingEnabled()
                + " playerAudioUsage=" + attributes.usage + " playerAudioFlags=" + attributes.flags
                + " error=" + message.substring(0, end) + (end < message.length() ? " [truncated]" : ""));
    }

    @Override
    public void onTracksChanged(@NonNull EventTime eventTime, @NonNull Tracks tracks) {
        effect.applyVideoEffect();
    }

    @Override
    public Type getType() {
        return Type.EXO;
    }

    @Override
    public boolean needsRebuild() {
        return session.hasSettingsChanged();
    }

    @Override
    public boolean canReuseForPreload() {
        return !session.hasPlaybackSettingsChanged();
    }

    @Override
    public ListenableFuture<Boolean> setDolbyVisionOutputPolicy(@DolbyVisionOutputPolicy.Mode int policy) {
        session.setDolbyVisionOutputPolicy(policy);
        return Futures.immediateFuture(false);
    }

    @Override
    public ListenableFuture<Void> setAudioPassThrough(boolean enabled) {
        session.setAudioPassThrough(enabled);
        return Futures.immediateVoidFuture();
    }

    public void updatePreloadAudioPreference() {
        session.updatePreloadAudioPreference();
    }

    public void setTunnelingEnabled(boolean enabled) {
        session.setTunnelingEnabled(enabled);
    }

    /**
     * Auto tunneling for a confidently interlaced live channel
     * (hardware deinterlace). Playback-scoped: does not persist
     * the user's manual tunneling preference.
     */
    public void setAutoTunneling(boolean enabled) {
        session.setAutoTunneling(enabled);
    }

    public boolean isAutoTunneling() {
        return session.isAutoTunneling();
    }

    public boolean canRetryAfterTunnelingChange(@Nullable PlaybackException error, boolean enabled) {
        // Degraded: DecoderManager shim has no
        // canRetryAfterTunnelingChange; a decoder-class error is the
        // case a tunneling change can plausibly fix, so retry then.
        return isDecoderError(error);
    }

    private static boolean isDecoderError(@Nullable PlaybackException error) {
        if (error == null) return false;
        return switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> true;
            default -> false;
        };
    }

    @Override
    public Player getPlayer() {
        return navigation.getPlayer();
    }

    public ExoPlayer getExoPlayer() {
        return player;
    }

    @Override
    public int getAudioSubtitleTranslationError() {
        int error = getAudioTranslationOutputError();
        return error == AudioSubtitleTranslation.OUTPUT_PENDING ? R.string.audio_translation_pcm : error;
    }

    private int getAudioTranslationOutputError() {
        return AudioSubtitleTranslation.getOutputError(translationTap.getStatus());
    }

    @Override
    public boolean isAudioSubtitleTranslationPending() {
        // Shim degradation: CapturingAudioProcessor only learns the
        // PCM format in configure(), so before the first audio buffer
        // (buffering, paused at start, right after a channel change)
        // its status is PENDING. That must not block starting speech
        // translation the way passthrough/tunneling do.
        return translationTap.getStatus() == androidx.media3.common.audio.PlaybackPcmCapture.Status.PENDING;
    }

    @Override
    public AudioSubtitleTranslation getAudioSubtitleTranslation() {
        return audioTranslation;
    }

    public FfmpegMotionInterpolationController getMotionInterpolationController() {
        return session.motionController();
    }

    @Override
    public JsonObject getPlaybackLog() {
        return ExoPlaybackLog.snapshot(playbackResources);
    }

    @Override
    public DiscMenuController getDiscMenuController() {
        return navigation;
    }

    @Override
    public int getAudioChannelCount() {
        Format format = player.getAudioFormat();
        return format == null ? Format.NO_VALUE : format.channelCount;
    }

    @Override
    public PlayerEffect getEffect() {
        return effect;
    }

    @Override
    public void release() {
        audioTranslation.stop();
        LogSession.get().removeListener(logListener);
        App.removeCallbacks(updateLog);
        if (eventLogger != null) {
            Log.i("TV-Playback", "player=" + Integer.toHexString(System.identityHashCode(navigation.getPlayer())) + " event=engineRelease");
            player.removeAnalyticsListener(eventLogger);
            eventLogger = null;
        }
        subtitles.release();
        player.removeAnalyticsListener(this);
        player.removeAnalyticsListener(playbackResources);
        playbackResources.clear();
        preload.release();
        effect.release();
        navigation.close();
        session.release();
    }

    @Override
    public List<DecoderMode> getAvailableDecoderModes(@C.TrackType int trackType) {
        // Degraded: upstream DecoderManager.getAvailableDecoderModes
        // (context, trackType) is a private-variant API and the shim
        // has no equivalent; audio/video keep offering every mode
        // (5.9.3 custom behaviour), other track types none. Note
        // FFMPEG remains listed even though this build has no ffmpeg
        // extension renderer (see ExoUtil) -- selecting it stays on
        // MediaCodec, as before.
        return getDecoderMode(trackType) == null ? List.of() : List.of(DecoderMode.values());
    }

    @Override
    @Nullable
    public DecoderMode getDecoderMode(@C.TrackType int trackType) {
        androidx.media3.exoplayer.DecoderMode mode = session.decoderManager().getMode(trackType);
        return mode == null ? null : mode.toCommonDecoderMode();
    }

    @Override
    public void setDecoderMode(@C.TrackType int trackType, DecoderMode mode) {
        // Choosing a mode supersedes any preferred decoder name
        // (PlayerSetting.putDecoderMode drops the saved name too).
        session.setPreferredDecoderName(trackType, "");
        androidx.media3.exoplayer.DecoderMode exoMode = androidx.media3.exoplayer.DecoderMode.fromCommonDecoderMode(mode);
        if (trackType == C.TRACK_TYPE_AUDIO) session.decoderManager().selectAudioDecoder(exoMode);
        else if (trackType == C.TRACK_TYPE_VIDEO) session.decoderManager().selectVideoDecoder(exoMode);
    }

    @Override
    public List<String> getDecoderNames(@C.TrackType int trackType) {
        // Degraded: upstream DecoderManager.getDecoderNames(context,
        // trackType) is private-variant only. Public equivalent:
        // MediaCodecSelector.DEFAULT for the currently selected
        // track's mime type, i.e. names actually compatible with
        // what is playing. With no selected track of this type the
        // compatible set is unknown, so the list is empty (the
        // setting panel refreshes on track changes) instead of
        // listing every system decoder, most of which could not
        // decode the stream. Secure/tunneling-only variants are not
        // listed; see ExoUtil for how a chosen name is applied.
        Format format = trackType == C.TRACK_TYPE_AUDIO ? player.getAudioFormat()
                : trackType == C.TRACK_TYPE_VIDEO ? player.getVideoFormat() : null;
        if (format == null || format.sampleMimeType == null) return List.of();
        try {
            List<String> names = new ArrayList<>();
            for (MediaCodecInfo info : MediaCodecSelector.DEFAULT.getDecoderInfos(format.sampleMimeType, false, false)) {
                if (!names.contains(info.name)) names.add(info.name);
            }
            return names;
        } catch (MediaCodecUtil.DecoderQueryException e) {
            return List.of();
        }
    }

    @Override
    public void setPreferredDecoderName(@C.TrackType int trackType, String name) {
        // Stored on the session and applied by the renderers
        // factory's MediaCodecSelector (ExoUtil), which moves the
        // named codec to the front of the compatible list. A named
        // decoder implies AUTO mode (PlayerSetting stores it that
        // way); resetting the mode here keeps the HARDWARE/SOFTWARE
        // filter from excluding the chosen codec. Degraded vs
        // upstream: public media3 cannot force a running renderer
        // to recreate its codec, so the name takes effect on the
        // next renderer (re)creation / re-prepare, not guaranteed
        // mid-stream.
        session.setPreferredDecoderName(trackType, name);
        if (!name.isEmpty()) {
            if (trackType == C.TRACK_TYPE_AUDIO) session.decoderManager().selectAudioDecoder(androidx.media3.exoplayer.DecoderMode.AUTO);
            else if (trackType == C.TRACK_TYPE_VIDEO) session.decoderManager().selectVideoDecoder(androidx.media3.exoplayer.DecoderMode.AUTO);
        }
    }

    @Override
    public boolean canRetryAfterDecoderNameChange(@Nullable PlaybackException error, @C.TrackType int trackType) {
        // Degraded: no DecoderManager.canRetryAfterDecoderNameChange
        // on the shim; same decoder-error test as a mode change.
        return isDecoderError(error);
    }

    @Override
    public boolean canRetryAfterDecoderChange(@Nullable PlaybackException error, @C.TrackType int trackType, DecoderMode mode) {
        // Degraded: see canRetryAfterTunnelingChange.
        return isDecoderError(error);
    }

    @Override
    public void prepareForNewMedia() {
        subtitles.prepareForNewMedia();
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        runtimeCheckRetries = 0;
        lastSpec = spec;
        containerRetries = 0;
        recoveryAttempts = 0;
        session.setFastFailLive(spec.isFastFailLive());
        session.setFastRetryVod(spec.isFastRetryVod());
        cancelPendingSubtitleSelection();
        MediaItem item = MediaItemFactory.from(spec);
        MediaSource source = navigation.prepareMediaSource(App.get(),
                session.createMediaSource(item), ExoMediaSourceFactory.createDataSourceFactory(spec.getHeaders(), spec.getAuth()));
        if (source == null) return false;
        effect.clearAudioEffect();
        session.nextPreload().setPlaybackSource(source, startPositionMs, spec.getEnding(), !IsoDiscPreparation.isIso(item));
        // Plain live never disk-preloads: the downloader would open
        // a second connection to the same live URL in parallel with
        // playback (spending single-connection/token gateways and
        // competing for bandwidth at zap time), and a progressive
        // TS/FLV live stream has no end for it to reach -- it would
        // download alongside the picture indefinitely. VOD preload
        // is unchanged; MPD/DRM/SABR live keep the old behaviour
        // (isFastFailLive excludes them).
        if (spec.isFastFailLive()) preload.stop();
        else preload.start(player, item);
        return true;
    }

    @Nullable
    @Override
    public SubtitleTrackInfo getSubtitleTrackInfo(TrackSelectionOverride selection) {
        return session.libassSubtitleController().getSubtitleTrackInfo(selection, session.subtitleTranscriptSession());
    }

    @Override
    public SubtitleTrackInfo.LiveOutput getSubtitleLiveOutput(TrackSelectionOverride selection) {
        return session.libassSubtitleController().getSubtitleLiveOutput(selection, session.subtitleTranscriptSession());
    }

    @Override
    public Runnable observeSubtitleText(TrackSelectionOverride selection, Consumer<String> listener) {
        return session.libassSubtitleController().observeSubtitleText(selection, session.subtitleTranscriptSession(), listener);
    }

    @Override
    public long getCurrentSubtitleEndTimeUs(TrackSelectionOverride selection, String text) {
        // Degraded: LibassSubtitleController shim has no
        // getCurrentSubtitleEndTimeUs (new upstream); the end time of
        // the current cue is unknown, callers fall back to their
        // default display duration.
        return C.TIME_UNSET;
    }

    @Override
    public Runnable observeBitmapSubtitleOutput(TrackSelectionOverride selection, Consumer<CueGroup> listener) {
        return session.libassSubtitleController().observeBitmapSubtitleOutput(selection, listener);
    }

    @Nullable
    @Override
    public Uri getExternalSubtitleUri(TrackSelectionOverride selection) {
        // Degraded: SubtitleTranscriptSession shim has no
        // getExternalSubtitleUri(selection); resolve via the format.
        if (selection.trackIndices.isEmpty()) return null;
        Format format = selection.mediaTrackGroup.getFormat(selection.trackIndices.get(0));
        MediaItem.SubtitleConfiguration source = session.subtitleTranscriptSession().getExternalSubtitle(format);
        return source == null ? null : source.uri;
    }

    @Override
    public SideloadedSubtitleSupport getSubtitleAdditionSupport(boolean select) {
        // Degraded: public ExoPlayer has no sideloaded-subtitle
        // addition (upstream now delegates to the navigation
        // controller / private SideloadedSubtitlePlayer, neither of
        // which exists on the public-media3 shim; the support enum
        // lives on PlayerEngine). Only the callback type follows
        // upstream (java.util.function.Consumer + JSpecify). Manual subtitles (select=true) take
        // the MEDIA_ITEM_CONFIGURATION path -- PlayerManager stores
        // the subtitle on the spec and restarts playback with it in
        // subtitleConfigurations. Translated subtitles (select=false)
        // report DYNAMIC_ADDITION and are added by the MediaItem
        // rebuild in addSubtitleTrack below, gated by the same state
        // checks the 5.9.3 custom build used.
        int state = player.getPlaybackState();
        if (navigation.isStarted() || (state != Player.STATE_READY && state != Player.STATE_BUFFERING)) {
            return SideloadedSubtitleSupport.UNAVAILABLE;
        }
        if (select) return SideloadedSubtitleSupport.MEDIA_ITEM_CONFIGURATION;
        return player.isCurrentMediaItemSeekable() && !player.isCurrentMediaItemLive()
                ? SideloadedSubtitleSupport.DYNAMIC_ADDITION
                : SideloadedSubtitleSupport.UNAVAILABLE;
    }

    @Override
    public boolean addSubtitleTrack(MediaItem.SubtitleConfiguration subtitle, boolean select, java.util.function.Consumer<@org.jspecify.annotations.Nullable TrackSelectionOverride> onCompleted) {
        // Degraded: see getSubtitleAdditionSupport. The subtitle is
        // added by rebuilding the current MediaItem with it appended
        // to subtitleConfigurations and resuming at the current
        // position. This re-prepares playback (brief rebuffer;
        // ending-trim/preload wrapping of the previous MediaSource is
        // lost) instead of adding a track seamlessly. When select is
        // true the new track is also made the primary selection.
        MediaItem current = player.getCurrentMediaItem();
        if (current == null || current.localConfiguration == null || navigation.isStarted()) return false;
        List<MediaItem.SubtitleConfiguration> subtitles = new ArrayList<>();
        for (MediaItem.SubtitleConfiguration existing : current.localConfiguration.subtitleConfigurations) {
            if (!Objects.equals(existing.id, subtitle.id)) subtitles.add(existing);
        }
        subtitles.add(subtitle);
        long positionMs = Math.max(0, player.getCurrentPosition());
        Player.Listener[] listener = new Player.Listener[1];
        boolean[] completed = {false};
        java.util.function.Consumer<@org.jspecify.annotations.Nullable TrackSelectionOverride> completeOnce = selection -> {
            if (completed[0]) return;
            completed[0] = true;
            player.removeListener(listener[0]);
            if (select && selection != null) {
                player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                        .setOverrideForType(selection).build());
            }
            onCompleted.accept(selection);
        };
        listener[0] = new Player.Listener() {
            @Override
            public void onTracksChanged(@NonNull Tracks tracks) {
                TrackSelectionOverride selection = findSubtitleSelection(tracks, subtitle);
                if (selection == null) return;
                completeOnce.accept(selection);
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                completeOnce.accept(null);
            }
        };
        player.addListener(listener[0]);
        // If the rebuilt item never surfaces the subtitle track (load
        // failure without a player error), fail the publication instead
        // of leaving it pending forever.
        new Handler(player.getApplicationLooper()).postDelayed(() -> completeOnce.accept(null), 15_000);
        player.setMediaItem(current.buildUpon().setSubtitleConfigurations(subtitles).build(), positionMs);
        player.prepare();
        return true;
    }

    @Nullable
    private static TrackSelectionOverride findSubtitleSelection(Tracks tracks, MediaItem.SubtitleConfiguration subtitle) {
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < group.length; i++) {
                Format format = group.getTrackFormat(i);
                if (subtitle.id != null && subtitle.id.equals(format.id)) {
                    return new TrackSelectionOverride(group.getMediaTrackGroup(), i);
                }
            }
        }
        return null;
    }

    @Override
    public void setEnding(long endingMs) {
        session.nextPreload().setEndTrimDurationMs(endingMs);
        session.nextPreload().setCurrentEndTrimDurationMs(endingMs);
    }

    @Override
    public boolean isEndingManaged() {
        return session.nextPreload().isCurrentEndTrimActive();
    }

    @Override
    public long getOriginalDurationMs() {
        return session.nextPreload().getCurrentOriginalDurationMs();
    }

    @Override
    public boolean preload(PlaySpec spec, long startPositionMs, Runnable onError) {
        MediaItem item = MediaItemFactory.from(spec);
        // Degraded: IsoNavigationPlayerController shim has no
        // canPreload(item); the 5.9.3 guards are applied directly.
        if (!canPreload(item)) return false;
        session.preload(item, startPositionMs, spec.getEnding(), () -> canPreload(item), onError);
        return true;
    }

    private boolean canPreload(MediaItem item) {
        return !navigation.isStarted() && player.getMediaItemCount() > 0
                && player.getPlaybackState() != Player.STATE_IDLE
                && !player.isCurrentMediaItemLive() && !IsoDiscPreparation.isIso(item);
    }

    @Override
    public boolean seekToNext() {
        return session.nextPreload().seekToNext();
    }

    @Override
    public boolean updatePreloadedStartPosition(long positionMs) {
        return session.nextPreload().setDefaultPositionMs(positionMs);
    }

    @Override
    public void consumePreload(Player.PositionInfo previousPosition, Player.PositionInfo position, Runnable onPromoted, Consumer<PreloadTransition> onPrepared) {
        NextMediaItemPreload.Transition transition = session.nextPreload().consume(previousPosition, position);
        if (transition == null) return;
        try {
            onPromoted.run();
            prepareForNewMedia();
            effect.applyAudioEffect();
            preload.start(player, transition.mediaItem);
            onPrepared.accept(new PreloadTransition(transition.previousPositionMs, transition.previousDurationMs));
        } finally {
            transition.removePreviousMediaItem();
        }
    }

    @Override
    public void clearPreload() {
        session.clearPreload();
    }

    @Override
    public void onTrackRestoreRequested() {
        session.onTrackRestoreRequested();
    }

    @Override
    public void bindPlayerView(PlayerView playerView) {
        // Degraded: public PlayerView has no setBackendPlayer; the view
        // is bound to the navigation player by the activity and video
        // output goes through that wrapper, so there is no separate
        // backend player to register here.
        subtitles.bindPlayerView(playerView);
    }

    @Override
    public void applySubtitleStyle() {
        subtitles.applySubtitleStyle();
    }

    @Override
    public void setSubtitleOutputVisibility(boolean primaryVisible, boolean secondaryVisible) {
        subtitles.setSubtitleOutputVisibility(primaryVisible, secondaryVisible);
    }

    @Override
    public SubtitleSelectionState getSubtitleSelectionState() {
        return subtitles.getSubtitleSelectionState();
    }

    @Override
    public SubtitleContent getSubtitleContent(TrackSelectionOverride selection) {
        return session.libassSubtitleController().getSubtitleContent(selection, session.subtitleTranscriptSession());
    }

    @Override
    public SubtitleOffsets getSubtitleOffsets() {
        return subtitleOffsets;
    }

    @Override
    public void setSubtitleOffsets(SubtitleOffsets offsets) {
        // Degraded: public ExoPlayer has no get/setSubtitleOffsets, so
        // the value is only kept app-side and does not shift subtitle
        // rendering on the Exo engine.
        subtitleOffsets = offsets == null ? SubtitleOffsets.ZERO : offsets;
    }

    @Override
    public boolean supportsSubtitleOffsets() {
        // Degraded: see setSubtitleOffsets; reporting unsupported hides
        // the offset panel instead of offering a control with no effect.
        return false;
    }

    @Override
    public boolean supportsSubtitleTranscript() {
        return true;
    }

    @Override
    public void setSubtitleContentEnabled(boolean enabled) {
        session.subtitleTranscriptSession().setContentEnabled(enabled);
    }

    @Override
    public boolean canRetrySubtitleContent(Format format) {
        return session.subtitleTranscriptSession().canRetryContent(format);
    }

    @Override
    public void retrySubtitleContent(Format format) {
        session.subtitleTranscriptSession().retryContent(format);
    }

    @Override
    public PrimaryResult setPrimarySubtitleSelection(TrackSelectionOverride selection) {
        return subtitles.setPrimarySubtitleSelection(selection);
    }

    @Override
    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        subtitles.setSecondarySubtitleSelection(selection);
    }

    @Override
    public void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        subtitles.restoreSecondarySubtitleSelection(selection);
    }

    @Override
    public void stop() {
        cancelPendingSubtitleSelection();
        clearPreload();
        preload.stop();
        if (navigation.isStarted()) navigation.close();
        player.stop();
    }

    @Override
    public String getErrorMessage(PlaybackException e) {
        return provider.get(e);
    }

    @Override
    public ErrorAction handleError(PlaybackException e) {
        // Upstream: a YouTube SABR verification failure is fatal (the
        // error overlay shows the verification message); no retry
        // path below may resurrect it.
        var verification = SabrSource.verificationError(e);
        if (verification != null) {
            if (eventLogger != null) Log.i("TV-Playback", "event=youtubeVerification status=" + (verification.isRequired() ? "required" : "pending") + " positionMs=" + player.getCurrentPosition());
            return ErrorAction.FATAL;
        }
        // Degraded: upstream delegates live recovery to the private
        // LiveWindowRecovery; the 5.9.3 seek-to-default-position
        // recovery for BEHIND_LIVE_WINDOW is kept, together with the
        // runtime-check and container retries below.
        return switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> seekToDefaultPosition();
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> ErrorAction.REFRESH;
            case PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK -> retryRuntimeCheck();
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> retryContainer(e);
            default -> ErrorAction.FATAL;
        };
    }

    // ERROR_CODE_FAILED_RUNTIME_CHECK is raised when a renderer fails
    // media3's internal runtime check during (re)configuration --
    // seen on live HLS and on the yangshipin loopback proxy stream,
    // where the picture often keeps playing or a plain re-prepare
    // succeeds. It is not a source/parse failure, so retry prepare()
    // twice per media item before surfacing it as fatal; the error
    // overlay is cleared on STATE_READY if playback recovers.
    private int runtimeCheckRetries;
    // Shared cap across the serial recovery paths below: runtime
    // check (2) and container re-label (2) each re-prepare and
    // re-run the load retries, so without a shared budget one
    // dead channel could walk all four before surfacing. Three
    // recoveries per media item still allows the legitimate
    // container chain (unsupported -> HLS -> octet-stream) plus
    // one runtime-check retry. BEHIND_LIVE_WINDOW seek recovery
    // is not counted: it is the established live-window fix, not
    // a format guess. The PlayerManager tune budget also caps
    // the total spinner time across all of these.
    private int recoveryAttempts;
    private static final int MAX_RECOVERY_ATTEMPTS = 3;

    private ErrorAction retryRuntimeCheck() {
        if (runtimeCheckRetries >= 2 || recoveryAttempts >= MAX_RECOVERY_ATTEMPTS) return ErrorAction.FATAL;
        runtimeCheckRetries++;
        recoveryAttempts++;
        player.prepare();
        return ErrorAction.RECOVERED;
    }

    // Container Unsupported on a live/VOD URL whose type could not
    // be identified (extension-less gateway, probe blocked/timed
    // out, redirect to a playlist) means the progressive extractor
    // sniffed playlist text. Retry once explicitly as HLS -- the
    // overwhelmingly common case for such URLs. Conversely, if an
    // item labelled HLS (e.g. loopback proxy default) turns out to
    // be a progressive file, Container Malformed retries once with
    // no mime label. Bounded to two retries per item, and only on
    // container errors, so correctly-typed mp4/mpd playback and
    // genuine failures are unaffected beyond one extra attempt.
    private PlaySpec lastSpec;
    private int containerRetries;

    private ErrorAction retryContainer(PlaybackException e) {
        if (lastSpec == null || containerRetries >= 2 || recoveryAttempts >= MAX_RECOVERY_ATTEMPTS) return ErrorAction.FATAL;
        MediaItem current = player.getCurrentMediaItem();
        String mime = current != null && current.localConfiguration != null
                ? current.localConfiguration.mimeType : null;
        boolean labelledHls = MimeTypes.APPLICATION_M3U8.equals(mime);
        String retryMime;
        if (e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) {
            // Extension-less / .mpd-path FLV gateways (Phoenix FLV
            // behind a manifest_type label) feed FLV bytes to the
            // DASH/HLS manifest parser: Manifest Malformed with the
            // FLV signature in the parser error. Retry once as
            // progressive so the extractor sniff picks FLV. Gated
            // narrowly so a genuine MPD never leaves the DASH path:
            // DRM items are excluded, and a DASH-labelled item needs
            // the FLV signature as evidence -- a malformed real MPD
            // (raw &, truncated XML) stays fatal here exactly as
            // before, its repair gate untouched.
            boolean hasDrm = current != null && current.localConfiguration != null
                    && current.localConfiguration.drmConfiguration != null;
            if (!manifestMalformedIsFlv(mime, hasDrm, causeMessages(e))) {
                return ErrorAction.FATAL;
            }
            // Explicit FLV label, not the octet-stream sentinel:
            // with octet-stream the delegate re-infers DASH/HLS from
            // a .mpd/.m3u8 path and loops back into the manifest
            // parser. The label only routes to the progressive
            // source; extractor sniffing picks the real container.
            retryMime = "video/x-flv";
        } else if (e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
            if (labelledHls) return ErrorAction.FATAL;
            retryMime = MimeTypes.APPLICATION_M3U8;
        } else {
            if (!labelledHls) return ErrorAction.FATAL;
            // Not null: the content-type resolver treats an unlabelled
            // loopback/proxy URL as HLS by default, so a null mime
            // re-added the very label this retry removes and the
            // progressive stream looped Container Malformed until the
            // retry cap. application/octet-stream is the resolver's
            // "do not resolve" sentinel; the delegate then infers
            // from the URI (extension-less -> progressive extractor).
            retryMime = "application/octet-stream";
        }
        containerRetries++;
        recoveryAttempts++;
        long positionMs = Math.max(0, player.getCurrentPosition());
        MediaItem item = MediaItemFactory.from(lastSpec).buildUpon()
                .setMimeType(retryMime).build();
        MediaSource source = navigation.prepareMediaSource(App.get(),
                session.createMediaSource(item),
                ExoMediaSourceFactory.createDataSourceFactory(lastSpec.getHeaders(), lastSpec.getAuth()));
        if (source == null) return ErrorAction.FATAL;
        // Route through setPlaybackSource so the end-trim wrapper and
        // preload state stay consistent with a fresh setMediaItem.
        session.nextPreload().setPlaybackSource(source, positionMs, lastSpec.getEnding(), !IsoDiscPreparation.isIso(item));
        player.prepare();
        return ErrorAction.RECOVERED;
    }

    /** Cause-chain messages joined, for the FLV-evidence check. */
    private static String causeMessages(Throwable error) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null) messages.append(cause.getMessage()).append('\n');
            if (cause.getCause() == cause) break;
        }
        return messages.toString();
    }

    /**
     * True when a Manifest Malformed error is really FLV bytes fed
     * to a manifest parser, so one progressive retry is warranted.
     * DASH-labelled items need the parser's own FLV evidence
     * ("position:TEXT FLV" from the XML parser reading the FLV
     * header as text); HLS-labelled items also accept the playlist
     * parser's not-a-playlist verdict. DRM never retries
     * progressive. Pure, for tests.
     */
    static boolean manifestMalformedIsFlv(@Nullable String mime, boolean hasDrm,
                                          @Nullable String causeMessages) {
        if (hasDrm || mime == null || causeMessages == null) return false;
        boolean flvEvidence = causeMessages.contains("TEXT FLV");
        // The current item may carry the config's bare token rather
        // than the resolver's normalised mime type.
        String type = mime.split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
        if (type.equals(MimeTypes.APPLICATION_MPD) || type.equals("mpd")
                || type.equals("dash") || type.equals("video/vnd.mpeg.dash.mpd")) {
            return flvEvidence;
        }
        if (type.equals(MimeTypes.APPLICATION_M3U8.toLowerCase(java.util.Locale.ROOT))
                || type.equals("hls") || type.equals("m3u8")
                || type.equals("application/vnd.apple.mpegurl")) {
            return flvEvidence || causeMessages.contains("does not start with #EXTM3U");
        }
        return false;
    }

    private ErrorAction seekToDefaultPosition() {
        player.seekToDefaultPosition();
        player.prepare();
        return ErrorAction.RECOVERED;
    }
}
