package com.fongmi.android.tv.player;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.Uri;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DecoderMode;
import androidx.media3.common.DolbyVisionOutputPolicy;
import androidx.media3.common.DiscMenuController;
import androidx.media3.common.DiscMenuState;
import androidx.media3.common.Format;
import androidx.media3.common.MediaChapter;
import androidx.media3.common.MediaEdition;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackPreparationTimeout;
import androidx.media3.common.PlaybackSpeedOverride;
import androidx.media3.common.Player;
import androidx.media3.common.SeekPosition;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.text.SubtitleContent;
import androidx.media3.common.text.SubtitleOffsets;
import androidx.media3.common.text.SubtitleSelection.PrimaryResult;
import androidx.media3.common.text.SubtitleSelectionState;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.PlaybackRequestHeaders;
import androidx.media3.common.util.TrackSelectionMatcher;
import androidx.media3.common.util.TrackSelectionRestorer;
import androidx.media3.common.util.TrackSelectionUtil;
import androidx.media3.decoder.ffmpeg.FfmpegMotionInterpolationController;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.iso.IsoDiscPreparation;
import androidx.media3.exoplayer.hls.HlsPlaybackTimeline;
import androidx.media3.exoplayer.text.SideloadedSubtitleRequests;
import androidx.media3.exoplayer.text.SubtitleTrackInfo;
import androidx.media3.exoplayer.text.SubtitleTrackInfo.LiveOutput;
import androidx.media3.transformer.AudioClipReader;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.danmaku.DanmakuConfig;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Danmaku;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.bean.Track;
import com.fongmi.android.tv.impl.ParseCallback;
import com.fongmi.android.tv.player.PlaybackSnapshot.SourceInfo;
import com.fongmi.android.tv.player.audio.AudioSubtitleTranslation;
import com.fongmi.android.tv.player.audio.AudioTranslationService;
import com.fongmi.android.tv.player.audio.AudioTranslationService.Route;
import com.fongmi.android.tv.player.effect.PlayerEffectManager;
import com.fongmi.android.tv.player.nativeplayer.NativeLivePlayer;
import com.fongmi.android.tv.player.nativeplayer.NativeLiveRoute;
import com.fongmi.android.tv.player.nativeplayer.NeighborWarm;
import com.fongmi.android.tv.player.effect.audio.AudioEffectBands;
import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.engine.PlayerEngineFactory;
import com.fongmi.android.tv.player.exo.ExoCommand;
import com.fongmi.android.tv.player.exo.ExoMediaSourceFactory;
import com.fongmi.android.tv.player.exo.ExoPlayerEngine;
import com.fongmi.android.tv.player.extractor.SabrSource;
import com.fongmi.android.tv.player.media.ConcatenatingUrl;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.player.mpv.MpvPlayerEngine;
import com.fongmi.android.tv.player.mpv.MpvVideoOutputOption;
import com.fongmi.android.tv.player.mpv.MpvScriptSession;
import com.fongmi.android.tv.player.mpv.MpvScripts;
import com.fongmi.android.tv.player.mpv.MpvUtil;
import com.fongmi.android.tv.player.parse.ParseJob;
import com.fongmi.android.tv.player.subtitle.LiveBitmapSubtitleOcr;
import com.fongmi.android.tv.player.subtitle.LiveSubtitleTranslation;
import com.fongmi.android.tv.player.subtitle.PrefetchedAudioSubtitleTranslation;
import com.fongmi.android.tv.player.subtitle.SubtitleTranslation;
import com.fongmi.android.tv.player.track.TrackUtil;
import com.fongmi.android.tv.server.LogSession;
import com.fongmi.android.tv.setting.AudioTranslationSetting;
import com.fongmi.android.tv.setting.DanmakuSetting;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.SpeedSetting;
import com.fongmi.android.tv.setting.CustomSetting;
import com.fongmi.android.tv.setting.SubtitleTranslationSetting.Service;
import com.fongmi.android.tv.ui.custom.LiveSubtitleOverlay;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.SubtitleOffsetUtil;
import com.fongmi.android.tv.utils.Util;
import com.github.catvod.runtime.OcrRuntime;
import com.github.catvod.utils.RuntimeModule;
import com.google.common.net.HttpHeaders;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.gson.JsonObject;

import org.json.JSONException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public class PlayerManager implements ParseCallback {

    // Original subtitle translation is removed; only local
    // sherpa-onnx speech translation remains. The legacy subtitle
    // pipeline below is kept dormant behind this flag.
    private static final boolean SUBTITLE_TRANSLATION_REMOVED = true;

    private final PlayerEffectManager effects;
    private final PlaybackPreparationTimeout startupTimeout = new PlaybackPreparationTimeout(Clock.DEFAULT);
    private final Callback callback;
    private final TimeshiftPlayback timeshift;
    private final SubtitleTranslation subtitleTranslation;
    private final LiveSubtitleTranslation liveSubtitleTranslation;
    private final PrefetchedAudioSubtitleTranslation prefetchedAudioTranslation;
    private final SideloadedSubtitleRequests<ManualSubtitleAddition> manualSubtitleAdditions = new SideloadedSubtitleRequests<>(this::isCurrentManualSubtitleAddition);
    private final SideloadedSubtitleRequests<PendingSubtitlePublication> pendingSubtitlePublications = new SideloadedSubtitleRequests<>(publication -> isCurrentTranslationMedia(publication.scope()));
    private long translatedSubtitleSelectionGeneration;
    @Nullable private AudioTranslationRun audioTranslationRun;
    @Nullable private AudioEpisodeTranslation audioEpisodeTranslation;
    @Nullable private LiveTranslationCarry liveTranslationCarry;
    private final Runnable liveTranslationRestart = this::attemptLiveTranslationRestart;
    // Auto-start state for local speech subtitles (settings-driven):
    // notices already shown this session, the playback the user
    // manually stopped it on (never auto-restart that one), the
    // playback an auto-started run failed on (no retry loop), and
    // whether the current run was auto-started.
    private final Set<Integer> autoSpeechNotices = new HashSet<>();
    @Nullable private String autoSpeechManualStopKey;
    @Nullable private String autoSpeechFailedKey;
    private boolean autoSpeechRun;
    private boolean autoSpeechRetryScheduled;
    @Nullable private String autoSpeechRetryKey;
    private int autoSpeechRetries;
    private long audioSubtitleOffsetMs;
    private final LiveSubtitleOverlay liveSubtitleOverlay = new LiveSubtitleOverlay();
    @Nullable private LiveBitmapTranslation liveBitmapTranslation;
    private PreloadRequest preloadRequest;
    @Nullable private AudioLanguageChoice audioLanguageChoice;
    private PlayerEngine engine;
    private ParseJob parseJob;
    private PlaySpec spec;
    @Nullable private volatile SourceInfo playbackSource;
    private Player player;
    private final PlaybackReporter playbackReporter = new PlaybackReporter(this::getPlayer);
    private volatile String playbackId;
    private long playbackAttempt;
    private long subtitleSelectionRevision;
    @Nullable private PlaySpec translatedTrackSpec;
    @Nullable private Track originalPrimarySubtitle;
    @Nullable private Track originalSecondarySubtitle;
    private final PlaybackSpeedOverride speedOverride = new PlaybackSpeedOverride();
    private final NativeLivePlayer nativeLive = new NativeLivePlayer();
    @Nullable private PlayerView boundPlayerView;
    private boolean nativeActive;
    // This tune entered the native route only because global
    // native mode (DIYP) is on -- codec-first would have started
    // it on Exo. Such a tune writes no route learning, so turning
    // the mode off restores codec-first exactly.
    private boolean nativeGlobalOnly;
    private long nativeAttempt;
    @Nullable private String nativeTriedUrl;
    // Native attempt order for this tune: an rtp2http channel
    // tries its restored multicast group and its unicast form
    // (pictured form first); every other channel has one attempt.
    // A no-picture verdict (prepared, no frame) earns one
    // fresh-instance retry of the same attempt -- the
    // display-plane race -- before the Exo fallback.
    private java.util.List<String> nativeAttemptUrls = java.util.List.of();
    private int nativeAttemptIndex;
    private boolean nativeNoPictureRetried;
    private long danmakuTimeOffsetMs;

    private long pendingStartPositionMs;
    private long startupTimeoutMs = Constant.TIMEOUT_PLAY;
    // Live fast-fail tune budget (plain live only; DASH/DRM/SABR
    // and VOD keep the established 15s preparation timeout): one
    // zap gets at most LIVE_TUNE_BUDGET_MS of spinner in total,
    // however many serial fallback paths it walks (native ->
    // Exo, container re-label, decoder change, refresh/alternate
    // line). Each path's watchdog is capped at
    // LIVE_STARTUP_WATCHDOG_MS and at whatever budget remains,
    // instead of every fallback re-arming a fresh 15s -- that
    // re-arming is what turned a dead channel into ten-plus
    // spinner rounds. The window resets once a first frame has
    // actually rendered (or an audio-only stream reaches READY)
    // or after it expires, so a later manual zap is never blocked
    // by an old tune. READY-but-black deliberately does not reset
    // it: that used to hand the graded first-frame refresh (and
    // any error refresh / rebuffer watchdog after it) a fresh
    // 12s, stacking recovery rounds past the tune budget.
    private static final long LIVE_STARTUP_WATCHDOG_MS = 8_000;
    private static final long LIVE_TUNE_BUDGET_MS = 12_000;
    private static final long LIVE_REBUFFER_WATCHDOG_MS = Constant.TIMEOUT_PLAY;
    // Serial short probe, stage 1 of the startup watchdog: a plain
    // live line that produced no manifest/tracks and no buffered
    // data within this window is treated as dead and handed to the
    // normal error path (next line / silent reconnect) instead of
    // burning the full 8s. A line that is flowing (tracks parsed
    // or data buffered) keeps the rest of its 8s stage. Serial
    // only -- no parallel probe connection is opened, so
    // single-connection accounts are not disturbed. DASH/MPD/DRM/
    // SABR/VOD never enter here (isFastFailLive gate).
    private static final long LIVE_FIRST_MANIFEST_MS = 5_000;
    private long liveTuneStartMs;
    private boolean liveTuneReady;
    private long startupDeadlineMs;
    // First-frame watchdog, separate from the rebuffer watchdog:
    // STATE_READY cancels the preparation timeout, so a channel
    // that reaches READY audio-only / black (decoder wedged, video
    // track selected but nothing rendered) had no watchdog at all.
    // Exo only -- the mpv player's first-frame event is not
    // verifiable from here, and native has its own rendering-start
    // timeout. Graded recovery at the 8s startup deadline: one
    // silent refresh, then the normal error path (next line).
    private boolean firstFrameRendered;
    private long firstFrameAttempt;
    // Interlace identification (plain live only): idet-style vote
    // over bitstream flags/labels/shape, reset per channel. A
    // confident interlaced verdict enables hardware deinterlace --
    // Exo auto tunneling (never persisted over the user's manual
    // preference), system-native already deinterlaces in firmware,
    // mpv has no deinterlace API on the old AAR (log only).
    // UNDETERMINED enables nothing. MPD/DRM/SABR/VOD/timeshift
    // never enter (isFastFailLive gate, same as the other live
    // fast paths; the MPD repair gate is untouched).
    private final InterlaceDetector interlaceDetector = new InterlaceDetector();
    @Nullable private String interlaceKey;
    @Nullable private InterlaceDetector.Verdict interlaceVerdict;
    // Channels where auto tunneling already failed with a decoder
    // error this session: never re-arm it for them (URL hashes
    // only, capped, nothing persisted).
    private final java.util.Set<Integer> autoTunnelFailed = new java.util.HashSet<>();
    private static final java.util.Map<String, Boolean> TUNNELED_DECODER_CACHE = new java.util.HashMap<>();
    @Nullable private String firstFrameRefreshUrl;
    // StartupMetrics (plain live only, log-only, no URL/token):
    // per-tune stage timings so a slow zap can be attributed from
    // logcat -- resolve/start -> tracks -> READY -> first frame,
    // across serial fallbacks inside one tune budget window.
    // metricsStartMs is 0 when no tune is being measured (VOD,
    // DASH/DRM/SABR, or after the first frame was logged).
    private long metricsStartMs;
    private long metricsTracksMs;
    private long metricsReadyMs;

    private void metricsStage(boolean tracks, boolean ready) {
        if (metricsStartMs == 0 || !isFastFailLive()) return;
        long elapsed = SystemClock.elapsedRealtime() - metricsStartMs;
        if (tracks && metricsTracksMs == 0) metricsTracksMs = elapsed;
        if (ready && metricsReadyMs == 0) metricsReadyMs = elapsed;
    }

    private void metricsFirstFrame(boolean nativeRoute) {
        if (metricsStartMs == 0 || !isFastFailLive()) return;
        Log.i("TV-Playback", "event=startupMetrics native=" + nativeRoute
                + " tracksMs=" + metricsTracksMs + " readyMs=" + metricsReadyMs
                + " firstFrameMs=" + (SystemClock.elapsedRealtime() - metricsStartMs));
        metricsStartMs = 0;
        metricsTracksMs = 0;
        metricsReadyMs = 0;
    }
    private Result browseResult;
    private boolean browsePreparing;
    private boolean browseItemReady;
    private boolean danmakuEnabled;
    private boolean refreshAttempted;
    @Nullable private MediaItem mpvDrmFailedItem;
    private boolean initTrack;
    private final TrackSelectionRestorer trackSelectionRestorer = new TrackSelectionRestorer();

    public PlayerManager(Callback callback) {
        this(callback, new SubtitleTranslation(), new LiveSubtitleTranslation());
    }

    PlayerManager(Callback callback, SubtitleTranslation subtitleTranslation, LiveSubtitleTranslation liveSubtitleTranslation) {
        this(callback, subtitleTranslation, liveSubtitleTranslation, new PrefetchedAudioSubtitleTranslation());
    }

    PlayerManager(Callback callback, SubtitleTranslation subtitleTranslation, LiveSubtitleTranslation liveSubtitleTranslation,
                  PrefetchedAudioSubtitleTranslation prefetchedAudioTranslation) {
        this.callback = callback;
        this.subtitleTranslation = subtitleTranslation;
        this.liveSubtitleTranslation = liveSubtitleTranslation;
        this.prefetchedAudioTranslation = prefetchedAudioTranslation;
        this.pendingStartPositionMs = C.TIME_UNSET;
        this.engine = PlayerEngineFactory.create(listener);
        this.engine.addListener(engineListener);
        this.effects = new PlayerEffectManager(() -> engine);
        this.danmakuEnabled = DanmakuSetting.isShow();
        this.player = engine.getPlayer();
        this.timeshift = new TimeshiftPlayback(this);
    }

    public void release() {
        playbackReporter.clear();
        playbackSource = null;
        clearLiveTranslationCarry();
        startupTimeout.cancel();
        advanceSubtitleSelectionRevision();
        cancelSubtitleTranslation();
        trackSelectionRestorer.clear();
        liveSubtitleOverlay.bind(null);
        timeshift.clear();
        stopParse();
        speedOverride.clear();
        if (player != null) player.removeListener(listener);
        if (engine != null) engine.removeListener(engineListener);
        nativeActive = false;
        nativeGlobalOnly = false;
        boundPlayerView = null;
        nativeLive.release();
        if (engine != null) engine.release();
        subtitleTranslation.retainPublications(List.of());
        engine = null;
        player = null;
    }

    public Player getPlayer() {
        return player;
    }

    @Nullable
    public Player getVideoSettingEventSource() {
        return engine instanceof ExoPlayerEngine exo ? exo.getExoPlayer() : player;
    }

    @Nullable
    public FfmpegMotionInterpolationController getExoMotionController() {
        return engine instanceof ExoPlayerEngine exo ? exo.getMotionInterpolationController() : null;
    }

    public TimeshiftPlayback getTimeshift() {
        return timeshift;
    }

    @Nullable
    public String getPlaybackId() {
        return playbackId;
    }

    public long getPlaybackAttempt() {
        return playbackAttempt;
    }

    @Nullable
    public JsonObject getPlaybackLog() {
        return engine == null ? null : engine.getPlaybackLog();
    }

    private void beginPlaybackAttempt(boolean newMedia) {
        startupTimeout.cancel();
        cancelTextSubtitleTranslation();
        cancelAudioTranslationForSourceChange();
        if (newMedia || playbackId == null) resetPlaybackAttempt();
        playbackAttempt++;
        manualSubtitleAdditions.clear();
        logPlaybackAttempt();
    }

    private void resetPlaybackAttempt() {
        playbackId = UUID.randomUUID().toString();
        playbackAttempt = 0;
    }

    private void logPlaybackAttempt() {
        if (!LogSession.get().isRunning()) return;
        String playerId = Integer.toHexString(System.identityHashCode(player));
        Log.i("TV-Playback", "player=" + playerId + " event=playbackAttempt playbackId=" + playbackId + " attempt=" + playbackAttempt);
    }

    @Nullable
    public DiscMenuController getDiscMenuController() {
        return engine != null ? engine.getDiscMenuController() : null;
    }

    public boolean runMpvScript(MpvScripts.Item item) {
        return engine instanceof MpvPlayerEngine mpv && mpv.runScript(item);
    }

    public ExoCommand.Result runExoCommand(MpvScripts.Item item, PlayerView playerView) {
        if (!(engine instanceof ExoPlayerEngine) || !item.enabled || !item.isCommand()) return ExoCommand.Result.UNAVAILABLE;
        return ExoCommand.execute(this, playerView, item.command);
    }

    public MpvScriptSession.Status getMpvScriptStatus(String id) {
        return engine instanceof MpvPlayerEngine mpv ? mpv.getScriptStatus(id) : null;
    }

    public List<String> getMpvScriptBindings() throws JSONException {
        return engine instanceof MpvPlayerEngine mpv ? mpv.getScriptBindings() : List.of();
    }

    public void reloadMpvScripts(boolean reloadStartupScripts, String reloadButtonId) {
        if (engine instanceof MpvPlayerEngine mpv) mpv.reloadScripts(reloadStartupScripts, reloadButtonId);
    }

    private void setPlayer(Player player) {
        startupTimeout.cancel();
        speedOverride.clear();
        trackSelectionRestorer.clear();
        initTrack = false;
        this.player = player;
        callback.onPlayerRebuild(player);
    }

    public Tracks getCurrentTracks() {
        return player.getCurrentTracks();
    }

    public int getAudioChannelCount() {
        return engine == null ? Format.NO_VALUE : engine.getAudioChannelCount();
    }

    public List<MediaChapter> getCurrentMediaChapters() {
        return engine == null ? List.of() : engine.getCurrentMediaChapters();
    }

    public List<MediaEdition> getCurrentMediaEditions() {
        return engine == null ? List.of() : engine.getCurrentMediaEditions();
    }

    public DiscMenuState getDiscMenuState() {
        return engine == null ? DiscMenuState.EMPTY : engine.getDiscMenuState();
    }

    public MediaItem getCurrentMediaItem() {
        return player.getCurrentMediaItem();
    }

    public int getPlaybackState() {
        return player.getPlaybackState();
    }

    public boolean isPlaying() {
        return player.isPlaying();
    }

    public boolean isReleased() {
        return player == null;
    }

    @Nullable
    SourceInfo getPlaybackSource() {
        return playbackSource;
    }

    private void publishPlaybackSource() {
        playbackSource = spec == null ? null : SourceInfo.from(spec);
    }

    public String getUrl() {
        return spec != null ? spec.getUrl() : null;
    }

    @Nullable
    public String getYouTubeVideoId() {
        return spec == null ? null : spec.getYouTubeVideoId();
    }

    public boolean isSabrPlayback() {
        return spec != null && spec.getSabr() != null;
    }

    public String getKey() {
        return spec != null ? spec.getKey() : null;
    }

    public void updateKey(String oldKey, String newKey) {
        if (spec == null || !oldKey.equals(spec.getKey())) return;
        spec.setKey(newKey);
        playbackReporter.updateMediaId(newKey);
        if (playbackSource != null) publishPlaybackSource();
        MediaItem current = player.getCurrentMediaItem();
        if (current != null) player.replaceMediaItem(player.getCurrentMediaItemIndex(), current.buildUpon().setMediaId(newKey).build());
    }

    public List<Danmaku> getDanmakus() {
        return spec != null ? spec.getDanmakus() : List.of();
    }

    private void notifyDanmakuSourceChanged() {
        callback.onDanmakuSourceChanged(getSelectedDanmakuUri());
    }

    public MediaMetadata getMetadata() {
        return spec != null ? spec.getMetadata() : null;
    }

    public String getMediaTitle() {
        MediaMetadata metadata = getMetadata();
        return metadata == null ? "" : MediaItemFactory.getDisplayTitle(metadata);
    }

    public void setMetadata(@NonNull MediaMetadata metadata) {
        if (spec == null || metadata == null || metadata.equals(spec.getMetadata())) return;
        spec.setMetadata(metadata);
        if (playbackSource != null) publishPlaybackSource();
        if (TextUtils.isEmpty(spec.getUrl()) || player == null) return;
        // EPG landing publishes metadata seconds after a live
        // DRM channel starts; replaceMediaItem re-prepares the
        // DASH/DRM session on the main thread for a title-only
        // change. Spec/UI already carry the new metadata.
        if (spec.isLive() && spec.getDrm() != null) return;
        MediaItem current = player.getCurrentMediaItem();
        if (current != null) player.replaceMediaItem(player.getCurrentMediaItemIndex(), current.buildUpon().setMediaMetadata(metadata).build());
    }

    public Map<String, String> getHeaders() {
        return spec == null || spec.getHeaders() == null ? new HashMap<>() : spec.getHeaders();
    }

    public float getSpeed() {
        return player.getPlaybackParameters().speed;
    }

    public boolean isEmpty() {
        return spec == null || TextUtils.isEmpty(spec.getUrl());
    }

    public boolean hasPlaySpec() {
        return spec != null;
    }

    public boolean canPreloadNext() {
        // Degraded: upstream delegates to the private
        // IsoNavigationPlayerController.canPreloadNext(player); the
        // 5.9.3 guards (Exo only, not live, no disc navigation, not
        // ISO) are applied directly.
        return PreloadSetting.shouldPreloadNextEpisode() && engine != null && engine.getType() == PlayerEngine.Type.EXO && !player.isCurrentMediaItemLive() && !getDiscMenuState().navigationPlaybackOngoing && (spec == null || !IsoDiscPreparation.isIso(MediaItemFactory.from(spec)));
    }

    public boolean isPortrait() {
        return getVideoHeight() > getVideoWidth();
    }

    public boolean isLive() {
        return player.getCurrentMediaItem() != null && (timeshift.isActive() || player.isCurrentMediaItemLive());
    }

    public boolean isVod() {
        return player.getCurrentMediaItem() != null && !isLive();
    }

    public boolean canSeek() {
        return timeshift.isActive() || !isLive() && player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM);
    }

    public boolean haveTrack(int type) {
        return getCurrentTracks().containsType(type);
    }

    public boolean haveEdition() {
        return !getCurrentMediaEditions().isEmpty();
    }

    public boolean haveChapter() {
        return !getCurrentMediaChapters().isEmpty();
    }

    public boolean haveDanmaku() {
        return spec != null && spec.getSelectedDanmaku() != null;
    }

    public boolean canSetOpening(long position, long duration) {
        return position > 0 && duration > 0 && position <= Constant.getOpEdLimit(duration);
    }

    public boolean canSetEnding(long position, long duration) {
        return position > 0 && duration > 0 && duration - position <= Constant.getOpEdLimit(duration);
    }

    public int getVideoWidth() {
        return player == null ? 0 : player.getVideoSize().width;
    }

    public int getVideoHeight() {
        return player == null ? 0 : player.getVideoSize().height;
    }

    public long getPosition() {
        return timeshift.isActive() ? timeshift.getPosition() : player.getCurrentPosition();
    }

    public String getSizeText() {
        return (getVideoWidth() == 0 && getVideoHeight() == 0) ? "" : getVideoWidth() + " x " + getVideoHeight();
    }

    @Nullable
    public DecoderMode getDecoderMode(@C.TrackType int trackType) {
        return engine == null ? null : engine.getDecoderMode(trackType);
    }

    public boolean supportsMpvAudioDecoderModes() {
        return engine instanceof MpvPlayerEngine mpv && mpv.supportsAudioDecoderModes();
    }

    public List<DecoderMode> getAvailableDecoderModes(@C.TrackType int trackType) {
        return engine == null ? List.of() : engine.getAvailableDecoderModes(trackType);
    }

    public void setDecoderMode(@C.TrackType int trackType, DecoderMode mode) {
        DecoderMode previous = getDecoderMode(trackType);
        if (previous == null || !getAvailableDecoderModes(trackType).contains(mode)) return;
        boolean hasPreferredDecoder = !getPreferredDecoderName(trackType).isEmpty();
        if (previous == mode && !hasPreferredDecoder) return;
        int engineType = getEngine();
        PlaybackException error = player.getPlayerError();
        boolean retry = engine.canRetryAfterDecoderChange(error, trackType, mode);
        changeDecoder(retry ? error : null, () -> {
            engine.setDecoderMode(trackType, mode);
            PlayerSetting.putDecoderMode(engineType, trackType, mode);
        });
    }

    public List<String> getDecoderNames(@C.TrackType int trackType) {
        return engine == null ? List.of() : engine.getDecoderNames(trackType);
    }

    public String getPreferredDecoderName(@C.TrackType int trackType) {
        int engineType = getEngine();
        return engineType == PlayerSetting.ENGINE_MPV ? MpvUtil.getPreferredDecoderName(trackType) : PlayerSetting.getPreferredDecoderName(engineType, trackType);
    }

    public void setPreferredDecoderName(@C.TrackType int trackType, String name) {
        if (engine == null || name.equals(getPreferredDecoderName(trackType)) || !getDecoderNames(trackType).contains(name)) return;
        int engineType = getEngine();
        PlaybackException error = player.getPlayerError();
        changeDecoder(engine.canRetryAfterDecoderNameChange(error, trackType) ? error : null, () -> {
            engine.setPreferredDecoderName(trackType, name);
            PlayerSetting.putPreferredDecoderName(engineType, trackType, name);
        });
    }

    private void changeDecoder(@Nullable PlaybackException failure, Runnable change) {
        Player source = player;
        long attempt = playbackAttempt;
        change.run();
        if (source == player && attempt == playbackAttempt && canRetryPreparation(source, failure)) {
            source.prepare();
            if (source == player && attempt == playbackAttempt) watchPreparation(Constant.TIMEOUT_PLAY);
        }
        callback.onDecodeChanged();
    }

    private boolean canRetryPreparation(Player source, @Nullable PlaybackException failure) {
        return failure != null && source.getPlayerError() == failure && source.getPlaybackState() == Player.STATE_IDLE && source.isCommandAvailable(Player.COMMAND_PREPARE);
    }

    public boolean canSetAudioSetting() {
        return effects.canSetAudioSetting();
    }

    public AudioEffectBands getAudioSettingBands() {
        return effects.getAudioSettingBands();
    }

    public int getAudioSettingError() {
        return effects.getAudioSettingError();
    }

    @Nullable
    public Runnable observeAudioOutput(Runnable listener) {
        PlayerEngine current = engine;
        if (current == null) return null;
        current.setAudioOutputListener(listener);
        return () -> current.setAudioOutputListener(null);
    }

    public boolean canSetVideoSetting() {
        return effects.canSetVideoSetting();
    }

    public int getVideoSettingError() {
        return effects.getVideoSettingError();
    }

    public boolean supportsVideoSharpness() {
        return effects.supportsVideoSharpness();
    }

    public int getEngine() {
        return isMpvEngine() ? PlayerSetting.ENGINE_MPV : PlayerSetting.ENGINE_EXO;
    }

    public void setEngine(int targetEngine) {
        if (targetEngine == PlayerSetting.ENGINE_MPV && !MpvUtil.checkInstalled()) return;
        PlayerSetting.putEngine(targetEngine);
        if (isEmpty() || PlayerEngineFactory.matches(engine, spec)) return;
        if (getYouTubeVideoId() != null && callback.onRefresh()) return;
        restartCurrent();
    }

    public ListenableFuture<Void> setMpvVideoOutput(@Nullable Player source, MpvVideoOutputOption option, boolean enabled) {
        if (isReleased() || !(engine instanceof MpvPlayerEngine mpv) || mpv.getPlayer() != source) return Futures.immediateCancelledFuture();
        return mpv.setVideoOutput(option, enabled);
    }

    @Nullable
    public Boolean getPendingMpvVideoOutput(@Nullable Player source, MpvVideoOutputOption option) {
        return engine instanceof MpvPlayerEngine mpv && mpv.getPlayer() == source ? mpv.getPendingVideoOutput(option) : null;
    }

    public ListenableFuture<Void> setAudioPassThrough(@Nullable Player source, boolean enabled) {
        if (isReleased() || player != source) return Futures.immediateCancelledFuture();
        return Futures.transform(engine.setAudioPassThrough(enabled), result -> {
            if (player == source) OutputSetting.putAudioPassThrough(enabled);
            return null;
        }, MoreExecutors.directExecutor());
    }

    @Nullable
    public AudioPassthroughChange getAudioPassThroughChange(@Nullable Player source) {
        // Degraded: the NewTV2 mpv AAR has no AudioPassthroughChange /
        // pending-change tracking, so no pending change is ever reported.
        // setAudioPassThrough itself still applies through the engine.
        return null;
    }

    public ListenableFuture<Void> setDolbyVisionOutputPolicy(@Nullable Player source, @DolbyVisionOutputPolicy.Mode int policy) {
        if (isReleased() || source != getVideoSettingEventSource()) return Futures.immediateCancelledFuture();
        return Futures.transform(engine.setDolbyVisionOutputPolicy(policy), reloaded -> {
            if (source == getVideoSettingEventSource()) onDolbyVisionOutputApplied(policy, reloaded);
            return null;
        }, MoreExecutors.directExecutor());
    }

    private void onDolbyVisionOutputApplied(@DolbyVisionOutputPolicy.Mode int policy, boolean reloaded) {
        OutputSetting.putDolbyVisionOutputPolicy(policy);
        if (!reloaded) return;
        initTrack = false;
        trackSelectionRestorer.clear();
        if (player.getPlaybackState() == Player.STATE_BUFFERING) watchPreparation(Constant.TIMEOUT_PLAY);
    }

    public boolean canSetTunneling() {
        return engine instanceof ExoPlayerEngine && OutputSetting.getRender() == OutputSetting.RENDER_SURFACE;
    }

    public void setTunnelingEnabled(boolean enabled) {
        if (!canSetTunneling() || enabled == OutputSetting.isTunnelingEnabled()) return;
        ExoPlayerEngine exo = (ExoPlayerEngine) engine;
        PlaybackException error = player.getPlayerError();
        changeDecoder(exo.canRetryAfterTunnelingChange(error, enabled) ? error : null, () -> {
            exo.setTunnelingEnabled(enabled);
            OutputSetting.putTunnel(enabled);
        });
    }

    public String getPositionTime(long delta) {
        return Util.timeMs(Math.max(0, SeekPosition.offsetMs(getPosition(), getSeekDuration(), delta)));
    }

    public long getSeekDuration() {
        return timeshift.isActive() ? timeshift.getDuration() : player.getDuration();
    }

    public long getDuration() {
        if (timeshift.isActive()) return timeshift.getDuration();
        long duration = getOriginalDurationMs();
        return duration == C.TIME_UNSET ? player.getDuration() : duration;
    }

    long getOriginalDurationMs() {
        return engine.getOriginalDurationMs();
    }

    public void setEnding(long endingMs) {
        if (spec != null) spec.setEnding(endingMs);
        if (preloadRequest != null) {
            preloadRequest.spec().setEnding(endingMs);
            engine.updatePreloadedEnding(endingMs);
        }
        if (engine != null) engine.setEnding(endingMs);
    }

    public boolean isEndingManaged() {
        return engine != null && engine.isEndingManaged();
    }

    public String getDurationTime() {
        return Util.timeMs(Math.max(0, getDuration()));
    }

    public void setSub(Sub sub) {
        if (sub == null || sub.isEmpty() || spec == null || engine == null) return;
        invalidateSubtitleTranslationSelection();
        engine.cancelPendingSubtitleSelection();
        PlaySpec current = spec;
        PlayerEngine.SideloadedSubtitleSupport support = engine.getSubtitleAdditionSupport(true);
        if (support == PlayerEngine.SideloadedSubtitleSupport.MEDIA_ITEM_CONFIGURATION) {
            current.setSub(sub);
            startCurrent();
        } else if (support != PlayerEngine.SideloadedSubtitleSupport.DYNAMIC_ADDITION || !addAndSelectSubtitle(current, sub)) {
            Notify.show(R.string.error_subtitle_add);
        }
    }

    private boolean addAndSelectSubtitle(PlaySpec current, Sub sub) {
        ManualSubtitleAddition addition = new ManualSubtitleAddition(current, sub, playbackAttempt, subtitleSelectionRevision);
        return manualSubtitleAdditions.add(MediaItemFactory.buildSubConfig(sub), true, addition, engine::addSubtitleTrack, this::completeManualSubtitleAddition);
    }

    private boolean isCurrentManualSubtitleAddition(ManualSubtitleAddition addition) {
        return spec == addition.spec() && playbackAttempt == addition.attempt() && subtitleSelectionRevision == addition.revision();
    }

    private void completeManualSubtitleAddition(MediaItem.SubtitleConfiguration unused, ManualSubtitleAddition addition, @Nullable TrackSelectionOverride selection, boolean current) {
        if (!current) return;
        if (selection != null) addition.spec().setSub(addition.sub());
        else Notify.show(R.string.error_subtitle_add);
    }

    public long getSubtitleSelectionRevision() {
        return subtitleSelectionRevision;
    }

    @Nullable
    public SubtitleTranslationScope getSubtitleTranslationScope() {
        if (spec == null || parseJob != null || engine == null || player.getPlaybackState() != Player.STATE_READY) return null;
        MediaItem item = player.getCurrentMediaItem();
        if (item == null || item.localConfiguration == null || !Objects.equals(item.mediaId, spec.getKey())) return null;
        boolean canAddTrack = canAddTranslatedSubtitle();
        SubtitleSelectionState selection = getSubtitleSelectionState();
        List<MediaItem.SubtitleConfiguration> sources = new ArrayList<>();
        if (canAddTrack) sources.addAll(MediaItemFactory.getOriginalSubtitleConfigs(spec.getSubs()).stream().filter(SubtitleTranslation::supports).distinct().toList());
        List<MediaItem.SubtitleConfiguration> translated = List.copyOf(spec.getTranslatedSubtitles());
        List<SubtitleTranslationTrack> tracks = new ArrayList<>(2);
        addSubtitleTranslationTrack(tracks, sources, translated, selection.primarySelection, false, canAddTrack);
        addSubtitleTranslationTrack(tracks, sources, translated, selection.activeSecondarySelection, true, canAddTrack);
        if (sources.isEmpty() && tracks.isEmpty() && translated.isEmpty()) return null;
        return new SubtitleTranslationScope(item, spec, player, playbackId, playbackAttempt, subtitleSelectionRevision, List.copyOf(sources), List.copyOf(tracks), translated);
    }

    private void addSubtitleTranslationTrack(List<SubtitleTranslationTrack> tracks, List<MediaItem.SubtitleConfiguration> sources, List<MediaItem.SubtitleConfiguration> translated, @Nullable TrackSelectionOverride selection, boolean secondary, boolean canAddTrack) {
        Format format = TrackSelectionMatcher.getFormat(selection);
        if (format == null) return;
        SubtitleTrackInfo info = engine.getSubtitleTrackInfo(selection);
        if (info == null) return;
        Uri sidecar = info.externalUri;
        if (sidecar != null && translated.stream().anyMatch(source -> source.uri.equals(sidecar))) return;
        if (canAddTrack && sidecar != null) addSelectedLocalSubtitle(sources, sidecar, format);
        SubtitleTranslation.EmbeddedSource embedded = canAddTrack && info.embeddedMimeType != null ? new SubtitleTranslation.EmbeddedSource(info.matroskaTrackNumber, info.embeddedMimeType) : null;
        boolean wholeSidecar = sidecar != null && sources.stream().anyMatch(source -> source.uri.equals(sidecar));
        if (embedded != null || info.liveOutput != LiveOutput.NONE || wholeSidecar) tracks.add(new SubtitleTranslationTrack(selection, secondary, sidecar, embedded, info.liveOutput));
    }

    private void addSelectedLocalSubtitle(List<MediaItem.SubtitleConfiguration> sources, Uri uri, Format format) {
        if (!"file".equals(uri.getScheme()) || format.sampleMimeType == null || sources.stream().anyMatch(source -> source.uri.equals(uri))) return;
        String label = TextUtils.isEmpty(format.label) ? uri.getLastPathSegment() : format.label;
        MediaItem.SubtitleConfiguration source = MediaItemFactory.buildSubConfig(Sub.from(label, uri.toString(), format.language, format.sampleMimeType));
        if (SubtitleTranslation.supports(source)) sources.add(source);
    }

    public void startSubtitleTranslation(SubtitleTranslationScope scope, MediaItem.SubtitleConfiguration source, String language, String label) {
        startSubtitleTranslation(scope, source, language, label, C.INDEX_UNSET);
    }

    private void startSubtitleTranslation(SubtitleTranslationScope scope, MediaItem.SubtitleConfiguration source, String language, String label, int role) {
        // Subtitle translation was removed; only local speech
        // translation remains. Keep the legacy pipeline dormant.
        if (SUBTITLE_TRANSLATION_REMOVED) return;
        if (!isCurrentTranslationScope(scope) || !scope.sources().contains(source) || !canAddTranslatedSubtitle()) return;
        SubtitleTranslation.Source origin = new SubtitleTranslation.Source(source.uri, null);
        boolean started = subtitleTranslation.start(scope.item(), source, language, label, () -> isCurrentTranslationScope(scope), track -> publishTranslatedSubtitle(scope, origin, source, track, language, role));
        if (started) onWholeTrackTranslationStarted();
    }

    public void startEmbeddedSubtitleTranslation(SubtitleTranslationScope scope, SubtitleTranslationTrack track, @Nullable OcrRuntime.Model model, String language, String label) {
        startEmbeddedSubtitleTranslation(scope, track, model, language, label, C.INDEX_UNSET);
    }

    private void startEmbeddedSubtitleTranslation(SubtitleTranslationScope scope, SubtitleTranslationTrack track, @Nullable OcrRuntime.Model model, String language, String label, int role) {
        if (SUBTITLE_TRANSLATION_REMOVED) return; // Subtitle translation removed; see above.
        SubtitleTranslation.EmbeddedSource embedded = track.embedded();
        if (embedded == null || !scope.tracks().contains(track) || !isCurrentTranslationTrack(scope, track) || !canAddTranslatedSubtitle()) return;
        if (embedded.isBitmap() != (model != null)) return;
        Uri uri = scope.item().localConfiguration.uri;
        SubtitleTranslation.Source origin = new SubtitleTranslation.Source(uri, embedded);
        boolean started = subtitleTranslation.startEmbedded(uri, embedded, model, language, label, () -> isCurrentTranslationTrack(scope, track), translated -> publishTranslatedSubtitle(scope, origin, null, translated, language, role));
        if (started) onWholeTrackTranslationStarted();
    }

    private void onWholeTrackTranslationStarted() {
        translatedSubtitleSelectionGeneration++;
        clearLiveTranslationCarry();
        stopAudioSubtitleTranslation();
        liveSubtitleTranslation.cancel();
    }

    @Nullable
    public SubtitleTranslation.Progress getSubtitleTranslationProgress() {
        return subtitleTranslation.getProgress();
    }

    @Nullable
    public Service getActiveSubtitleTranslationService() {
        Service service = subtitleTranslation.getService();
        return service == null ? liveSubtitleTranslation.getService() : service;
    }

    public void cancelSubtitleTranslation() {
        cancelTextSubtitleTranslation();
        stopAudioSubtitleTranslation();
    }

    public boolean hasActiveTextSubtitleTranslation() {
        return getSubtitleTranslationProgress() != null || isLiveSubtitleTranslationRunning() || isTranslatedTrackSelected();
    }

    public void stopTextSubtitleTranslation() {
        cancelTextSubtitleTranslation();
        restoreSelectedTranslatedTracks();
    }

    /** User-facing stop: also forgets any live carry-over restart. */
    public void stopTextSubtitleTranslationAndForgetLive() {
        if (liveTranslationCarry != null) liveTranslationCarry.textLanguage = null;
        pruneLiveTranslationCarry();
        stopTextSubtitleTranslation();
    }

    private void restoreSelectedTranslatedTracks() {
        SubtitleSelectionState selection = getSubtitleSelectionState();
        if (isTranslatedSelection(selection.activeSecondarySelection)) restoreOriginalSubtitle(selection.activeSecondarySelection, Track.ROLE_SECONDARY);
        if (isTranslatedSelection(selection.primarySelection)) restoreOriginalSubtitle(selection.primarySelection, Track.ROLE_PRIMARY);
    }

    public boolean isTranslatedTrackSelected() {
        SubtitleSelectionState selection = getSubtitleSelectionState();
        return isTranslatedSelection(selection.primarySelection) || isTranslatedSelection(selection.activeSecondarySelection);
    }

    private boolean isTranslatedSelection(@Nullable TrackSelectionOverride selection) {
        if (spec == null || engine == null || spec.getTranslatedSubtitles().isEmpty()) return false;
        Format format = TrackSelectionMatcher.getFormat(selection);
        if (format == null) return false;
        if (SubtitleTranslation.isTranslated(format.id)) return true;
        Uri uri = engine.getExternalSubtitleUri(selection);
        return uri != null && spec.getTranslatedSubtitles().stream().anyMatch(subtitle -> subtitle.uri.equals(uri));
    }

    private void rememberOriginalSubtitles() {
        if (spec == null || player == null) return;
        if (translatedTrackSpec != spec) {
            translatedTrackSpec = spec;
            originalPrimarySubtitle = null;
            originalSecondarySubtitle = null;
        }
        SubtitleSelectionState selection = getSubtitleSelectionState();
        TrackSelectionOverride primary = selection.primarySelection;
        TrackSelectionOverride secondary = selection.activeSecondarySelection;
        if (!isTranslatedSelection(primary)) originalPrimarySubtitle = primary == null ? null : TrackUtil.fromSelection(player.getCurrentTracks(), primary, Track.ROLE_PRIMARY);
        if (!isTranslatedSelection(secondary)) originalSecondarySubtitle = secondary == null ? null : TrackUtil.fromSelection(player.getCurrentTracks(), secondary, Track.ROLE_SECONDARY);
    }

    private void restoreOriginalSubtitle(TrackSelectionOverride translated, int role) {
        Track original = translatedTrackSpec != spec ? null : role == Track.ROLE_PRIMARY ? originalPrimarySubtitle : originalSecondarySubtitle;
        if (original != null && TrackUtil.findSelection(player, original) != null) {
            setTrack(original);
        } else {
            Track active = TrackUtil.fromSelection(player.getCurrentTracks(), translated, role);
            if (active != null) setTrack(active.toggle());
        }
    }

    private void cancelTextSubtitleTranslation() {
        translatedSubtitleSelectionGeneration++;
        subtitleTranslation.cancel();
        liveSubtitleTranslation.cancel();
    }

    public boolean hasAudioSubtitleSource() {
        return getAudioTranslationSource() != null;
    }

    public int getAudioSubtitleTranslationError() {
        return engine != null && hasAudioSubtitleSource() ? engine.getAudioSubtitleTranslationError() : R.string.audio_translation_pcm;
    }

    /** PCM status not known yet; speech translation may still start and wait for PCM. */
    public boolean isAudioSubtitleTranslationPending() {
        return engine != null && hasAudioSubtitleSource() && engine.isAudioSubtitleTranslationPending();
    }

    private boolean canRealtimeAudioTranslation() {
        return getAudioSubtitleTranslationError() == 0 || isAudioSubtitleTranslationPending();
    }

    public String getAudioTranslationTrackLanguage(AudioTranslationService service) {
        return player == null ? "" : service.trackLanguage(AudioTranslationService.selectedAudioLanguage(player.getCurrentTracks()));
    }

    public String getRememberedAudioTranslationLanguage(AudioTranslationService service) {
        if (audioLanguageChoice == null || player == null || !audioLanguageChoice.playbackId().equals(playbackId) || audioLanguageChoice.service() != service) return "";
        return audioLanguageChoice.track().equals(TrackSelectionUtil.getFirstSelectedTrack(player.getCurrentTracks(), C.TRACK_TYPE_AUDIO)) ? audioLanguageChoice.language() : "";
    }

    private record AudioLanguageChoice(String playbackId, TrackSelectionOverride track, AudioTranslationService service, String language) {
    }

    public boolean isAudioSubtitleTranslationEnabled() {
        return audioTranslationRun != null;
    }

    @Nullable
    public AudioTranslationService getActiveAudioTranslationService() {
        AudioTranslationRun run = audioTranslationRun;
        if (run == null) return null;
        Route route = run.routes.get(run.routeIndex);
        Integer active = route.prefetch() ? prefetchedAudioTranslation.activeRouteIndex() : null;
        return active == null ? route.service() : run.routes.get(active).service();
    }

    @Nullable
    public String getAudioTranslationTargetLanguage() {
        return audioTranslationRun == null ? null : audioTranslationRun.language;
    }

    public boolean setAudioTranslationTargetLanguage(String language) {
        AudioTranslationRun run = audioTranslationRun;
        if (run == null || !AudioTranslationService.TARGET_LANGUAGES.contains(language)) return false;
        if (run.language.equals(language)) return true;
        AudioTranslationSource source = getAudioTranslationSource();
        if (source == null) return false;
        List<Route> routes = run.routes.subList(run.routeIndex, run.routes.size());
        if (!run.initialSource.equals(source)) routes = routes.stream().map(source::resolveRoute).toList();
        return startAudioTranslation(source, routes, language);
    }

    public long getAudioSubtitleOffsetMs() {
        return audioSubtitleOffsetMs;
    }

    public void setAudioSubtitleOffsetMs(long offsetMs) {
        long limit = SubtitleOffsetUtil.MAX_AUDIO_TRANSLATION_OFFSET_MS;
        long offset = Math.max(-limit, Math.min(limit, offsetMs));
        if (audioSubtitleOffsetMs == offset) return;
        audioSubtitleOffsetMs = offset;
        prefetchedAudioTranslation.setSubtitleOffsetMs(audioSubtitleOffsetMs);
        AudioSubtitleTranslation realtime = getAudioSubtitleTranslation();
        if (realtime != null) realtime.setSubtitleOffsetMs(audioSubtitleOffsetMs);
    }

    private boolean isRealtimeAudioTranslationRunning() {
        AudioSubtitleTranslation translation = getAudioSubtitleTranslation();
        return translation != null && translation.isEnabled();
    }

    public boolean canPrefetchAudioTranslation() {
        return getPrefetchAudioTrack(player) != null;
    }

    @Nullable
    private TrackSelectionOverride getPrefetchAudioTrack(@Nullable Player source) {
        // Live audio has no future segments to prefetch; live channels
        // always take the realtime route (see captureLiveTranslationCarry).
        if (source == null || spec == null || (source == player && (timeshift.isActive() || isLive()))) return null;
        MediaItem item = source.getCurrentMediaItem();
        // Degraded: upstream resolves the track through the private
        // AudioClipReader.getPlaybackAudioTrack; the shim only has
        // supports(), so the selected audio track is taken directly
        // (5.9.3 flow), keeping upstream's custom-proxy exclusion.
        if (item == null || MediaItemFactory.hasCustomProxyConfiguration(item) || !AudioClipReader.supports(item) || ConcatenatingUrl.matches(item.localConfiguration.uri.toString())) return null;
        if (!HlsPlaybackTimeline.canRead(source, item)) return null;
        TrackSelectionOverride track = AudioTranslationService.selectedAudioTrack(source.getCurrentTracks());
        // Degraded: no MpvPlayer.isExternalAudioTrack on the NewTV2
        // AAR, so an external audio track cannot be excluded from
        // prefetch translation here; it is returned like an embedded
        // track and the clip reader decides downstream.
        return track;
    }

    @Nullable
    public AudioTranslationService getPreferredAudioTranslationService() {
        if (!hasAudioSubtitleSource()) return null;
        List<AudioTranslationService> services = getAudioTranslationServices(canPrefetchAudioTranslation(), canRealtimeAudioTranslation());
        return services.isEmpty() ? null : services.get(0);
    }

    public boolean isOpenAiPrefetchMissingSilero() {
        return canPrefetchAudioTranslation() && !prefetchedAudioTranslation.isSpeechDetectorAvailable() && AudioTranslationSetting.getOption(AudioTranslationService.OPENAI).isReady();
    }

    private List<AudioTranslationService> getAudioTranslationServices(boolean canPrefetch, boolean canRealtime) {
        // LOCAL only; see AudioTranslationSetting.getReadyServices.
        return AudioTranslationSetting.getReadyServices(canPrefetch, canRealtime);
    }

    public List<Route> getAudioTranslationRoutes(AudioTranslationService first, String sourceLanguage, String targetLanguage) {
        if (!hasAudioSubtitleSource()) return List.of();
        boolean canPrefetch = canPrefetchAudioTranslation();
        boolean canRealtime = canRealtimeAudioTranslation();
        List<AudioTranslationService> services = getAudioTranslationServices(canPrefetch, canRealtime);
        if (services.isEmpty() || services.get(0) != first) return List.of();
        return Route.forPlayback(services, canPrefetch, canRealtime, sourceLanguage, AudioTranslationService.selectedAudioLanguage(player.getCurrentTracks()), targetLanguage);
    }

    public boolean startAudioTranslation(List<Route> routes, String language) {
        if (routes.isEmpty() || (!routes.get(0).prefetch() && !AudioTranslationService.TARGET_LANGUAGES.contains(language))) return false;
        AudioTranslationSource source = getAudioTranslationSource();
        if (source == null || !startAudioTranslation(source, routes, language)) return false;
        if (liveTranslationCarry != null) liveTranslationCarry.audioRoutes = null;
        pruneLiveTranslationCarry();
        audioEpisodeTranslation = null;
        AudioTranslationRun run = Objects.requireNonNull(audioTranslationRun);
        autoSpeechManualStopKey = null;
        autoSpeechFailedKey = null;
        rememberAudioSourceLanguage(run.routes.get(run.routeIndex), source.track());
        if (run.routes.get(run.routeIndex).prefetch() && prefetchedAudioTranslation.isSpeechModuleMissing() && !isOpenAiPrefetchMissingSilero()) Notify.show(Notify.getMissingModuleMessage(RuntimeModule.SILERO));
        return true;
    }

    private void rememberAudioSourceLanguage(Route route, TrackSelectionOverride track) {
        if (route.prefetch() || route.service().sourceLanguages().isEmpty() || playbackId == null) return;
        audioLanguageChoice = new AudioLanguageChoice(playbackId, track, route.service(), route.sourceLanguage());
    }

    private boolean startAudioTranslation(AudioTranslationSource source, List<Route> routes, String language) {
        AudioTranslationRun previous = audioTranslationRun;
        AudioTranslationRun run = new AudioTranslationRun(source, List.copyOf(routes), language);
        audioTranslationRun = run;
        boolean started = startNextAudioRoute(run, source, 0);
        if (!started) audioTranslationRun = prefetchedAudioTranslation.isRunning() || isRealtimeAudioTranslationRunning() ? previous : null;
        else if (previous == null) onAudioSubtitleTranslationStarted();
        updateSubtitleOutputVisibility();
        return started;
    }

    private void onAudioSubtitleTranslationStarted() {
        cancelTextSubtitleTranslation();
        restoreSelectedTranslatedTracks();
    }

    private boolean startNextAudioRoute(AudioTranslationRun run, AudioTranslationSource source, int start) {
        for (int index = start; index < run.routes.size(); index++) if (startAudioRoute(run, source, index)) return true;
        return false;
    }

    private boolean startAudioRoute(AudioTranslationRun run, AudioTranslationSource source, int index) {
        Route route = run.routes.get(index);
        if (!route.prefetch() && !AudioTranslationService.TARGET_LANGUAGES.contains(run.language)) return false;
        if (!run.initialSource.equals(source)) route = source.resolveRoute(route);
        AudioTranslationService.Selection selection = AudioTranslationSetting.select(route.service(), route.sourceLanguage());
        if (selection == null) return false;
        run.routeIndex = index;
        AudioSubtitleTranslation.FailureListener failed = (error, tryNext) -> scheduleAudioTranslationFailure(run, index, tryNext ? index + 1 : C.INDEX_UNSET, error);
        if (route.prefetch()) return startPrefetchedAudioTranslation(run, source, index, selection);
        return startRealtimeAudioTranslation(selection.withTargetLanguage(run.language), failed);
    }

    private boolean startPrefetchedAudioTranslation(AudioTranslationRun run, AudioTranslationSource source, int index, AudioTranslationService.Selection selection) {
        if (!selection.service().supportsPrefetch() || !source.track().equals(getPrefetchAudioTrack(source.player()))) return false;
        var config = AudioTranslationSetting.prefetchConfig(selection);
        if (config.validate() != null) return false;
        PlaySpec sourceSpec = spec;
        MediaItem item = source.item();
        TrackSelectionOverride track = source.track();
        DataSource.Factory dataSource = ExoMediaSourceFactory.createDataSourceFactoryForMediaItem(item);
        BooleanSupplier current = () -> spec == sourceSpec && source.equals(getAudioTranslationSource());
        var routes = new ArrayList<PrefetchedAudioSubtitleTranslation.Route>();
        routes.add(new PrefetchedAudioSubtitleTranslation.Route(index, config, selection.sourceLanguage()));
        collectPrefetchedRoutes(run, source, index + 1, routes);
        Runnable stopped = () -> onPrefetchedAudioTranslationStopped(run, index);
        BiConsumer<Integer, Integer> failed = (last, error) -> scheduleAudioTranslationFailure(run, index, last == C.INDEX_UNSET ? C.INDEX_UNSET : last + 1, error);
        if (!prefetchedAudioTranslation.start(source.player(), item, dataSource, track, routes, run.language, current, liveSubtitleOverlay::show, stopped, failed)) return false;
        AudioSubtitleTranslation realtime = getAudioSubtitleTranslation();
        if (realtime != null) realtime.stop();
        return true;
    }

    private void collectPrefetchedRoutes(AudioTranslationRun run, AudioTranslationSource source, int start, List<PrefetchedAudioSubtitleTranslation.Route> routes) {
        for (int index = start; index < run.routes.size(); index++) {
            Route route = run.routes.get(index);
            if (!route.prefetch()) return;
            if (!run.initialSource.equals(source)) route = source.resolveRoute(route);
            var selection = AudioTranslationSetting.select(route.service(), route.sourceLanguage());
            if (selection == null || !selection.service().supportsPrefetch()) continue;
            var config = AudioTranslationSetting.prefetchConfig(selection);
            if (config.validate() == null) routes.add(new PrefetchedAudioSubtitleTranslation.Route(index, config, selection.sourceLanguage()));
        }
    }

    private boolean startRealtimeAudioTranslation(AudioTranslationService.Selection selection, AudioSubtitleTranslation.FailureListener failed) {
        if (!selection.service().supportsRealtime() || !canRealtimeAudioTranslation()) return false;
        List<String> languages = selection.service().sourceLanguages();
        if (!languages.isEmpty() && !languages.contains(selection.sourceLanguage())) return false;
        AudioSubtitleTranslation translation = getAudioSubtitleTranslation();
        if (translation == null) return false;
        translation.setSubtitleOffsetMs(audioSubtitleOffsetMs);
        translation.start(selection, liveSubtitleOverlay::show, failed);
        if (!translation.isEnabled()) return false;
        prefetchedAudioTranslation.cancel();
        return true;
    }

    private void scheduleAudioTranslationFailure(AudioTranslationRun run, int index, int nextIndex, int error) {
        AudioTranslationSource source = getAudioTranslationSource();
        App.post(() -> onAudioSubtitleTranslationFailed(run, source, index, nextIndex, error));
    }

    private void onPrefetchedAudioTranslationStopped(AudioTranslationRun run, int index) {
        if (isCurrentAudioRoute(run, index)) finishAudioTranslation();
    }

    private void onAudioSubtitleTranslationFailed(AudioTranslationRun run, @Nullable AudioTranslationSource source, int index, int nextIndex, int error) {
        if (!isCurrentAudioRoute(run, index)) return;
        // An auto-started run that failed must not be retried by the
        // next tracks/state event on the same playback; the error
        // toast below already told the user why. A new playback (or a
        // manual start) may try again.
        if (autoSpeechRun) autoSpeechFailedKey = autoSpeechKey();
        boolean currentSource = Objects.equals(source, getAudioTranslationSource());
        if (nextIndex != C.INDEX_UNSET && currentSource && source != null && source.player() == run.initialSource.player() && startNextAudioRoute(run, source, nextIndex)) return;
        finishAudioTranslation();
        if (currentSource) Notify.show(error);
    }

    private boolean isCurrentAudioRoute(AudioTranslationRun run, int index) {
        return audioTranslationRun == run && run.routeIndex == index;
    }

    @Nullable
    private AudioTranslationSource getAudioTranslationSource() {
        if (player == null || player.getPlaybackState() == Player.STATE_IDLE || player.getPlaybackState() == Player.STATE_ENDED) return null;
        MediaItem item = player.getCurrentMediaItem();
        TrackSelectionOverride track = TrackSelectionUtil.getFirstSelectedTrack(player.getCurrentTracks(), C.TRACK_TYPE_AUDIO);
        return item == null || track == null ? null : new AudioTranslationSource(player, playbackAttempt, item, track);
    }

    private record AudioTranslationSource(Player player, long attempt, MediaItem item, TrackSelectionOverride track) {

        private Route resolveRoute(Route route) {
            String language = track.mediaTrackGroup.getFormat(track.trackIndices.get(0)).language;
            return Route.resolve(route.service(), route.prefetch(), language);
        }

        private boolean isTrackChangeOf(AudioTranslationSource previous) {
            return player == previous.player && attempt == previous.attempt && item.equals(previous.item) && !track.equals(previous.track);
        }
    }

    private static final class AudioTranslationRun {

        private final AudioTranslationSource initialSource;
        private final List<Route> routes;
        private final String language;
        private int routeIndex;

        private AudioTranslationRun(AudioTranslationSource initialSource, List<Route> routes, String language) {
            this.initialSource = initialSource;
            this.routes = routes;
            this.language = language;
        }
    }

    private record AudioEpisodeTranslation(PlaySpec spec, MediaItem item, List<Route> routes, String language) {}

    private void rememberAudioTranslationForEpisode() {
        AudioTranslationRun run = audioTranslationRun;
        if (spec == null || run == null || !run.routes.get(run.routeIndex).prefetch()) return;
        audioEpisodeTranslation = new AudioEpisodeTranslation(spec, run.initialSource.item(), run.routes, run.language);
    }

    private void resumeAudioTranslationForEpisode() {
        AudioEpisodeTranslation episode = audioEpisodeTranslation;
        if (episode == null || spec == null || spec == episode.spec()) return;
        if (!TextUtils.equals(spec.getKey(), episode.spec().getKey())) {
            audioEpisodeTranslation = null;
            return;
        }
        if (player.getPlaybackState() != Player.STATE_READY) return;
        AudioTranslationSource source = getAudioTranslationSource();
        if (source == null || source.item() == episode.item()) return;
        audioEpisodeTranslation = null;
        List<Route> routes = episode.routes().stream().map(source::resolveRoute).toList();
        if (!startAudioTranslation(source, routes, episode.language())) Notify.show(R.string.content_translation_failed);
    }

    @Nullable
    private AudioSubtitleTranslation getAudioSubtitleTranslation() {
        return engine == null ? null : engine.getAudioSubtitleTranslation();
    }

    public void stopAudioSubtitleTranslation() {
        autoSpeechRun = false;
        boolean active = isAudioSubtitleTranslationEnabled();
        boolean hadOverlayText = liveSubtitleOverlay.hasText();
        audioEpisodeTranslation = null;
        audioTranslationRun = null;
        prefetchedAudioTranslation.cancel();
        AudioSubtitleTranslation translation = getAudioSubtitleTranslation();
        if (translation != null) translation.stop();
        // The engine session normally clears the overlay itself, but
        // it may already be gone (engine replaced / native route /
        // prefetch session null); never leave the last translated
        // line or an LLM result that lands after the stop on screen.
        // Closing the session bumps its generation, so an in-flight
        // backend call cannot publish after this clear.
        liveSubtitleOverlay.show("");
        if (active || hadOverlayText) updateSubtitleOutputVisibility();
    }

    /** User-facing stop: also forgets any live carry-over restart. */
    public void stopAudioSubtitleTranslationAndForgetLive() {
        // One truth for both switches: turning translation off from
        // the playback bar (or the track dialog) writes the same
        // LOCAL_enabled setting the settings page switch reads, so
        // settings shows off too and the next video/channel does not
        // auto-start again behind the user's back (which re-showed
        // the "local recognition, large-model translation" notice
        // after an explicit off). Turning it back on from either
        // place stores an explicit true again.
        AudioTranslationSetting.putEnabled(AudioTranslationService.LOCAL, false);
        autoSpeechManualStopKey = autoSpeechKey();
        // An explicit off is not a missing-condition state: do not
        // nag "not enabled yet" on the next playback just because a
        // language pack is installed.
        autoSpeechNotices.add(R.string.local_speech_auto_not_enabled);
        if (liveTranslationCarry != null) liveTranslationCarry.audioRoutes = null;
        pruneLiveTranslationCarry();
        stopAudioSubtitleTranslation();
    }

    /**
     * One-tap on/off for local speech translation from the playback
     * control bar (VOD and live). Turning off stops recognition,
     * clears the overlay and writes the settings switch off too;
     * turning on re-enables it in settings, so the button and the
     * settings switch stay in sync, then starts through the same
     * checks as auto-start (language pack, Exo PCM).
     * Returns whether translation is running after the tap.
     */
    public boolean toggleLocalSpeechTranslation() {
        if (isAudioSubtitleTranslationEnabled()) {
            stopAudioSubtitleTranslationAndForgetLive();
            Notify.show(R.string.local_speech_stopped);
            return false;
        }
        AudioTranslationSetting.putEnabled(AudioTranslationService.LOCAL, true);
        autoSpeechManualStopKey = null;
        autoSpeechFailedKey = null;
        // Always give feedback for a manual tap, even if the
        // once-per-session auto-start notices already fired.
        autoSpeechNotices.remove(R.string.local_speech_auto_started);
        autoSpeechNotices.remove(R.string.local_speech_auto_started_llm);
        autoSpeechNotices.remove(R.string.local_speech_auto_pack_missing);
        attemptAutoLocalSpeech();
        return isAudioSubtitleTranslationEnabled();
    }

    /**
     * Switch the recognition language pack from the playback bar.
     * Writes the same setting the settings page reads; a running
     * session restarts recognition with the new pack at once, and
     * a pack that is not downloaded yet stops the old session and
     * prompts to download it in settings instead of silently
     * keeping the previous language. Returns whether the new pack
     * is installed.
     */
    public boolean switchLocalSpeechLanguagePack(String pack) {
        if (pack == null || !AudioTranslationSetting.SOURCE_LANGUAGE_PACKS.contains(pack)) return AudioTranslationSetting.isLocalSpeechPackInstalled();
        boolean wasRunning = isAudioSubtitleTranslationEnabled();
        AudioTranslationSetting.putSourceLanguagePack(pack);
        autoSpeechManualStopKey = null;
        autoSpeechFailedKey = null;
        autoSpeechNotices.remove(R.string.local_speech_auto_pack_missing);
        if (wasRunning) stopAudioSubtitleTranslation();
        if (!AudioTranslationSetting.isLocalSpeechPackInstalled()) {
            Notify.show(R.string.local_speech_auto_pack_missing);
            return false;
        }
        if (wasRunning || AudioTranslationSetting.isLocalSpeechEnabled()) attemptAutoLocalSpeech();
        return true;
    }

    /**
     * Live subtitle translation carry-over. Channel zaps, line switches
     * and refreshes all funnel through prepareForReplacement(), engine
     * replacement, or a player error, each of which cancels subtitle
     * translation; without this the user would have to re-enable
     * translation on every channel. The active realtime-audio routes
     * (prefetch routes are converted: live has no future audio) and/or
     * the live text-translation language are remembered briefly and
     * restarted once the next live channel reaches STATE_READY with a
     * usable track. A manual stop, expiry, or VOD playback drops it.
     */
    private static final class LiveTranslationCarry {

        private static final long TTL_MS = 120_000;

        @Nullable private List<Route> audioRoutes;
        @Nullable private String audioLanguage;
        @Nullable private String textLanguage;
        private final long expiresAtMs = SystemClock.elapsedRealtime() + TTL_MS;

        private boolean isEmpty() {
            return audioRoutes == null && textLanguage == null;
        }

        private boolean isExpired() {
            return SystemClock.elapsedRealtime() >= expiresAtMs;
        }
    }

    private void captureLiveTranslationCarry() {
        AudioTranslationRun run = audioTranslationRun;
        // Text (subtitle) translation carry-over was removed with
        // subtitle translation; only local speech routes carry over.
        if (run == null) return;
        LiveTranslationCarry carry = new LiveTranslationCarry();
        if (run != null) {
            List<Route> routes = new ArrayList<>();
            for (Route route : run.routes.subList(run.routeIndex, run.routes.size())) {
                if (!route.service().isLocal()) continue;
                if (routes.stream().anyMatch(existing -> existing.service() == route.service())) continue;
                routes.add(new Route(route.service(), false, route.sourceLanguage()));
            }
            if (!routes.isEmpty()) {
                carry.audioRoutes = List.copyOf(routes);
                carry.audioLanguage = run.language;
            }
        }
        if (!carry.isEmpty()) liveTranslationCarry = carry;
    }

    private void clearLiveTranslationCarry() {
        liveTranslationCarry = null;
        App.removeCallbacks(liveTranslationRestart);
    }

    private void pruneLiveTranslationCarry() {
        if (liveTranslationCarry != null && liveTranslationCarry.isEmpty()) clearLiveTranslationCarry();
    }

    private boolean isLiveTranslationContext() {
        if (isLive() || timeshift.isActive()) return true;
        // Some live sources (RTSP, progressive streams) never report a
        // live timeline; LiveActivity still marks them TV_CHANNEL.
        return spec != null && spec.getMetadata() != null && spec.getMetadata().mediaType != null && spec.getMetadata().mediaType == MediaMetadata.MEDIA_TYPE_TV_CHANNEL;
    }

    private String autoSpeechKey() {
        return playbackId + "|" + playbackAttempt + "|" + (spec == null ? "" : String.valueOf(spec.getKey()));
    }

    private void notifyAutoSpeech(int message) {
        if (autoSpeechNotices.add(message)) Notify.show(message);
    }

    /**
     * The audio track / PCM format may not be known at the first
     * STATE_READY (especially live). Retry briefly instead of
     * depending on a later tracks/state event that may never come;
     * capped so a trackless or never-configuring stream cannot
     * poll forever.
     */
    private void scheduleAutoSpeechRetry(String key, boolean notifyOnExhaust) {
        if (!key.equals(autoSpeechRetryKey)) {
            autoSpeechRetryKey = key;
            autoSpeechRetries = 0;
        }
        if (autoSpeechRetryScheduled) return;
        if (++autoSpeechRetries > 30) {
            if (notifyOnExhaust) notifyAutoSpeech(R.string.audio_translation_pcm);
            return;
        }
        autoSpeechRetryScheduled = true;
        App.post(() -> {
            autoSpeechRetryScheduled = false;
            attemptAutoLocalSpeech();
        }, 1_000);
    }

    /**
     * Settings-driven auto-start for local speech subtitles.
     *
     * <p>Enabling recognition in settings (and downloading the
     * language pack) is the opt-in: VOD and live playback then start
     * recognition by themselves at STATE_READY / when the audio
     * track appears, with no manual step in the track dialog. When a
     * condition is missing the playback screen says which one
     * (not enabled, pack not downloaded, mpv/passthrough/tunneling
     * has no PCM, backend not configured) instead of silently
     * showing nothing; each notice is shown once per session and
     * re-armed after a successful start. A backend that is off or
     * unconfigured still starts recognition and shows the recognized
     * original text.
     */
    private void attemptAutoLocalSpeech() {
        // Reverse sync: the settings switch is the same truth, so
        // turning it off there (and saving) stops a session that is
        // still running when playback resumes, instead of the
        // bottom bar and overlay staying on behind the setting.
        if (isAudioSubtitleTranslationEnabled() && !AudioTranslationSetting.isLocalSpeechEnabled()) {
            if (liveTranslationCarry != null) liveTranslationCarry.audioRoutes = null;
            pruneLiveTranslationCarry();
            stopAudioSubtitleTranslation();
            return;
        }
        // Native owns the channel: its audio never reaches the
        // Exo renderer the speech capture taps, so auto-start
        // would only poll, fail and mark the channel suppressed.
        if (nativeActive) return;
        if (player == null || engine == null || spec == null) return;
        if (player.getPlaybackState() != Player.STATE_READY || !player.getPlayWhenReady()) {
            // Not ready yet (bindPlayerView / play() can fire before
            // STATE_READY, and live buffering can outlast the tracks
            // event). Poll briefly instead of silently giving up;
            // the retry cap keeps a paused/never-ready stream from
            // polling forever, and play() re-triggers after that.
            if (AudioTranslationSetting.isLocalSpeechEnabled()
                    && AudioTranslationSetting.isLocalSpeechPackInstalled()
                    && !isAudioSubtitleTranslationEnabled()) {
                scheduleAutoSpeechRetry(autoSpeechKey(), false);
            }
            return;
        }
        if (isAudioSubtitleTranslationEnabled()) return;
        String key = autoSpeechKey();
        if (key.equals(autoSpeechManualStopKey) || key.equals(autoSpeechFailedKey)) return;
        if (!AudioTranslationSetting.isLocalSpeechEnabled()) {
            // Only prompt when a downloaded pack shows the user
            // meant to use this; never nag untouched installs.
            if (AudioTranslationSetting.isLocalSpeechPackInstalled()) notifyAutoSpeech(R.string.local_speech_auto_not_enabled);
            return;
        }
        if (!AudioTranslationSetting.isLocalSpeechPackInstalled()) {
            notifyAutoSpeech(R.string.local_speech_auto_pack_missing);
            return;
        }
        if (getAudioTranslationSource() == null) {
            scheduleAutoSpeechRetry(key, true); // audio track not selected yet; say so if it never appears
            return;
        }
        if (!canRealtimeAudioTranslation()) {
            if (isAudioSubtitleTranslationPending()) {
                scheduleAutoSpeechRetry(key, true); // PCM format not known yet
                return;
            }
            int error = getAudioSubtitleTranslationError();
            notifyAutoSpeech(error != 0 ? error : R.string.audio_translation_pcm);
            return;
        }
        String target = AudioTranslationSetting.getTargetLanguage();
        if (!AudioTranslationService.TARGET_LANGUAGES.contains(target)) target = "zh-TW";
        List<Route> routes = getAudioTranslationRoutes(AudioTranslationService.LOCAL, "", target);
        if (routes.isEmpty() || !startAudioTranslation(routes, target)) {
            notifyAutoSpeech(R.string.audio_translation_start_failed);
            return;
        }
        autoSpeechRun = true;
        autoSpeechRetryKey = null;
        autoSpeechRetries = 0;
        // Conditions are met now; re-arm the missing-condition
        // notices so a later regression is reported again. The
        // backend/started notices stay once-per-session.
        autoSpeechNotices.remove(R.string.local_speech_auto_not_enabled);
        autoSpeechNotices.remove(R.string.local_speech_auto_pack_missing);
        autoSpeechNotices.remove(R.string.audio_translation_mpv_runtime);
        autoSpeechNotices.remove(R.string.audio_translation_passthrough);
        autoSpeechNotices.remove(R.string.audio_translation_tunneling);
        autoSpeechNotices.remove(R.string.audio_translation_pcm);
        autoSpeechNotices.remove(R.string.audio_translation_start_failed);
        if (AudioTranslationSetting.isTranslationBackendConfigured()) autoSpeechNotices.remove(R.string.local_speech_auto_backend_missing);
        else notifyAutoSpeech(R.string.local_speech_auto_backend_missing);
        // Name the selected backend in the started notice so the
        // user can tell the large-model backend really is the one
        // translating (recognition itself is always the local pack).
        notifyAutoSpeech(AudioTranslationSetting.BACKEND_LLM.equals(AudioTranslationSetting.getTranslationBackend())
                && AudioTranslationSetting.isTranslationBackendConfigured()
                ? R.string.local_speech_auto_started_llm
                : R.string.local_speech_auto_started);
    }

    private void attemptLiveTranslationRestart() {
        LiveTranslationCarry carry = liveTranslationCarry;
        if (carry == null) return;
        if (carry.isExpired() || player == null || engine == null || spec == null) {
            clearLiveTranslationCarry();
            return;
        }
        if (player.getPlaybackState() != Player.STATE_READY) return;
        if (!isLiveTranslationContext()) {
            clearLiveTranslationCarry();
            return;
        }
        boolean pending = false;
        if (carry.audioRoutes != null) {
            if (carry.audioLanguage == null) {
                carry.audioRoutes = null;
            } else if (isAudioSubtitleTranslationEnabled()) {
                carry.audioRoutes = null;
            } else {
                AudioTranslationSource source = getAudioTranslationSource();
                if (source == null || !canRealtimeAudioTranslation()) {
                    // Audio track not selected yet, or PCM capture not
                    // ready on the new channel/engine; retry shortly.
                    pending = true;
                } else {
                    List<Route> routes = carry.audioRoutes.stream().map(source::resolveRoute).toList();
                    if (startAudioTranslation(source, routes, carry.audioLanguage)) carry.audioRoutes = null;
                    else pending = true;
                }
            }
        }
        if (carry.textLanguage != null) {
            if (isLiveSubtitleTranslationRunning()) {
                carry.textLanguage = null;
            } else if (!restartLiveTextTranslation(carry.textLanguage)) {
                // No selected text track on this channel (yet); keep
                // the carry so a later zap within the TTL can resume.
                pending = true;
            } else {
                carry.textLanguage = null;
            }
        }
        pruneLiveTranslationCarry();
        if (pending && liveTranslationCarry != null) App.post(liveTranslationRestart, 1_000);
    }

    private boolean restartLiveTextTranslation(String language) {
        SubtitleTranslationScope scope = getSubtitleTranslationScope();
        SubtitleTranslationTarget target = scope == null ? null : scope.getTarget();
        SubtitleTranslationTrack track = target == null ? null : target.track();
        if (track == null || !track.live() || track.isLiveBitmap()) return false;
        return startLiveSubtitleTranslation(scope, track, language);
    }

    private void onAudioTranslationTrackChanged() {
        AudioTranslationRun run = audioTranslationRun;
        if (run == null || !run.routes.get(run.routeIndex).prefetch()) return;
        AudioTranslationSource source = getAudioTranslationSource();
        if (source == null || !source.isTrackChangeOf(run.initialSource)) return;
        List<Route> routes = run.routes.subList(run.routeIndex, run.routes.size()).stream().map(source::resolveRoute).toList();
        if (!startAudioTranslation(source, routes, run.language)) stopAudioSubtitleTranslation();
    }

    private void cancelAudioTranslationForSourceChange() {
        prefetchedAudioTranslation.cancel();
        prefetchedAudioTranslation.resetCueIndex();
        if (!isRealtimeAudioTranslationRunning()) finishAudioTranslation();
    }

    private void finishAudioTranslation() {
        if (!isAudioSubtitleTranslationEnabled()) return;
        autoSpeechRun = false;
        audioTranslationRun = null;
        updateSubtitleOutputVisibility();
    }

    public boolean isLiveSubtitleTranslationRunning() {
        return liveSubtitleTranslation.isRunning();
    }

    @Nullable
    public String getLiveSubtitleTranslationLanguage() {
        return liveSubtitleTranslation.getLanguage();
    }

    public boolean setLiveSubtitleTranslationLanguage(String language) {
        return liveSubtitleTranslation.setLanguage(language);
    }

    public boolean startLiveSubtitleTranslation(SubtitleTranslationScope scope, SubtitleTranslationTrack track, String language) {
        if (SUBTITLE_TRANSLATION_REMOVED) return false; // Subtitle translation removed; local speech only.
        if (!track.live() || track.isLiveBitmap() || !scope.tracks().contains(track) || !isCurrentLiveTranslationTrack(scope, track)) return false;
        LiveTextTranslation source = new LiveTextTranslation(track.selection());
        boolean started = liveSubtitleTranslation.start(language, () -> isCurrentLiveTranslationTrack(scope, track), source::getText, source::remainingCueMs, source::currentDialogue, liveSubtitleOverlay::show, source::start, source::stop);
        if (started && liveTranslationCarry != null) {
            liveTranslationCarry.textLanguage = null;
            pruneLiveTranslationCarry();
        }
        return started;
    }

    public boolean startLiveBitmapSubtitleTranslation(SubtitleTranslationScope scope, SubtitleTranslationTrack track, OcrRuntime.Model model, String language) {
        if (SUBTITLE_TRANSLATION_REMOVED) return false; // Subtitle translation removed; local speech only.
        if (!track.isLiveBitmap() || !scope.tracks().contains(track) || !isCurrentLiveTranslationTrack(scope, track)) return false;
        LiveBitmapTranslation source = new LiveBitmapTranslation(track, model);
        boolean started = liveSubtitleTranslation.start(language, () -> isCurrentTranslationTrack(scope, track), source::getText, source::show, source::start, source::stop);
        if (!started) source.ocr.close();
        return started;
    }

    private boolean isCurrentLiveTranslationTrack(SubtitleTranslationScope scope, SubtitleTranslationTrack track) {
        return isCurrentTranslationTrack(scope, track) && engine.getSubtitleLiveOutput(track.selection()) == track.liveOutput();
    }

    private void replaceWithLiveSubtitleTranslation() {
        translatedSubtitleSelectionGeneration++;
        stopAudioSubtitleTranslation();
        subtitleTranslation.cancel();
        updateSubtitleOutputVisibility();
    }

    private void updateSubtitleOutputVisibility() {
        if (engine == null) return;
        if (isAudioSubtitleTranslationEnabled() || (isLiveSubtitleTranslationRunning() && liveBitmapTranslation == null)) {
            engine.setSubtitleOutputVisibility(false, false);
            return;
        }
        if (liveBitmapTranslation != null && isLiveSubtitleTranslationRunning()) {
            boolean showOriginal = !liveSubtitleOverlay.hasText();
            boolean secondary = liveBitmapTranslation.track.secondary();
            engine.setSubtitleOutputVisibility(showOriginal || secondary, showOriginal || !secondary);
            return;
        }
        SubtitleSelectionState selection = getSubtitleSelectionState();
        boolean primaryTranslated = isTranslatedSelection(selection.primarySelection);
        boolean secondaryTranslated = isTranslatedSelection(selection.activeSecondarySelection);
        boolean showingOriginal = !primaryTranslated && !secondaryTranslated;
        engine.setSubtitleOutputVisibility(showingOriginal || primaryTranslated, showingOriginal || secondaryTranslated);
    }

    private boolean isCurrentTranslationScope(SubtitleTranslationScope scope) {
        return subtitleSelectionRevision == scope.selectionRevision() && isCurrentTranslationMedia(scope);
    }

    private boolean isCurrentTranslationMedia(SubtitleTranslationScope scope) {
        if (parseJob != null || player != scope.player() || spec != scope.spec() || !Objects.equals(playbackId, scope.playbackId()) || playbackAttempt != scope.attempt()) return false;
        MediaItem item = player.getCurrentMediaItem();
        return item != null && item.localConfiguration != null && item.mediaId.equals(scope.item().mediaId) && item.localConfiguration.uri.equals(scope.item().localConfiguration.uri);
    }

    private boolean isCurrentTranslationTrack(SubtitleTranslationScope scope, SubtitleTranslationTrack track) {
        if (!isCurrentTranslationScope(scope)) return false;
        SubtitleSelectionState selection = getSubtitleSelectionState();
        return track.secondary() ? selection.isActiveSecondary(track.selection()) : selection.isPrimary(track.selection());
    }

    private void advanceSubtitleSelectionRevision() {
        subtitleSelectionRevision++;
        manualSubtitleAdditions.clear();
    }

    private void invalidateSubtitleTranslationSelection() {
        advanceSubtitleSelectionRevision();
        cancelTextSubtitleTranslation();
    }

    private void onSubtitleSourceChanged() {
        subtitleTranslation.cancelIfStale();
        liveSubtitleTranslation.cancelIfStale();
        updateSubtitleOutputVisibility();
    }

    private SubtitleTranslation.PublishResult publishTranslatedSubtitle(SubtitleTranslationScope scope, SubtitleTranslation.Source origin, @Nullable MediaItem.SubtitleConfiguration source, MediaItem.SubtitleConfiguration translated, String language, int role) {
        if (!isCurrentTranslationScope(scope) || !canAddTranslatedSubtitle()) return SubtitleTranslation.PublishResult.REJECTED;
        PlaySpec current = scope.spec();
        PendingSubtitlePublication publication = new PendingSubtitlePublication(scope, origin, source, language, role, translatedSubtitleSelectionGeneration);
        MediaItem.SubtitleConfiguration existing = findPublishedSubtitle(current, translated.id);
        if (existing != null) return reusePublishedSubtitle(existing, publication);
        if (pendingSubtitlePublications.replacePending(translated.id, publication)) return SubtitleTranslation.PublishResult.PENDING;
        rememberOriginalSubtitles();
        return pendingSubtitlePublications.add(translated, false, publication, engine::addSubtitleTrack, this::completeSubtitlePublication) ? SubtitleTranslation.PublishResult.PENDING : SubtitleTranslation.PublishResult.REJECTED;
    }

    private SubtitleTranslation.PublishResult reusePublishedSubtitle(MediaItem.SubtitleConfiguration translated, PendingSubtitlePublication publication) {
        int role = publication.role();
        Track track = findTranslatedSubtitle(translated, role == C.INDEX_UNSET ? Track.ROLE_PRIMARY : role);
        if (track == null) return SubtitleTranslation.PublishResult.REJECTED;
        rememberPublishedSubtitle(publication, translated);
        if (role != C.INDEX_UNSET) setTrack(track);
        return SubtitleTranslation.PublishResult.ALREADY_PRESENT;
    }

    private void completeSubtitlePublication(MediaItem.SubtitleConfiguration translated, PendingSubtitlePublication publication, @Nullable TrackSelectionOverride selection, boolean currentMedia) {
        SubtitleTranslationScope scope = publication.scope();
        boolean currentSelection = currentMedia && isCurrentSubtitlePublicationSelection(publication);
        if (selection == null) {
            rejectSubtitlePublication(translated.uri, currentSelection);
            return;
        }
        if (!currentMedia) return;
        scope.spec().addTranslatedSubtitle(translated);
        rememberPublishedSubtitle(publication, translated);
        if (!currentSelection) return;
        subtitleTranslation.onPlaybackPublicationCompleted(true);
        if (publication.role() == C.INDEX_UNSET) return;
        Track track = TrackUtil.fromSelection(player.getCurrentTracks(), selection, publication.role());
        if (track != null) setTrack(track);
    }

    private void rejectSubtitlePublication(Uri uri, boolean currentSelection) {
        if (!ownsSubtitlePublication(uri)) subtitleTranslation.releasePlaybackPublication(uri);
        if (currentSelection && player.getPlayerError() == null) subtitleTranslation.onPlaybackPublicationCompleted(false);
    }

    private boolean isCurrentSubtitlePublicationSelection(PendingSubtitlePublication publication) {
        return publication.generation() == translatedSubtitleSelectionGeneration && subtitleSelectionRevision == publication.scope().selectionRevision() && player.getPlaybackState() != Player.STATE_ENDED;
    }

    private boolean ownsSubtitlePublication(Uri uri) {
        if (spec != null && spec.getTranslatedSubtitles().stream().anyMatch(track -> track.uri.equals(uri))) return true;
        return pendingSubtitlePublications.getPendingSubtitles().stream().anyMatch(track -> track.uri.equals(uri));
    }

    private void retainSubtitlePublications() {
        List<MediaItem.SubtitleConfiguration> retained = new ArrayList<>(spec.getTranslatedSubtitles());
        retained.addAll(pendingSubtitlePublications.getPendingSubtitles());
        subtitleTranslation.retainPublications(retained);
    }

    private void rememberPublishedSubtitle(PendingSubtitlePublication publication, MediaItem.SubtitleConfiguration translated) {
        PlaySpec spec = publication.scope().spec();
        if (publication.source() != null) spec.keepSubtitleSource(publication.source());
        spec.rememberSubtitleTranslation(publication.origin(), publication.language(), translated);
    }

    @Nullable
    private MediaItem.SubtitleConfiguration findPublishedSubtitle(PlaySpec spec, String id) {
        return spec.getTranslatedSubtitles().stream().filter(track -> id.equals(track.id)).findFirst().orElse(null);
    }

    public boolean canReuseSubtitle(SubtitleTranslationScope scope, SubtitleTranslationTarget target, String language) {
        return getReusableSubtitle(scope, target, language) != null;
    }

    public boolean selectReusableSubtitle(SubtitleTranslationScope scope, SubtitleTranslationTarget target, String language) {
        if (SUBTITLE_TRANSLATION_REMOVED) return false; // Translated-track reuse removed with subtitle translation.
        Track track = getReusableSubtitle(scope, target, language);
        if (track == null) return false;
        stopAudioSubtitleTranslation();
        setTrack(track);
        return true;
    }

    @Nullable
    private Track getReusableSubtitle(SubtitleTranslationScope scope, SubtitleTranslationTarget target, String language) {
        if (!isCurrentTranslationScope(scope)) return null;
        SubtitleTranslation.Source source = target.origin(scope);
        if (source == null) return null;
        MediaItem.SubtitleConfiguration translated = scope.spec().getSubtitleTranslation(source, language);
        return translated == null ? null : findTranslatedSubtitle(translated, target.role());
    }

    @Nullable
    private Track findTranslatedSubtitle(MediaItem.SubtitleConfiguration subtitle, int role) {
        Tracks tracks = player.getCurrentTracks();
        TrackSelectionOverride selection = TrackSelectionMatcher.findExternalSubtitle(tracks, subtitle.uri, engine::getExternalSubtitleUri);
        return selection == null ? null : TrackUtil.fromSelection(tracks, selection, role);
    }

    public void startWholeSubtitleTranslation(SubtitleTranslationScope scope, SubtitleTranslationTarget target, @Nullable OcrRuntime.Model model, String language, String label) {
        if (target.source() != null) startSubtitleTranslation(scope, target.source(), language, label, target.role());
        else if (target.track() != null) startEmbeddedSubtitleTranslation(scope, target.track(), model, language, label, target.role());
    }

    private boolean canAddTranslatedSubtitle() {
        return !timeshift.isActive() && engine.getSubtitleAdditionSupport(false) == PlayerEngine.SideloadedSubtitleSupport.DYNAMIC_ADDITION;
    }

    public record SubtitleTranslationTrack(TrackSelectionOverride selection, boolean secondary, @Nullable Uri sidecar, @Nullable SubtitleTranslation.EmbeddedSource embedded, LiveOutput liveOutput) {

        public boolean isBitmap() {
            return embedded != null && embedded.isBitmap();
        }

        public boolean live() {
            return liveOutput != LiveOutput.NONE;
        }

        public boolean isLiveBitmap() {
            return liveOutput == LiveOutput.BITMAP;
        }
    }

    public record SubtitleTranslationTarget(@Nullable SubtitleTranslationTrack track, @Nullable MediaItem.SubtitleConfiguration source) {

        private int role() {
            return track != null && track.secondary() ? Track.ROLE_SECONDARY : Track.ROLE_PRIMARY;
        }

        @Nullable
        private SubtitleTranslation.Source origin(SubtitleTranslationScope scope) {
            if (source != null) return new SubtitleTranslation.Source(source.uri, null);
            if (track != null && track.embedded() != null) return new SubtitleTranslation.Source(scope.item().localConfiguration.uri, track.embedded());
            return track == null || track.sidecar() == null ? null : new SubtitleTranslation.Source(track.sidecar(), null);
        }
    }

    public record SubtitleTranslationScope(MediaItem item, PlaySpec spec, Player player, String playbackId, long attempt, long selectionRevision, List<MediaItem.SubtitleConfiguration> sources, List<SubtitleTranslationTrack> tracks, List<MediaItem.SubtitleConfiguration> translated) {

        @Nullable
        public SubtitleTranslationTarget getTarget() {
            if (tracks.isEmpty()) return sources.size() == 1 ? new SubtitleTranslationTarget(null, sources.get(0)) : null;
            SubtitleTranslationTrack track = tracks.get(0);
            MediaItem.SubtitleConfiguration source = sources.stream().filter(item -> item.uri.equals(track.sidecar())).findFirst().orElse(null);
            return new SubtitleTranslationTarget(track, source);
        }
    }

    public boolean selectChapter(MediaChapter chapter) {
        return engine != null && engine.selectChapter(chapter);
    }

    public void selectEdition(MediaEdition edition) {
        if (engine != null) engine.selectEdition(edition);
    }

    public DanmakuConfig getDanmakuConfig() {
        return DanmakuSetting.getConfig().buildUpon().setTimeOffsetMs(danmakuTimeOffsetMs).build();
    }

    public void setDanmakuConfig(DanmakuConfig config) {
        danmakuTimeOffsetMs = config.timeOffsetMs;
        callback.onDanmakuConfigChanged(config);
    }

    public void setDanmakuEnabled(boolean enabled) {
        if (danmakuEnabled == enabled) return;
        danmakuEnabled = enabled;
        callback.onDanmakuEnabledChanged(danmakuEnabled);
    }

    public void applySubtitleStyle() {
        if (engine != null) engine.applySubtitleStyle();
        liveSubtitleOverlay.applyStyle();
    }

    public SubtitleSelectionState getSubtitleSelectionState() {
        return engine == null ? SubtitleSelectionState.EMPTY : engine.getSubtitleSelectionState();
    }

    public SubtitleContent getSubtitleContent(TrackSelectionOverride selection) {
        return engine == null ? SubtitleContent.UNSUPPORTED : engine.getSubtitleContent(selection);
    }

    public boolean canRetrySubtitleContent(Format format) {
        return engine != null && engine.canRetrySubtitleContent(format);
    }

    public void retrySubtitleContent(Format format) {
        if (engine != null) engine.retrySubtitleContent(format);
    }

    public void setSubtitleContentEnabled(boolean enabled) {
        if (engine != null) engine.setSubtitleContentEnabled(enabled);
    }

    public boolean supportsSubtitleTranscript() {
        return engine != null && engine.supportsSubtitleTranscript();
    }

    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        if (!applySecondarySubtitle(selection, false)) return;
        if (selection == null) {
            Track.delete(getKey(), C.TRACK_TYPE_TEXT, Track.ROLE_SECONDARY);
            return;
        }
        Track track = TrackUtil.fromSelection(player.getCurrentTracks(), selection, Track.ROLE_SECONDARY);
        if (track != null) track.key(getKey()).save();
    }

    public void sendDanmaku(String text) {
        callback.onDanmakuSent(text);
    }

    public float setSpeed(float speed) {
        if (!applySpeed(speed)) return getSpeed();
        speedOverride.clear();
        float applied = getSpeed();
        MediaItem item = player.getCurrentMediaItem();
        if (item != null && !isEmpty() && item.mediaId.equals(getKey()) && !isLive()) callback.onSpeedChanged(applied);
        return applied;
    }

    private boolean applySpeed(float speed) {
        if (!player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) return false;
        player.setPlaybackParameters(player.getPlaybackParameters().withSpeed(SpeedSetting.clamp(speed)));
        return true;
    }

    public boolean startSpeedPress(float speed) {
        return speedOverride.start(player, SpeedSetting.clamp(speed));
    }

    public void endSpeedPress() {
        speedOverride.restore(player);
    }

    public float toggleSpeed() {
        return setSpeed(getSpeed() == 1 ? SpeedSetting.getLongPress() : 1);
    }

    public boolean supportsSkipSilence() {
        return effects.supportsSkipSilence();
    }

    public boolean isSkipSilence() {
        return effects.isSkipSilence();
    }

    public void setSkipSilenceEnabled(boolean enabled) {
        effects.setSkipSilenceEnabled(enabled);
    }

    public void setTrack(Track track) {
        if (track.isSecondary()) setSecondaryTrack(track);
        else setPrimaryTrack(track);
    }

    private void setSecondaryTrack(Track track) {
        TrackSelectionOverride selection = track.isSelected() ? TrackUtil.findSelection(player, track) : null;
        if (track.isSelected() && selection == null) return;
        if (applySecondarySubtitle(selection, true)) track.key(getKey()).save();
    }

    private boolean applySecondarySubtitle(@Nullable TrackSelectionOverride selection, boolean restore) {
        if (engine == null) return false;
        SubtitleSelectionState state = getSubtitleSelectionState();
        if (selection != null && !state.secondaryCandidates.contains(selection)) return false;
        if (spec != null && !spec.getTranslatedSubtitles().isEmpty()) rememberOriginalSubtitles();
        PlayerEngine current = engine;
        PlaySpec source = spec;
        long attempt = playbackAttempt;
        if (restore) current.restoreSecondarySubtitleSelection(selection);
        else current.setSecondarySubtitleSelection(selection);
        if (current != engine || source != spec || attempt != playbackAttempt || !isSecondaryRequested(selection)) return false;
        clearPendingTrackRestore(C.TRACK_TYPE_TEXT, Track.ROLE_SECONDARY);
        TrackSelectionOverride previous = state.requestedSecondarySelection == null ? state.activeSecondarySelection : state.requestedSecondarySelection;
        if (!Objects.equals(previous, selection)) invalidateSubtitleTranslationSelection();
        updateSubtitleOutputVisibility();
        return true;
    }

    private boolean isSecondaryRequested(@Nullable TrackSelectionOverride selection) {
        return Objects.equals(selection, getSubtitleSelectionState().requestedSecondarySelection);
    }

    private void setPrimaryTrack(Track track) {
        TrackSelectionOverride selection = TrackUtil.findRestorationOverride(player.getCurrentTracks(), track);
        if (selection == null) return;
        if (track.getType() == C.TRACK_TYPE_TEXT) setPrimarySubtitleTrack(track, selection);
        else setMediaTrack(track, selection);
    }

    private void setMediaTrack(Track track, TrackSelectionOverride selection) {
        Player source = player;
        PlaySpec current = spec;
        long attempt = playbackAttempt;
        if (!TrackSelectionUtil.setTrackSelectionOverride(source, selection)) return;
        if (source != player || current != spec || attempt != playbackAttempt) return;
        clearPendingTrackRestore(track.getType(), track.getRole());
        track.key(getKey()).save();
        if (track.getType() == C.TRACK_TYPE_AUDIO) refreshPreloadAudioSelection();
    }

    private void setPrimarySubtitleTrack(Track track, TrackSelectionOverride selection) {
        if (!player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)) return;
        if (spec != null && !spec.getTranslatedSubtitles().isEmpty()) rememberOriginalSubtitles();
        Tracks tracks = player.getCurrentTracks();
        String key = getKey();
        PlayerEngine currentEngine = engine;
        PlaySpec source = spec;
        long attempt = playbackAttempt;
        PrimaryResult result = currentEngine.setPrimarySubtitleSelection(selection);
        if (currentEngine != engine || source != spec || attempt != playbackAttempt || !Objects.equals(key, getKey())) return;
        if (!result.applied) return;
        clearPendingTrackRestore(track.getType(), track.getRole());
        invalidateSubtitleTranslationSelection();
        currentEngine.cancelPendingSubtitleSelection();
        updateSubtitleOutputVisibility();
        if (result.promotedSelection != null && savePromotedSubtitle(tracks, result.promotedSelection, key)) return;
        track.key(key).save();
    }

    private boolean savePromotedSubtitle(Tracks tracks, TrackSelectionOverride promotion, @Nullable String key) {
        clearPendingTrackRestore(C.TRACK_TYPE_TEXT, Track.ROLE_SECONDARY);
        Track primary = TrackUtil.fromSelection(tracks, promotion, Track.ROLE_PRIMARY);
        Track secondary = TrackUtil.fromSelection(tracks, promotion, Track.ROLE_SECONDARY);
        if (primary == null || secondary == null) return false;
        secondary.setSelected(false);
        secondary.key(key).save();
        primary.key(key).save();
        return true;
    }

    public void setVideoSetting(int preset) {
        effects.setVideoSetting(preset);
    }

    public void refreshVideoSetting() {
        effects.refreshVideoSetting();
    }

    public void previewVideoSetting(boolean original) {
        effects.previewVideoSetting(original);
    }

    public void setAudioSetting(int preset) {
        effects.setAudioSetting(preset);
    }

    public void refreshAudioSetting() {
        effects.refreshAudioSetting();
    }

    public void previewAudioSetting(boolean original) {
        effects.previewAudioSetting(original);
    }

    private boolean isMpvEngine() {
        return engine != null && engine.getType() == PlayerEngine.Type.MPV;
    }

    public void play() {
        if (player == null) return;
        if (nativeActive) {
            // Keep the (stopped) Exo player's playWhenReady in sync:
            // it is the state the session/UI read, and the native
            // fallback below inherits it instead of forcing play.
            player.play();
            nativeLive.play();
        } else player.play();
        // Pressing play is also an auto-start trigger: a playback
        // that reached STATE_READY while paused (or before speech
        // settings were saved) must not depend on a later
        // tracks/state event that may never come.
        attemptAutoLocalSpeech();
    }

    public void pause() {
        if (player == null) return;
        if (nativeActive) {
            player.pause();
            nativeLive.pause();
        } else player.pause();
    }

    public void stop() {
        cancelSubtitleTranslation();
        stopPlayback(false);
    }

    public void stopForEpisodeTransition() {
        playbackSource = null;
        rememberAudioTranslationForEpisode();
        cancelTextSubtitleTranslation();
        cancelAudioTranslationForSourceChange();
        AudioSubtitleTranslation translation = getAudioSubtitleTranslation();
        if (translation != null) translation.resetForEpisode();
        stopPlayback(true);
        spec = null;
        updateSubtitleOutputVisibility();
    }

    private void stopPlayback(boolean episodeTransition) {
        stopNativeLive();
        playbackReporter.clear();
        startupTimeout.cancel();
        advanceSubtitleSelectionRevision();
        timeshift.clear();
        endSpeedPress();
        boolean preservePreload = episodeTransition && preloadRequest != null;
        preloadRequest = null;
        if (engine != null) {
            if (preservePreload) engine.stopForEpisodeTransition();
            else engine.stop();
        }
        stopParse();
    }

    public void clearMediaItems() {
        // Clearing the Exo playlist alone left a native-live
        // channel playing (audio + surface) with nativeActive set.
        stopNativeLive();
        playbackReporter.clear();
        playbackSource = null;
        startupTimeout.cancel();
        advanceSubtitleSelectionRevision();
        cancelSubtitleTranslation();
        timeshift.clear();
        endSpeedPress();
        stopParse();
        clearPreload();
        if (player == null) return;
        player.clearMediaItems();
        applySpeed(CustomSetting.getPlaySpeed());
        setDanmakuConfig(DanmakuSetting.getConfig());
    }

    public void prepareForReplacement(boolean retry) {
        // Live-only entry (channel zap / line switch / refresh / retry):
        // keep subtitle translation alive across the replacement.
        captureLiveTranslationCarry();
        playbackReporter.clear();
        cancelSubtitleTranslation();
        timeshift.clear();
        endSpeedPress();
        if (retry) startupTimeout.cancel();
        else reset();
        clearPreload();
        stopParse();
        // Release before fallback: stop the old stream (loaders and
        // its connection) and park the native player before the
        // next line/engine opens anything, so a single-connection
        // account never holds the old slot while the new one
        // connects. The surface stays attached (park, not release)
        // per the native-reuse定案. Trade-off: the old picture no
        // longer stays up while the next URL resolves.
        firstFrameAttempt++;
        stopNativeLive();
        if (engine != null) engine.stop();
    }

    public boolean isRepeatOne() {
        return player.getRepeatMode() == Player.REPEAT_MODE_ONE;
    }

    public void setRepeatOne(boolean repeat) {
        player.setRepeatMode(repeat ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
    }

    public void replay(long positionMs) {
        timeshift.seekTo(positionMs);
        player.play();
        attemptAutoLocalSpeech();
    }

    public void seekTo(long time) {
        timeshift.seekTo(time);
    }

    public long getTextOffsetMs() {
        return engine != null && engine.supportsTextOffset() ? engine.getTextOffsetMs() : 0;
    }

    public void setTextOffsetMs(long offsetMs) {
        if (engine != null && engine.supportsTextOffset()) engine.setTextOffsetMs(offsetMs);
    }

    public SubtitleOffsets getSubtitleOffsets() {
        return engine == null ? SubtitleOffsets.ZERO : engine.getSubtitleOffsets();
    }

    public void setSubtitleOffsets(SubtitleOffsets offsets) {
        if (engine != null && engine.supportsSubtitleOffsets()) engine.setSubtitleOffsets(offsets);
    }

    public boolean supportsSubtitleOffsets() {
        return engine != null && engine.supportsSubtitleOffsets();
    }

    public boolean supportsAudioOffset() {
        return engine != null && engine.supportsAudioOffset();
    }

    public long getAudioOffsetMs() {
        return supportsAudioOffset() ? engine.getAudioOffsetMs() : 0;
    }

    public void setAudioOffsetMs(long offsetMs) {
        if (supportsAudioOffset()) engine.setAudioOffsetMs(offsetMs);
    }

    public void reset() {
        startupTimeout.cancel();
        refreshAttempted = false;
    }

    public void clear() {
        playbackReporter.clear();
        playbackSource = null;
        cancelSubtitleTranslation();
        spec = null;
        updateSubtitleOutputVisibility();
    }

    public boolean preload(PlaySpec spec, long startPositionMs, Object tag) {
        if (!canPreloadNext() || spec == null || !ConcatenatingUrl.isValid(spec.getUrl()) || !PlayerEngineFactory.canPreload(engine, spec)) return false;
        clearPreload();
        PreloadRequest request = new PreloadRequest(spec.checkUa(), tag);
        preloadRequest = request;
        if (!engine.preload(request.spec(), Math.max(0, startPositionMs), () -> onPreloadError(request))) onPreloadError(request);
        return preloadRequest == request;
    }

    public boolean seekToPreloaded(Object tag) {
        return preloadRequest != null && preloadRequest.tag() == tag && engine.seekToNext();
    }

    public boolean updatePreloadedStartPosition(Object tag, long positionMs) {
        return preloadRequest != null && preloadRequest.tag() == tag && engine.updatePreloadedStartPosition(positionMs);
    }

    public void clearPreload() {
        preloadRequest = null;
        if (engine != null) engine.clearPreload();
    }

    public void bindPlayerView(PlayerView playerView) {
        boundPlayerView = playerView;
        if (nativeActive) nativeLive.attach(playerView);
        if (engine != null) engine.bindPlayerView(playerView);
        liveSubtitleOverlay.bind(playerView);
        // Returning to an already-ready playback (e.g. after saving
        // speech settings) should pick the setting up too. Clear the
        // manual-stop/failed suppression for this playback first:
        // the user may have just fixed the setting that failed, and
        // a stale key would silently keep auto-start off forever.
        autoSpeechManualStopKey = null;
        autoSpeechFailedKey = null;
        attemptAutoLocalSpeech();
    }

    public void unbindPlayerView(PlayerView playerView) {
        liveSubtitleOverlay.unbind(playerView);
        // The manager outlives the activity (service): keeping the
        // bound view leaked the destroyed activity and let a later
        // zap attach the native player to its dead surface instead
        // of falling back to Exo. Drop both references; the next
        // bindPlayerView re-attaches.
        if (boundPlayerView == playerView) {
            boundPlayerView = null;
            nativeLive.detach();
        }
    }

    public void resetTrack() {
        invalidateSubtitleTranslationSelection();
        if (engine != null) engine.cancelPendingSubtitleSelection();
        trackSelectionRestorer.clear();
        if (player != null) TrackSelectionUtil.resetTrackSelections(player);
        refreshPreloadAudioSelection();
    }

    private void handleRefreshError(PlaybackException e) {
        if (!refreshAttempted) {
            refreshAttempted = true;
            if (callback.onRefresh()) return;
        }
        callback.onError(engine.getErrorMessage(e));
    }

    private void fallbackToExoForDrm() {
        TransferSnapshot snapshot = capturePlaybackSnapshot();
        PlaySpec source = spec.checkUa();
        mpvDrmFailedItem = MediaItemFactory.from(source);
        long startPositionMs = prepareSourceRestart(snapshot, false);
        replaceEngine(PlayerEngineFactory.create(PlayerEngine.Type.EXO, listener));
        engine.prepareForNewMedia();
        beginPlaybackAttempt(false);
        boolean sourceReady = engine.setMediaItem(source, startPositionMs);
        restorePlaybackSettings(snapshot);
        if (sourceReady) player.prepare();
        watchPreparation(startupTimeoutMs);
    }

    private void restartCurrent() {
        if (spec == null || spec.getUrl() == null) return;
        endSpeedPress();
        PlayerEngine.Type previousType = engine.getType();
        TransferSnapshot snapshot = capturePlaybackSnapshot();
        boolean iso = IsoDiscPreparation.isIso(MediaItemFactory.from(spec));
        ensureEngine(spec.checkUa());
        boolean engineChanged = previousType != engine.getType();
        spec.setIsoEdition(iso ? snapshot.getEditionForRestart(engineChanged) : null);
        long startPositionMs = prepareSourceRestart(snapshot, engineChanged);
        setMediaItem(Constant.TIMEOUT_PLAY, startPositionMs, false);
        restorePlaybackSettings(snapshot);
    }

    private long prepareSourceRestart(TransferSnapshot snapshot, boolean useLiveDefaultPosition) {
        return timeshift.isActive() ? timeshift.onSourceRestart(snapshot.sourcePositionMs) : snapshot.getResumePositionMs(useLiveDefaultPosition);
    }

    private TransferSnapshot capturePlaybackSnapshot() {
        // Degraded: upstream captures through the private
        // PlayerTransferState.PlaybackSnapshot.fromPlayer and reads
        // offsets via COMMAND_GET_TEXT_OFFSET; offsets come from the
        // engine here (5.9.3 flow) and the snapshot is app-side.
        SubtitleOffsets offsets = engine != null && engine.supportsTextOffset() ? getSubtitleOffsets() : null;
        return TransferSnapshot.capture(this, offsets);
    }

    private void restorePlaybackSettings(TransferSnapshot snapshot) {
        snapshot.settings.applyTo(player, supportsSubtitleOffsets() ? this::setSubtitleOffsets : null);
    }

    private void onPlayTimeout() {
        Log.w("TV-Playback", "event=playTimeout fastFailLive=" + isFastFailLive() + " tuneElapsedMs=" + (liveTuneStartMs == 0 ? -1 : SystemClock.elapsedRealtime() - liveTuneStartMs)
                + " metricsTracksMs=" + metricsTracksMs + " metricsReadyMs=" + metricsReadyMs);
        if (isFastFailLive() && !nativeActive) NativeLiveRoute.learnFailure(spec, NativeLiveRoute.ENGINE_EXO);
        // Release first (loaders/connection/native park via stop),
        // then the error path may open the next line.
        stop();
        callback.onError(ResUtil.getString(R.string.error_play_timeout));
    }

    private boolean isFastFailLive() {
        return spec != null && spec.isFastFailLive() && !timeshift.isActive();
    }

    private void watchPreparation(long timeoutMs) {
        if (timeoutMs > 0 && spec != null && spec.getSabr() != null) timeoutMs = Math.max(timeoutMs, SabrSource.TOKEN_MINT_TIMEOUT_MS + Constant.TIMEOUT_PLAY);
        startupDeadlineMs = 0;
        if (timeoutMs > 0 && isFastFailLive()) {
            long now = SystemClock.elapsedRealtime();
            if (liveTuneStartMs == 0 || liveTuneReady || now - liveTuneStartMs >= LIVE_TUNE_BUDGET_MS) liveTuneStartMs = now;
            long remaining = LIVE_TUNE_BUDGET_MS - (now - liveTuneStartMs);
            timeoutMs = Math.max(500, Math.min(timeoutMs, Math.min(LIVE_STARTUP_WATCHDOG_MS, remaining)));
            if (!liveTuneReady) {
                scheduleFirstFrameCheck(timeoutMs);
                if (timeoutMs > LIVE_FIRST_MANIFEST_MS) {
                    // Stage 1: first manifest / first data within
                    // the short window, else fail over.
                    startupDeadlineMs = now + timeoutMs;
                    startupTimeout.start(player, LIVE_FIRST_MANIFEST_MS, this::onFirstManifestTimeout);
                    return;
                }
            }
        }
        startupTimeout.start(player, timeoutMs, this::onPlayTimeout);
    }

    private void scheduleFirstFrameCheck(long delayMs) {
        if (engine == null || engine.getType() != PlayerEngine.Type.EXO) return;
        long attempt = ++firstFrameAttempt;
        App.post(() -> onFirstFrameDeadline(attempt), delayMs);
    }

    private void onFirstFrameDeadline(long attempt) {
        if (attempt != firstFrameAttempt || firstFrameRendered || nativeActive) return;
        if (!isFastFailLive() || player == null || !player.getPlayWhenReady()) return;
        // Not READY yet: the startup watchdog owns this attempt.
        if (player.getPlaybackState() != Player.STATE_READY) return;
        Format video = selectedVideoFormat();
        if (video == null) {
            // No selected video track. A stream with no video group
            // at all (radio / audio-only) is legitimately playing
            // and must never be restarted -- the same rule that
            // keeps a no-audio HLS (video selected and rendering)
            // out of recovery. But a video group that exists yet
            // was not selected (unsupported codec rejected, e.g.
            // AVS in HLS where the native route is ineligible) is
            // READY-but-black forever: the startup watchdog already
            // cancelled on READY, so hand it to the error path and
            // let the next line be tried instead of sitting black.
            if (!hasVideoGroup()) return;
            Log.w("TV-Playback", "event=noFirstFrame videoTrackUnselected=true");
            onPlayTimeout();
            return;
        }
        Log.w("TV-Playback", "event=noFirstFrame readyNoPicture=true");
        // Graded recovery: one silent refresh for a non-AVS black
        // picture, then the error path switches line. An AVS2/AVS3
        // track with no picture goes straight to the error path --
        // refreshing the same Exo route cannot fix it, and the
        // native route already had its chance or was demoted.
        boolean avs = NativeLiveRoute.isAvs2Or3(video.label, video.sampleMimeType, video.codecs);
        // Silent-recovery cap: one black-picture refresh per URL
        // until it actually renders. refreshAttempted alone cannot
        // cap this -- READY resets it, and a READY-but-black loop
        // would refresh forever without reaching the error card.
        // The refresh runs inside whatever tune budget remains
        // (READY-but-black no longer resets it); with under a
        // second left it cannot produce a picture, so spend the
        // recovery on the next line instead of stacking a fresh
        // window on the same dead line.
        long budgetRemainingMs = liveTuneStartMs == 0 ? LIVE_TUNE_BUDGET_MS
                : LIVE_TUNE_BUDGET_MS - (SystemClock.elapsedRealtime() - liveTuneStartMs);
        if (!avs && budgetRemainingMs >= 1_000 && spec != null && spec.getUrl() != null && !spec.getUrl().equals(firstFrameRefreshUrl)) {
            firstFrameRefreshUrl = spec.getUrl();
            refreshAttempted = true;
            Log.w("TV-Playback", "event=playTimeoutRefresh stage=noFirstFrame");
            if (callback.onRefresh()) return;
        }
        Log.w("TV-Playback", "event=playTimeoutGiveUp stage=noFirstFrame avs=" + avs);
        onPlayTimeout();
    }

    private boolean hasVideoGroup() {
        try {
            for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
                if (group.getType() == C.TRACK_TYPE_VIDEO && group.length > 0) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @Nullable
    private Format selectedVideoFormat() {
        try {
            for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
                if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
                for (int i = 0; i < group.length; i++) {
                    if (group.isTrackSelected(i)) return group.getTrackFormat(i);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void onFirstManifestTimeout() {
        if (liveTuneReady || nativeActive) return;
        boolean flowing = false;
        try {
            flowing = player != null && (player.getBufferedPosition() > 0
                    || !player.getCurrentTracks().isEmpty());
        } catch (Exception ignored) {
        }
        long remaining = startupDeadlineMs - SystemClock.elapsedRealtime();
        startupDeadlineMs = 0;
        if (flowing && remaining > 0) {
            // Manifest/data arrived: stage 2 keeps the rest of the
            // original 8s startup watchdog, no fresh window.
            startupTimeout.start(player, remaining, this::onPlayTimeout);
            return;
        }
        Log.w("TV-Playback", "event=firstManifestTimeout flowing=" + flowing);
        onPlayTimeout();
    }

    // Mid-stream live stall: the preparation watchdog cancels on
    // the first READY and nothing re-armed it, so a live channel
    // that wedged in BUFFERING (dribbling segment, dead CDN edge)
    // spun forever. Re-arm once per buffering episode after the
    // channel has played; on expiry the normal error path runs
    // (refresh / alternate line, itself budget-capped). Plain
    // live only -- DASH/DRM/VOD buffering behaviour is unchanged.
    private void watchLiveRebuffer() {
        // Before the first frame the startup/first-frame watchdogs
        // own recovery inside the tune budget; the 15s rebuffer
        // watchdog must not stack on top of a READY-but-black tune.
        if (!liveTuneReady || player == null || (!firstFrameRendered && hasVideoGroup()) || !isFastFailLive() || !player.getPlayWhenReady()) return;
        startupDeadlineMs = 0;
        startupTimeout.start(player, LIVE_REBUFFER_WATCHDOG_MS, this::onPlayTimeout);
    }

    /**
     * Verified-route learning for the Exo path: only when a
     * non-AVS2/AVS3 video track is selected and a first frame
     * actually rendered (called from onRenderedFirstFrame).
     * An AVS2/AVS3 track reaching READY audio-only (video rejected
     * by the MStar guard) must never overwrite native learning, or
     * the next zap would stay on Exo with no picture.
     */
    private void learnPublicRendered() {
        if (nativeActive || !isFastFailLive()) return;
        Format format = selectedVideoFormat();
        if (format == null) return;
        if (NativeLiveRoute.isAvs2Or3(format.label, format.sampleMimeType, format.codecs)) {
            // Exo picturing AVS2/AVS3 is not learned as exo: on
            // MStar the track was rejected and the frame is not
            // the AVS picture. mpv actually picturing it is a
            // verified engine route -- learn it, so later zaps
            // stay on mpv instead of cutting to native.
            if (isMpvEngine()) NativeLiveRoute.learnRendered(spec, NativeLiveRoute.ENGINE_MPV, renderedForm());
            return;
        }
        NativeLiveRoute.learnRendered(spec,
                isMpvEngine() ? NativeLiveRoute.ENGINE_MPV : NativeLiveRoute.ENGINE_EXO,
                renderedForm());
    }

    /**
     * Container form that actually rendered, from the current
     * item's mime type (the content-type resolver labels its copy
     * of the item, so an extension-less gateway that probed as
     * HLS/FLV/TS reports that here even though its URL derives
     * only "http-other"). Null when the mime says nothing
     * decisive; the derived form is learned instead.
     */
    @Nullable
    private String renderedForm() {
        MediaItem item = player == null ? null : player.getCurrentMediaItem();
        String mime = item == null || item.localConfiguration == null
                ? null : item.localConfiguration.mimeType;
        if (mime == null) return null;
        return switch (mime.split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT)) {
            case MimeTypes.APPLICATION_M3U8 -> "http-hls";
            case "video/x-flv" -> "http-flv";
            case MimeTypes.VIDEO_MP2T -> "http-ts";
            default -> null;
        };
    }

    /**
     * Label an unlabelled plain-live item with its learned form
     * before engine/native routing, so the content-type resolver
     * never probes a channel that already rendered once: the
     * probe is a synchronous extra GET (main thread waits up to
     * 2.5s, then the delegate re-fetches the same URL) on every
     * first tune after a restart or token change, and it spends
     * the single connection/token some gateways allow. A learned
     * HLS/FLV label also keeps the channel out of the native
     * route, which extension-less HLS/FLV previously slipped
     * into. Plain live only (isFastFailLive excludes MPD/DRM/
     * SABR) and only when no format was declared; a stale label
     * is recovered by the engine's container retry and relearned
     * on the next rendered frame.
     */
    private void applyLearnedLiveForm() {
        if (!isFastFailLive() || spec.getFormat() != null) return;
        String form = NativeLiveRoute.verifiedForm(spec);
        if (form == null) return;
        spec.setFormat(switch (form) {
            case "http-hls" -> MimeTypes.APPLICATION_M3U8;
            case "http-flv" -> "video/x-flv";
            default -> MimeTypes.VIDEO_MP2T;
        });
    }

    private void ensureEngine(PlaySpec spec) {
        if (isMpvDrmFailedSource(spec)) {
            if (engine.getType() != PlayerEngine.Type.EXO || engine.needsRebuild()) replaceEngine(PlayerEngineFactory.create(PlayerEngine.Type.EXO, listener));
            return;
        }
        mpvDrmFailedItem = null;
        if (PlayerEngineFactory.matches(engine, spec)) return;
        replaceEngine(PlayerEngineFactory.create(spec, listener));
    }

    private boolean isMpvDrmFailedSource(PlaySpec spec) {
        if (mpvDrmFailedItem == null) return false;
        MediaItem item = MediaItemFactory.from(spec);
        MediaItem.LocalConfiguration source = item.localConfiguration;
        MediaItem.LocalConfiguration failed = mpvDrmFailedItem.localConfiguration;
        if (source == null || failed == null) return false;
        if (!source.uri.equals(failed.uri) || source.tag != failed.tag || !Objects.equals(source.mimeType, failed.mimeType)) return false;
        return Objects.equals(source.drmConfiguration, failed.drmConfiguration) && PlaybackRequestHeaders.from(item).equals(PlaybackRequestHeaders.from(mpvDrmFailedItem));
    }

    private void replaceEngine(PlayerEngine replacement) {
        if (isLiveTranslationContext()) captureLiveTranslationCarry();
        advanceSubtitleSelectionRevision();
        cancelSubtitleTranslation();
        PlayerEngine old = engine;
        if (player != null) player.removeListener(listener);
        if (old != null) old.removeListener(engineListener);
        engine = replacement;
        engine.addListener(engineListener);
        setPlayer(engine.getPlayer());
        if (old != null) old.release();
    }

    public boolean browse(Result result, String key, MediaMetadata metadata, long startPositionMs) {
        reset();
        clear();
        stopParse();
        spec = PlaySpec.from(result, key, metadata);
        publishPlaybackSource();
        boolean needsParse = result.needParse() || result.isUseParse();
        if (needsParse) player.stop();
        browseItemReady = false;
        startMediaItem(Constant.TIMEOUT_PLAY, startPositionMs, true, false);
        if (!browseItemReady) return false;
        pendingStartPositionMs = startPositionMs;
        browseResult = needsParse || player.getPlaybackState() == Player.STATE_IDLE ? result : null;
        return true;
    }

    public void prepareBrowse() {
        if (browsePreparing) return;
        Result result = browseResult;
        browseResult = null;
        if (result != null && (result.needParse() || result.isUseParse())) {
            parse(spec.getKey(), result, result.isUseParse(), spec.getMetadata(), pendingStartPositionMs);
            browseResult = result;
            browsePreparing = true;
        } else if ((result == null || browseItemReady) && player.getPlaybackState() == Player.STATE_IDLE) {
            player.prepare();
            watchPreparation(startupTimeoutMs);
            callback.onPrepare();
        }
    }

    public void cancelBrowse() {
        if (browseResult == null && !browsePreparing) return;
        stop();
        clearMediaItems();
    }

    public void start(PlaySpec spec, long timeout) {
        start(spec, timeout, C.TIME_UNSET);
    }

    public void start(PlaySpec spec, long timeout, long startPositionMs) {
        stopParse();
        this.spec = spec;
        setMediaItem(timeout, startPositionMs, true);
    }

    public void parse(String key, Result result, boolean useParse, MediaMetadata metadata) {
        parse(key, result, useParse, metadata, C.TIME_UNSET);
    }

    public void parse(String key, Result result, boolean useParse, MediaMetadata metadata, long startPositionMs) {
        parse(PlaySpec.fromParse(result, key, metadata), result, useParse, startPositionMs);
    }

    public void parse(PlaySpec spec, Result result, boolean useParse, long startPositionMs) {
        playbackReporter.clear();
        cancelTextSubtitleTranslation();
        stopParse();
        pendingStartPositionMs = startPositionMs;
        this.spec = spec;
        publishPlaybackSource();
        parseJob = ParseJob.create(this).start(result, useParse);
    }

    private void stopParse() {
        if (parseJob != null) parseJob.stop();
        parseJob = null;
        pendingStartPositionMs = C.TIME_UNSET;
        browseResult = null;
        browsePreparing = false;
    }

    private void setMediaItem(long timeout, long startPositionMs, boolean newMedia) {
        if (newMedia) playbackReporter.clear();
        publishPlaybackSource();
        if (spec == null || spec.getUrl() == null) return;
        startMediaItem(timeout, startPositionMs, newMedia, true);
    }

    private void startMediaItem(long timeout, long startPositionMs, boolean newMedia, boolean prepare) {
        if (spec == null || player == null || engine == null) {
            browsePreparing = false;
            return;
        }
        if (!ConcatenatingUrl.isValid(spec.getUrl())) {
            browsePreparing = false;
            callback.onError(ResUtil.getString(R.string.error_play_url));
            return;
        }
        endSpeedPress();
        startupTimeoutMs = timeout;
        if (newMedia && prepare) {
            // A start that follows a played channel, or arrives
            // after the previous tune window expired, opens a
            // fresh budget. A start inside an unplayed window is
            // a serial fallback (refresh / alternate line) and
            // keeps counting against the same budget.
            long now = SystemClock.elapsedRealtime();
            if (liveTuneReady || liveTuneStartMs == 0 || now - liveTuneStartMs >= LIVE_TUNE_BUDGET_MS) {
                liveTuneStartMs = now;
                // Fresh tune window: restart the stage timings with
                // it. Serial fallbacks inside the window keep the
                // original start, so firstFrameMs is the whole zap.
                metricsStartMs = isFastFailLive() ? now : 0;
                metricsTracksMs = 0;
                metricsReadyMs = 0;
            }
            liveTuneReady = false;
        }
        if (newMedia && refreshAttempted) spec.refresh();
        if (newMedia) mpvDrmFailedItem = null;
        MediaItem current = player.getCurrentMediaItem();
        boolean newContent = newMedia && (current == null || !TextUtils.equals(current.mediaId, spec.getKey()));
        boolean playWhenReady = player.getPlayWhenReady();
        AudioEpisodeTranslation episode = audioEpisodeTranslation;
        if (newMedia) applyLearnedLiveForm();
        ensureEngine(spec.checkUa());
        if (newMedia) {
            audioEpisodeTranslation = episode;
            timeshift.start(spec);
        }
        if (newMedia) nativeTriedUrl = null;
        if (newMedia) {
            firstFrameRendered = false;
            firstFrameAttempt++;
        }
        prepareMediaStart(newMedia, newContent);
        if (newMedia) playbackReporter.bind(spec.getPlaybackReporter(), spec.getKey());
        if (prepare && startNativeLive(startPositionMs)) {
            notifyDanmakuSourceChanged();
            callback.onPrepare();
            return;
        }
        stopNativeLive();
        loadMediaItem(startPositionMs, newMedia, prepare, playWhenReady);
        notifyDanmakuSourceChanged();
        if (prepare) {
            watchPreparation(timeout);
            callback.onPrepare();
        }
    }

    /**
     * Live TS/AVS2 zap: system player (firmware private decode)
     * first, silent Exo fallback on failure/no picture. The native
     * instance and surface are kept across zaps (park on switch).
     * Direct entry (proved native / whitelist / raw multicast
     * incl. rtp2http) needs no demux; unknown channels stay
     * codec-first on Exo and only the identified switch below
     * cuts them over. Global native mode (DIYP, default off)
     * widens direct entry to every eligible live channel -- no
     * demux/codec identification first -- while the hard gates
     * (DASH/MPD/DRM/VOD, failure cooldown) stay, and a selected
     * mpv engine is never overridden by it.
     */
    private boolean startNativeLive(long startPositionMs) {
        return startNativeLive(startPositionMs, false);
    }

    private boolean startNativeLive(long startPositionMs, boolean identifiedSwitch) {
        // Global native mode is independent of the AVS2 switch,
        // but it must not override a selected mpv engine.
        boolean globalNative = PlayerSetting.isGlobalNativeLive() && PlayerSetting.isExo();
        if (!PlayerSetting.isNativeLive() && !globalNative) return false;
        // Catchup/timeshift must not enter the native route: the
        // system player has no start position / RTSP clock range
        // here, so it would silently play the live edge instead of
        // the requested programme. Plain live starts unset.
        if (spec == null || startPositionMs != C.TIME_UNSET || timeshift.isActive()
                || spec.getRtspRange() != null) return false;
        if (boundPlayerView == null) return false;
        boolean globalOnly = false;
        if (identifiedSwitch) {
            // The identified switch stays under the AVS2 switch:
            // global mode already enters direct, so a channel that
            // reaches Exo demux under it either failed native this
            // tune (nativeTriedUrl) or is hard-ineligible.
            if (!PlayerSetting.isNativeLive()) return false;
            // Fresh demux evidence outranks demotion (which only
            // removes direct-first privilege); the failure
            // cooldown still blocks an immediate bounce back into
            // a system player that just failed twice.
            if (!NativeLiveRoute.eligible(spec) || !NativeLiveRoute.cooldownAllows(spec)) return false;
        } else {
            boolean direct = PlayerSetting.isNativeLive() && NativeLiveRoute.directNative(spec);
            boolean global = globalNative && NativeLiveRoute.globalNative(spec);
            if (!direct && !global) return false;
            globalOnly = global && !direct;
        }
        nativeGlobalOnly = globalOnly;
        if (globalOnly) Log.i("TV-Playback", "event=nativeGlobalDirect tuneElapsedMs=" + (liveTuneStartMs == 0 ? -1 : SystemClock.elapsedRealtime() - liveTuneStartMs));
        nativeTriedUrl = spec.getUrl();
        if (!nativeLive.attach(boundPlayerView)) {
            nativeGlobalOnly = false;
            return false;
        }
        nativeActive = true;
        nativeNoPictureRetried = false;
        nativeAttemptUrls = nativeAttemptUrls(spec);
        nativeAttemptIndex = 0;
        player.stop();
        callback.onNativeStateChanged(Player.STATE_BUFFERING);
        startNativeAttempt();
        return true;
    }

    /**
     * Attempt order for this tune. An rtp2http/udpxy link tries
     * the restored multicast group and the unicast form, pictured
     * form first (group first when unlearned: the firmware
     * pictures the raw group where the unicast can come up
     * audio-only); the other form is the second attempt before
     * any Exo fallback. Every other channel: its own URL once.
     */
    private java.util.List<String> nativeAttemptUrls(PlaySpec spec) {
        String group = NativeLiveRoute.originalMulticast(spec.getUrl());
        if (group == null) return java.util.List.of(spec.getUrl());
        // MTK/MStar firmware (MT9653 etc.) pictures the raw group
        // where the http unicast form comes up audio-only, and a
        // remembered unicast success must not put the slow form
        // back in front of the group on every zap: on those SoCs
        // the group always leads, unicast is the silent fallback.
        boolean mtkSoc = NativeLiveRoute.isMtkMStarSoc();
        Log.i("TV-Playback", "event=nativeAttemptOrder mtk-mstar-soc=" + (mtkSoc ? "yes" : "no")
                + " groupFirst=" + (mtkSoc
                || !"native-unicast".equals(NativeLiveRoute.picturedNativeForm(spec))));
        if (mtkSoc) return java.util.List.of(group, spec.getUrl());
        return "native-unicast".equals(NativeLiveRoute.picturedNativeForm(spec))
                ? java.util.List.of(spec.getUrl(), group)
                : java.util.List.of(group, spec.getUrl());
    }

    private void startNativeAttempt() {
        long attempt = ++nativeAttempt;
        String attemptUrl = nativeAttemptUrls.get(nativeAttemptIndex);
        boolean playWhenReady = player.getPlayWhenReady();
        // HTTP headers belong to the unicast form only; handing
        // them to a raw rtp/udp group is meaningless and some
        // firmware extractors reject the data source for it.
        java.util.Map<String, String> headers = attemptUrl.startsWith("http://")
                || attemptUrl.startsWith("https://") ? spec.getHeaders() : null;
        nativeLive.start(App.get(), attemptUrl, headers, playWhenReady, new NativeLivePlayer.Callback() {
            @Override
            public void onRenderingStart() {
                if (attempt != nativeAttempt || !nativeActive) return;
                Log.i("TV-Playback", "event=nativeRenderingStart tuneElapsedMs=" + (liveTuneStartMs == 0 ? -1 : SystemClock.elapsedRealtime() - liveTuneStartMs));
                liveTuneReady = true;
                liveTuneStartMs = 0;
                startupDeadlineMs = 0;
                firstFrameRendered = true;
                metricsFirstFrame(true);
                if (nativeGlobalOnly) {
                    // Pictured only because global mode sent it
                    // native: clear failure rounds, write no
                    // verified route (codec-first restored when
                    // the mode goes off).
                    NativeLiveRoute.clearNativeFailureRounds(spec);
                } else {
                    String group = NativeLiveRoute.originalMulticast(spec.getUrl());
                    NativeLiveRoute.learnRendered(spec, NativeLiveRoute.ENGINE_NATIVE,
                            group == null ? null : attemptUrl.equals(group) ? "native-group" : "native-unicast");
                }
                startupTimeout.cancel();
                refreshAttempted = false;
                callback.onNativeStateChanged(Player.STATE_READY);
            }

            @Override
            public void onFailure(boolean serverDied, boolean noPictureTimeout) {
                if (attempt != nativeAttempt || !nativeActive) return;
                // NativeLivePlayer already released its instance and
                // connection before this callback; only then does
                // the next attempt / Exo fallback open its own
                // (single-connection accounts never see both).
                if (!serverDied && nativeAttemptIndex + 1 < nativeAttemptUrls.size()) {
                    nativeAttemptIndex++;
                    Log.w("NativeLive", "native attempt failed, trying the other link form");
                    startNativeAttempt();
                    return;
                }
                if (noPictureTimeout && !nativeNoPictureRetried
                        && (liveTuneStartMs == 0
                        // 6s, not the 8s watchdog: a first attempt
                        // that already burned ~6s (prepare + render
                        // window) leaves no room for a second native
                        // prepare inside the tune budget -- it only
                        // pushed the Exo fallback past ~11s of
                        // spinner. Earlier failures still retry.
                        || SystemClock.elapsedRealtime() - liveTuneStartMs < 6_000)) {
                    // Prepared and started, no frame: the
                    // display-plane race a fresh instance fixes.
                    // One retry, same link form, then Exo. A
                    // prepare timeout or error earns none -- a
                    // retry would only repeat it and double the
                    // spinner (short-failure定案).
                    nativeNoPictureRetried = true;
                    Log.w("NativeLive", "no picture, one fresh-instance native retry");
                    startNativeAttempt();
                    return;
                }
                nativeActive = false;
                // Global-mode-only failure feeds the cooldown gate
                // but writes no demotion record; either way the
                // fallback is silent -- no error card.
                if (nativeGlobalOnly) NativeLiveRoute.recordNativeFailureRound(spec);
                else NativeLiveRoute.learnFailure(spec, NativeLiveRoute.ENGINE_NATIVE);
                nativeGlobalOnly = false;
                if (engine == null || player == null) return;
                Log.w("NativeLive", "falling back to Exo, no error card");
                // Inherit the user's play intent: a channel paused
                // (or backgrounded) during the native attempt must
                // not start playing just because it fell back.
                loadMediaItem(C.TIME_UNSET, true, true, player.getPlayWhenReady());
                watchPreparation(startupTimeoutMs);
            }
        });
    }

    /** Demuxer identified AVS2/AVS3: learn the channel and switch
     * to the system player at once. Non-AVS stays on Exo. */
    /**
     * Feed the selected video track to the interlace detector and
     * act on a confident verdict. Plain live only; native-routed
     * channels never reach here (onTracksChanged returns while
     * native owns the channel, and the firmware deinterlaces).
     */
    private void observeInterlace() {
        if (!isFastFailLive() || nativeActive) {
            // Leaving plain live (VOD/MPD/DRM/timeshift): auto
            // tunneling must not leak into that playback.
            if (engine instanceof ExoPlayerEngine exo && exo.isAutoTunneling()) exo.setAutoTunneling(false);
            return;
        }
        String key = spec.getKey() + "|" + spec.getUrl();
        if (!key.equals(interlaceKey)) {
            interlaceKey = key;
            interlaceVerdict = null;
            interlaceDetector.reset();
            if (engine instanceof ExoPlayerEngine exo && exo.isAutoTunneling()) exo.setAutoTunneling(false);
        }
        Format format = selectedVideoFormat();
        if (format == null) return;
        String label = format.label;
        MediaMetadata metadata = spec.getMetadata();
        if (metadata != null && metadata.title != null) label = (label == null ? "" : label + " ") + metadata.title;
        interlaceDetector.observe(format.sampleMimeType, format.codecs, format.initializationData,
                label, format.width, format.height, format.frameRate);
        InterlaceDetector.Verdict verdict = interlaceDetector.verdict();
        if (verdict != interlaceVerdict) {
            interlaceVerdict = verdict;
            Log.i("TV-Playback", "event=interlace " + interlaceDetector.summary()
                    + " mime=" + format.sampleMimeType + " size=" + format.width + "x" + format.height
                    + " frameRate=" + format.frameRate + " engine=" + getEngine());
        }
        if (!(engine instanceof ExoPlayerEngine exo)) {
            // mpv: the old AAR exposes no deinterlace/hwdec property
            // API, so the verdict is logged only and mpv's own hwdec
            // behaviour is left exactly as configured.
            return;
        }
        boolean wantAuto = interlaceDetector.isInterlaced()
                && OutputSetting.getRender() == OutputSetting.RENDER_SURFACE
                && !OutputSetting.isTunnelingEnabled()
                && !autoTunnelFailed.contains(key.hashCode())
                && hasTunneledDecoder(format.sampleMimeType);
        if (wantAuto != exo.isAutoTunneling()) {
            exo.setAutoTunneling(wantAuto);
            Log.i("TV-Playback", "event=interlaceAutoTunneling enabled=" + wantAuto);
        }
    }

    /** Whether this box registers a tunneled decoder for the mime. */
    private static boolean hasTunneledDecoder(@Nullable String mime) {
        if (mime == null) return false;
        synchronized (TUNNELED_DECODER_CACHE) {
            Boolean cached = TUNNELED_DECODER_CACHE.get(mime);
            if (cached != null) return cached;
            boolean found = false;
            try {
                for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                    if (info.isEncoder()) continue;
                    for (String supported : info.getSupportedTypes()) {
                        if (!supported.equalsIgnoreCase(mime)) continue;
                        if (info.getCapabilitiesForType(supported)
                                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)) {
                            found = true;
                            break;
                        }
                    }
                    if (found) break;
                }
            } catch (Exception ignored) {
                // Unknown capability: do not auto-enable tunneling.
                found = false;
            }
            TUNNELED_DECODER_CACHE.put(mime, found);
            return found;
        }
    }

    /**
     * Auto tunneling must never cost a channel its picture: a
     * decoder-class error while it is armed (and before any frame
     * rendered) disarms it for this channel and re-prepares once
     * on the plain path. Returns true when the error is consumed.
     */
    private boolean recoverFromAutoTunnelError(PlaybackException e) {
        if (!(engine instanceof ExoPlayerEngine exo) || !exo.isAutoTunneling()) return false;
        if (!isFastFailLive()) return false;
        switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> {
            }
            default -> {
                return false;
            }
        }
        exo.setAutoTunneling(false);
        if (interlaceKey != null) {
            if (autoTunnelFailed.size() >= 512) autoTunnelFailed.clear();
            autoTunnelFailed.add(interlaceKey.hashCode());
        }
        // After a rendered frame the normal error path owns
        // recovery (refresh/next line); disarming + remembering
        // the channel is enough, and the error is not consumed.
        if (firstFrameRendered) {
            Log.w("TV-Playback", "event=interlaceAutoTunnelingFailed code=" + e.getErrorCodeName() + " retryPlain=false");
            return false;
        }
        if (player == null) return false;
        Log.w("TV-Playback", "event=interlaceAutoTunnelingFailed code=" + e.getErrorCodeName() + " retryPlain=true");
        player.prepare();
        watchPreparation(Constant.TIMEOUT_PLAY);
        return true;
    }

    private boolean maybeSwitchToNativeForAvs(Tracks tracks) {
        if (nativeActive || spec == null || !PlayerSetting.isNativeLive()) return false;
        // mpv already proved it pictures this channel (AVS2/AVS3
        // included): the verified engine route wins over the
        // identification switch.
        if (NativeLiveRoute.ENGINE_MPV.equals(NativeLiveRoute.verifiedEngine(spec))) return false;
        if (!NativeLiveRoute.eligible(spec)) return false;
        if (spec.getUrl() != null && spec.getUrl().equals(nativeTriedUrl)) return false;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) {
                Format format = group.getTrackFormat(i);
                if (NativeLiveRoute.isAvs2Or3(format.label, format.sampleMimeType, format.codecs)) {
                    NativeLiveRoute.learnAvs(spec);
                    Log.i("TV-Playback", "event=avsIdentifiedSwitchNative tuneElapsedMs=" + (liveTuneStartMs == 0 ? -1 : SystemClock.elapsedRealtime() - liveTuneStartMs));
                    return startNativeLive(C.TIME_UNSET, true);
                }
            }
        }
        return false;
    }

    private void stopNativeLive() {
        if (!nativeActive) return;
        nativeActive = false;
        nativeGlobalOnly = false;
        nativeAttempt++;
        nativeLive.park();
    }

    public boolean isNativeLiveActive() {
        return nativeActive;
    }

    public void warmNeighbor(String url) {
        // Neighbour warm-up is a generic zap optimisation (DNS +
        // pooled connection), not part of the native route: it
        // must not disappear when the user turns native live off.
        NeighborWarm.warm(url);
    }

    private void prepareMediaStart(boolean newMedia, boolean newContent) {
        Float initialSpeed = spec.getInitialSpeed();
        if (newMedia && initialSpeed != null) applySpeed(initialSpeed);
        else if (newContent) applySpeed(CustomSetting.getPlaySpeed());
        if (newContent) setDanmakuConfig(DanmakuSetting.getConfig());
        beginPlaybackAttempt(newMedia);
        if (newMedia) engine.prepareForNewMedia();
        preloadRequest = null;
        initTrack = false;
        trackSelectionRestorer.clear();
    }

    private void loadMediaItem(long startPositionMs, boolean newMedia, boolean prepare, boolean playWhenReady) {
        // Auto-tunneling from an interlaced plain-live channel
        // must be off BEFORE preparing MPD/DRM/VOD, not only
        // when onTracksChanged later observes the new spec.
        if (!isFastFailLive() && engine instanceof ExoPlayerEngine exo && exo.isAutoTunneling()) exo.setAutoTunneling(false);
        if (!prepare) {
            browseItemReady = engine.setMediaItem(spec, startPositionMs);
            player.setPlayWhenReady(playWhenReady);
        } else if (browsePreparing || !newMedia) {
            prepareMediaItem(startPositionMs, playWhenReady);
        } else {
            engine.start(spec, startPositionMs);
        }
    }

    private void prepareMediaItem(long startPositionMs, boolean playWhenReady) {
        if (engine.setMediaItem(spec, startPositionMs)) {
            player.setPlayWhenReady(playWhenReady);
            player.prepare();
        }
        browseResult = null;
        browsePreparing = false;
    }

    private void startCurrent() {
        long positionMs = getPosition();
        if (timeshift.isActive()) timeshift.seekTo(positionMs);
        else setMediaItem(Constant.TIMEOUT_PLAY, positionMs, false);
    }

    void applyTimeshift(Result source) {
        boolean playWhenReady = player.getPlayWhenReady();
        spec.applyTimeshiftSource(source);
        setMediaItem(Constant.TIMEOUT_PLAY, C.TIME_UNSET, false);
        player.setPlayWhenReady(playWhenReady);
    }

    void onTimeshiftChanged() {
        callback.onTimeshiftChanged();
    }

    void onTimeshiftError() {
        Notify.show(R.string.error_play_url);
    }

    private void refreshPreloadAudioSelection() {
        if (engine instanceof ExoPlayerEngine exo) exo.updatePreloadAudioPreference();
    }

    private void onPreloadError(PreloadRequest preload) {
        if (preloadRequest != preload) return;
        clearPreload();
        callback.onPreloadError(preload.tag());
    }

    @Nullable
    public Uri getSelectedDanmakuUri() {
        Danmaku item = spec != null ? spec.getSelectedDanmaku() : null;
        Uri uri = item == null ? null : item.getUri();
        return timeshift.isReplaying() && LiveDanmaku.isLive(uri) ? null : uri;
    }

    public void setDanmaku(Danmaku item) {
        if (spec == null) return;
        spec.selectDanmaku(item);
        notifyDanmakuSourceChanged();
    }

    public void clearDanmaku() {
        if (spec == null) return;
        spec.clearDanmaku();
        notifyDanmakuSourceChanged();
    }

    public void toggleDanmaku(Danmaku item) {
        if (spec == null) return;
        spec.toggleDanmaku(item);
        notifyDanmakuSourceChanged();
    }

    public void addDanmaku(Danmaku item) {
        if (spec != null) spec.addDanmaku(item);
    }

    @Override
    public void onParseSuccess(Map<String, String> headers, String url, String from) {
        if (TextUtils.isEmpty(url) || !ConcatenatingUrl.isValid(url)) {
            onParseError();
            return;
        }
        parseJob = null;
        if (!TextUtils.isEmpty(from)) Notify.show(ResUtil.getString(R.string.parse_from, from));
        if (headers != null) headers.remove(HttpHeaders.RANGE);
        if (spec != null) spec.setHeaders(headers);
        if (spec != null) spec.setUrl(url);
        long position = pendingStartPositionMs;
        pendingStartPositionMs = C.TIME_UNSET;
        setMediaItem(Constant.TIMEOUT_PLAY, position, true);
    }

    @Override
    public void onParseError() {
        parseJob = null;
        browsePreparing = false;
        if (browseResult == null) pendingStartPositionMs = C.TIME_UNSET;
        callback.onError(ResUtil.getString(R.string.error_play_parse));
    }

    public interface Callback {

        default void onSpeedChanged(float speed) {
        }

        default void onTimeshiftChanged() {
        }

        default void onPreloadError(Object tag) {
        }

        default void onPreloadTransition(Object tag, long oldPositionMs, long oldDurationMs) {
        }

        void onPrepare();

        default void onNativeStateChanged(int state) {
        }

        void onTracksChanged();

        void onDecodeChanged();

        void onMediaOptionsChanged();

        void onError(String msg);

        boolean onRefresh();

        void onPlayerRebuild(Player newPlayer);

        void onDanmakuSourceChanged(@Nullable Uri uri);

        void onDanmakuConfigChanged(DanmakuConfig config);

        void onDanmakuEnabledChanged(boolean enabled);

        void onDanmakuSent(String text);
    }

    private record PreloadRequest(PlaySpec spec, Object tag) {
    }

    private final class LiveTextTranslation implements Player.Listener {

        private static final long PREFETCH_INTERVAL_MS = 400;
        private static final long MAX_DIALOGUE_GAP_US = 4_000_000;

        private final TrackSelectionOverride selection;
        private final Player source = player;
        private final Runnable update = this::update;
        @Nullable private Runnable detach;
        private boolean observing;
        private LiveSubtitleTranslation.Cue cue = new LiveSubtitleTranslation.Cue("");

        private LiveTextTranslation(TrackSelectionOverride selection) {
            this.selection = selection;
        }

        private void start() {
            replaceWithLiveSubtitleTranslation();
            observing = true;
            source.addListener(this);
            Runnable remove = engine.observeSubtitleText(selection, this::onTextChanged);
            if (observing) detach = remove;
            else remove.run();
            scheduleUpdate(0);
        }

        private void onTextChanged(String text) {
            cue = new LiveSubtitleTranslation.Cue(text);
            liveSubtitleTranslation.onInputChanged();
            scheduleUpdate(0);
        }

        @Nullable
        private String getText() {
            return cue.text().isEmpty() || player.getPlaybackState() == Player.STATE_READY ? cue.text() : null;
        }

        private long remainingCueMs(String currentText) {
            long endTimeUs = engine.getCurrentSubtitleEndTimeUs(selection, currentText);
            if (endTimeUs == C.TIME_UNSET) return Long.MAX_VALUE;
            return (long) ((endTimeUs - player.getCurrentPosition() * 1_000) / (1_000d * player.getPlaybackParameters().speed));
        }

        @Override
        public void onIsPlayingChanged(boolean playing) {
            scheduleUpdate(0);
        }

        @Override
        public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
            cue = new LiveSubtitleTranslation.Cue(cue.text());
            liveSubtitleTranslation.cancelPrefetch();
            scheduleUpdate(0);
        }

        private void scheduleUpdate(long delayMs) {
            App.removeCallbacks(update);
            if (observing && !source.isCurrentMediaItemLive() && (delayMs == 0 || source.isPlaying())) App.post(update, delayMs);
        }

        private void update() {
            if (!observing || source != player || !liveSubtitleTranslation.isRunning()) return;
            if (liveSubtitleTranslation.usesDialogueContext()) liveSubtitleTranslation.onInputChanged();
            if (!observing || !source.isPlaying()) return;
            liveSubtitleTranslation.prefetch(this::findUpcomingTexts);
            scheduleUpdate(PREFETCH_INTERVAL_MS);
        }

        private LiveSubtitleTranslation.Cue currentDialogue(String text) {
            SubtitleContent content = engine.getSubtitleContent(selection);
            int index = content.getCurrentTextIndex(source.getCurrentPosition() * 1_000, text);
            if (index != C.INDEX_UNSET) cue = dialogue(content.entries, index);
            else if (!isWaitingForSubtitleIndex(content)) cue = new LiveSubtitleTranslation.Cue(text);
            return cue;
        }

        private boolean isWaitingForSubtitleIndex(SubtitleContent content) {
            return content.entries.isEmpty() && (content.state == SubtitleContent.State.LOADING || content.state == SubtitleContent.State.PARTIAL);
        }

        private List<LiveSubtitleTranslation.Cue> findUpcomingTexts() {
            if (!observing || source != player || !source.isPlaying() || source.isCurrentMediaItemLive()) return List.of();
            SubtitleContent content = engine.getSubtitleContent(selection);
            long positionUs = source.getCurrentPosition() * 1_000;
            long deadlineUs = positionUs + (long) (LiveSubtitleTranslation.PREFETCH_WINDOW_MS * 1_000 * source.getPlaybackParameters().speed);
            List<SubtitleContent.Entry> entries = content.entries;
            List<LiveSubtitleTranslation.Cue> upcoming = new ArrayList<>(LiveSubtitleTranslation.PREFETCH_CUE_COUNT);
            content.visitUpcomingTextIndices(positionUs, deadlineUs, index -> {
                LiveSubtitleTranslation.Cue cue = dialogue(entries, index);
                if (!upcoming.contains(cue)) upcoming.add(cue);
                return upcoming.size() < LiveSubtitleTranslation.PREFETCH_CUE_COUNT;
            });
            return upcoming;
        }

        private LiveSubtitleTranslation.Cue dialogue(List<SubtitleContent.Entry> entries, int index) {
            SubtitleContent.Entry cue = entries.get(index);
            if (index > 0 && liveSubtitleTranslation.usesDialogueContext()) {
                SubtitleContent.Entry previous = entries.get(index - 1);
                if (!previous.image && previous.endTimeUs != C.TIME_UNSET && previous.endTimeUs <= cue.startTimeUs && cue.startTimeUs - previous.endTimeUs <= MAX_DIALOGUE_GAP_US) return new LiveSubtitleTranslation.Cue(cue.text, previous.text);
            }
            return new LiveSubtitleTranslation.Cue(cue.text);
        }

        private void stop() {
            observing = false;
            App.removeCallbacks(update);
            source.removeListener(this);
            if (detach != null) {
                detach.run();
                detach = null;
            }
            updateSubtitleOutputVisibility();
        }
    }

    private final class LiveBitmapTranslation {

        private final SubtitleTranslationTrack track;
        private final LiveBitmapSubtitleOcr ocr;
        @Nullable private Runnable detach;

        private LiveBitmapTranslation(SubtitleTranslationTrack track, OcrRuntime.Model model) {
            this.track = track;
            this.ocr = new LiveBitmapSubtitleOcr(model, liveSubtitleTranslation::onInputChanged, this::onError);
        }

        private void start() {
            liveBitmapTranslation = this;
            replaceWithLiveSubtitleTranslation();
            detach = engine.observeBitmapSubtitleOutput(track.selection(), ocr::onCues);
        }

        @Nullable
        private String getText() {
            String text = ocr.getText();
            return text.isEmpty() || player.getPlaybackState() == Player.STATE_READY ? text : null;
        }

        private void show(String text) {
            liveSubtitleOverlay.show(text.equals(ocr.getText().strip()) ? "" : text, track.secondary());
            updateSubtitleOutputVisibility();
        }

        private void onError(Exception error) {
            liveSubtitleTranslation.cancelIfStale();
            if (liveBitmapTranslation != this) return;
            liveSubtitleTranslation.cancel();
            Notify.show(Notify.getError(error));
        }

        private void stop() {
            if (detach != null) detach.run();
            ocr.close();
            liveBitmapTranslation = null;
            updateSubtitleOutputVisibility();
        }
    }

    private record ManualSubtitleAddition(PlaySpec spec, Sub sub, long attempt, long revision) {
    }

    private record PendingSubtitlePublication(SubtitleTranslationScope scope, SubtitleTranslation.Source origin, @Nullable MediaItem.SubtitleConfiguration source, String language, int role, long generation) {
    }

    private void restoreTrackSelection() {
        List<Track> tracks = Track.find(getKey());
        trackSelectionRestorer.restore(player, tracks.stream().map(TrackUtil::toTrackRestoration).toList(), engine::restoreSecondarySubtitleSelection, this::isSecondaryRequested);
        engine.onTrackRestoreRequested();
    }

    private void clearPendingTrackRestore(int type, int role) {
        trackSelectionRestorer.cancel(type, role == Track.ROLE_SECONDARY);
    }

    private void adoptPreloadedSource(PreloadRequest preload) {
        if (preloadRequest != preload || playbackSource == null) return;
        rememberAudioTranslationForEpisode();
        spec = preload.spec();
        publishPlaybackSource();
    }

    private void applyPreloadTransition(PreloadRequest preload, PlayerEngine.PreloadTransition transition) {
        if (preloadRequest != preload || playbackSource == null || spec != preload.spec()) return;
        preloadRequest = null;
        playbackReporter.finish(transition.previousPositionMs(), transition.previousDurationMs());
        playbackReporter.bind(spec.getPlaybackReporter(), spec.getKey());
        retainSubtitlePublications();
        beginPlaybackAttempt(true);
        endSpeedPress();
        initTrack = false;
        trackSelectionRestorer.clear();
        reset();
        callback.onPreloadTransition(preload.tag(), transition.previousPositionMs(), transition.previousDurationMs());
        notifyDanmakuSourceChanged();
        if (!player.getCurrentTracks().isEmpty()) {
            initTrack = true;
            restoreTrackSelection();
            callback.onTracksChanged();
        }
    }

    /**
     * App-side replacement for the private
     * PlayerTransferState.PlaybackSnapshot: position, settings and
     * the selected ISO edition captured before an engine replacement
     * or restart, with upstream's resume-position rule (a live,
     * dynamic item whose engine type changed resumes at the live
     * default position instead of the captured one).
     */
    private record TransferSnapshot(long sourcePositionMs, PlaybackSettings settings,
                                    @Nullable MediaEdition selectedIsoEdition, boolean liveDynamic) {

        private static TransferSnapshot capture(PlayerManager manager, @Nullable SubtitleOffsets offsets) {
            Player player = manager.player;
            MediaEdition selected = null;
            if (manager.spec != null && IsoDiscPreparation.isIso(MediaItemFactory.from(manager.spec))) {
                for (MediaEdition edition : manager.getCurrentMediaEditions()) {
                    if (edition.selected) {
                        selected = edition;
                        break;
                    }
                }
            }
            boolean liveDynamic = player.isCurrentMediaItemLive() && player.isCurrentMediaItemDynamic();
            return new TransferSnapshot(manager.getPosition(), PlaybackSettings.fromPlayer(player, offsets), selected, liveDynamic);
        }

        private long getResumePositionMs(boolean useLiveDefaultPosition) {
            return useLiveDefaultPosition && liveDynamic ? C.TIME_UNSET : sourcePositionMs;
        }

        @Nullable
        private MediaEdition getEditionForRestart(boolean engineChanged) {
            return selectedIsoEdition;
        }
    }

    // Disc-menu / chapter / edition callbacks were Player.Listener methods
    // in the private media3 variant; they now arrive via PlayerEngine.
    // Until an engine batch dispatches them, they never fire and the UI
    // refreshes this state on ordinary player events instead.
    private final PlayerEngine.Listener engineListener = new PlayerEngine.Listener() {

        @Override
        public void onDiscMenuStateChanged(DiscMenuState state) {
            if (state.phase == DiscMenuState.PHASE_OPENING) {
                startupTimeout.cancel();
                clearPreload();
            }
        }

        @Override
        public void onMediaChaptersChanged(List<MediaChapter> chapters) {
            callback.onMediaOptionsChanged();
        }

        @Override
        public void onMediaEditionsChanged(List<MediaEdition> editions) {
            callback.onMediaOptionsChanged();
        }
    };

    private final Player.Listener listener = new Player.Listener() {

        @Override
        public void onEvents(@NonNull Player player, @NonNull Player.Events events) {
            if (player != PlayerManager.this.player) return;
            playbackReporter.onEvents();
            boolean sourceChanged = events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED, Player.EVENT_TRACKS_CHANGED, Player.EVENT_TRACK_SELECTION_PARAMETERS_CHANGED);
            if (sourceChanged) onSubtitleSourceChanged();
            if (sourceChanged || events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)) resumeAudioTranslationForEpisode();
        }

        @Override
        public void onPositionDiscontinuity(@NonNull Player.PositionInfo oldPosition, @NonNull Player.PositionInfo newPosition, int reason) {
            playbackReporter.onPositionDiscontinuity(oldPosition, newPosition, reason);
            PreloadRequest preload = preloadRequest;
            if (preload == null || playbackSource == null) return;
            engine.consumePreload(oldPosition, newPosition, () -> adoptPreloadedSource(preload), transition -> applyPreloadTransition(preload, transition));
        }

        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_ENDED) {
                advanceSubtitleSelectionRevision();
                rememberAudioTranslationForEpisode();
                if (liveBitmapTranslation != null) liveBitmapTranslation.ocr.clear();
            } else if (state == Player.STATE_BUFFERING) {
                watchLiveRebuffer();
            } else if (state == Player.STATE_READY) {
                metricsStage(false, true);
                // READY-but-black (Exo, plain live, video group
                // present, nothing rendered yet) is not a finished
                // tune: keep the budget window so the first-frame
                // graded recovery and any error refresh stay inside
                // it. Audio-only (no video group), mpv, VOD and
                // DASH/DRM/SABR keep the established READY reset;
                // onRenderedFirstFrame finishes a deferred tune.
                boolean awaitingFirstFrame = engine != null
                        && engine.getType() == PlayerEngine.Type.EXO
                        && isFastFailLive() && !firstFrameRendered && hasVideoGroup();
                if (!awaitingFirstFrame) {
                    liveTuneReady = true;
                    liveTuneStartMs = 0;
                }
                startupDeadlineMs = 0;
                liveSubtitleTranslation.onInputChanged();
                attemptLiveTranslationRestart();
                attemptAutoLocalSpeech();
                // READY-but-black must not re-arm the error refresh
                // either, or READY -> error -> refresh loops past
                // every tune window on the same dead line.
                if (!awaitingFirstFrame) refreshAttempted = false;
                MediaItem item = player.getCurrentMediaItem();
                if (item != null && spec != null && Objects.equals(item.mediaId, spec.getKey())) retainSubtitlePublications();
            }
        }

        @Override
        public void onRenderedFirstFrame() {
            firstFrameRendered = true;
            firstFrameRefreshUrl = null;
            // A pictured frame finishes the tune READY deferred.
            if (isFastFailLive()) {
                liveTuneReady = true;
                liveTuneStartMs = 0;
                refreshAttempted = false;
            }
            metricsFirstFrame(false);
            // Learn only on an actual picture, not on READY: a
            // READY-but-black attempt must count as failure, not
            // clear the failure table as a success.
            learnPublicRendered();
        }

        @Override
        public void onTracksChanged(@NonNull Tracks tracks) {
            // Native owns the channel; the stopped Exo player's
            // stale track events must not restore selections or
            // restart translation against a dead renderer.
            if (nativeActive) return;
            if (tracks.isEmpty()) return;
            metricsStage(true, false);
            if (maybeSwitchToNativeForAvs(tracks)) return;
            observeInterlace();
            boolean initialize = !initTrack;
            if (initialize) {
                initTrack = true;
                restoreTrackSelection();
            } else {
                trackSelectionRestorer.onTracksChanged(player, tracks, engine::restoreSecondarySubtitleSelection, PlayerManager.this::isSecondaryRequested);
            }
            onAudioTranslationTrackChanged();
            attemptLiveTranslationRestart();
            attemptAutoLocalSpeech();
            if (initialize) callback.onTracksChanged();
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            // Resuming after saving speech settings while paused at
            // STATE_READY fires no state/tracks event.
            if (!playWhenReady) return;
            attemptAutoLocalSpeech();
            // Resuming a READY-but-black tune: the first-frame
            // deadline fired (and stood down) while paused, so
            // re-arm it for whatever budget remains instead of
            // sitting black with no watchdog.
            if (isFastFailLive() && !firstFrameRendered && hasVideoGroup()
                    && player != null && player.getPlaybackState() == Player.STATE_READY) {
                long remaining = liveTuneStartMs == 0 ? LIVE_STARTUP_WATCHDOG_MS
                        : LIVE_TUNE_BUDGET_MS - (SystemClock.elapsedRealtime() - liveTuneStartMs);
                scheduleFirstFrameCheck(Math.max(1_000, Math.min(LIVE_STARTUP_WATCHDOG_MS, remaining)));
            }
        }

        @Override
        public void onPlayerError(@NonNull PlaybackException e) {
            // Native owns the channel: a stale async error from
            // the Exo load it replaced must not switch lines or
            // raise an error card over the native picture. The
            // native failure path is the only recovery here.
            if (nativeActive) {
                Log.w("TV-Playback", "event=staleExoErrorIgnoredWhileNative code=" + e.getErrorCodeName());
                return;
            }
            // Live error recovery refreshes or falls back to another
            // line; carry translation over instead of dropping it.
            if (isLiveTranslationContext()) captureLiveTranslationCarry();
            cancelSubtitleTranslation();
            PlaybackLog.recordError(PlaybackLog.captureForError(PlayerManager.this), e);
            if (LogSession.get().isRunning()) Log.e("TV-Playback", "player=" + Integer.toHexString(System.identityHashCode(player)) + " event=playerError playbackId=" + playbackId + " attempt=" + playbackAttempt + " code=" + e.getErrorCodeName());
            if (spec == null || engine == null) return;
            if (recoverFromAutoTunnelError(e)) return;
            clearPreload();
            if (engine.getType() == PlayerEngine.Type.MPV && e.errorCode == PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED) {
                fallbackToExoForDrm();
                return;
            }
            PlayerEngine.ErrorAction action = engine.handleError(e);
            if (action != PlayerEngine.ErrorAction.RECOVERED) startupTimeout.cancel();
            switch (action) {
                case REFRESH -> handleRefreshError(e);
                case RECOVERED -> notifyDanmakuSourceChanged();
                case FATAL -> callback.onError(engine.getErrorMessage(e));
            }
        }
    };
}
