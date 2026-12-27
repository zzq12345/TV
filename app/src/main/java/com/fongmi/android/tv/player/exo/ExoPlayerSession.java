package com.fongmi.android.tv.player.exo;

import android.app.ActivityManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DolbyVisionOutputPolicy;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PriorityTaskManager;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.decoder.ffmpeg.FfmpegMotionInterpolationController;
import androidx.media3.exoplayer.DecoderManager;
import androidx.media3.exoplayer.DecoderMode;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.libass.LibassConfiguration;
import androidx.media3.exoplayer.libass.LibassPlaybackSession;
import androidx.media3.exoplayer.libass.LibassSubtitleController;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager;
import androidx.media3.exoplayer.source.preload.MediaSourceFactorySupplier;
import androidx.media3.exoplayer.source.preload.NextMediaItemPreload;
import androidx.media3.exoplayer.source.preload.PreloadException;
import androidx.media3.exoplayer.text.SecondaryTextOutput;
import androidx.media3.exoplayer.text.SubtitleTranscriptSession;
import androidx.media3.exoplayer.trackselection.DecodeTrackSelector;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.PreloadAudioTrackSelection;
import androidx.media3.exoplayer.trackselection.SecondaryTextTrackSelector;
import androidx.media3.exoplayer.trackselection.TrackSelector;
import androidx.annotation.NonNull;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Track;
import com.fongmi.android.tv.player.subtitle.ExternalFont;
import com.fongmi.android.tv.player.subtitle.SubtitleFileContent;
import com.fongmi.android.tv.player.subtitle.SubtitleTranslation;
import com.fongmi.android.tv.player.track.TrackUtil;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.SubtitleSetting;

import com.google.common.base.Function;
import com.google.common.base.Supplier;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

final class ExoPlayerSession {

    private static final String TAG = ExoPlayerSession.class.getSimpleName();
    private static final int MAX_PRELOAD_BUFFER_BYTES = 64 * 1024 * 1024;
    private static final int LIBASS_MAX_RENDER_PIXELS = 3840 * 2160;
    private static final int LIBASS_LOW_RAM_MAX_RENDER_PIXELS = 1920 * 1080;
    private static final int LIBASS_MAX_BITMAP_CACHE_SIZE_MB = 48;
    private static final int LIBASS_MAX_GLYPH_COUNT = 4096;
    private static final long PRELOAD_DURATION_MS = 10_000;

    private final DecoderManager decoderManager;
    // Preferred decoder names (upstream: DecoderManager state).
    // The shim DecoderManager has no name support, so the session
    // owns them and ExoUtil's renderers factory applies them
    // through its MediaCodecSelector.
    private final ExoUtil.PreferredDecoders preferredDecoders = new ExoUtil.PreferredDecoders();
    private final LibassSubtitleController libassSubtitleController;
    private final LibassPlaybackSession libassPlaybackSession;
    private final SubtitleTranscriptSession subtitleTranscriptSession;
    private final FastRetryLoadErrorHandlingPolicy loadErrorPolicy = new FastRetryLoadErrorHandlingPolicy();
    private final MediaSourceFactorySupplier mediaSourceFactorySupplier;
    private final DefaultPreloadManager preloadManager;
    private final NextMediaItemPreload nextPreload;
    private final PreloadAudioTrackSelection preloadAudioSelection = new PreloadAudioTrackSelection();
    // Degraded: upstream routes tunneling through DecoderManager;
    // the shim has no setTunnelingEnabled, so every created track
    // selector is tracked here and updated directly (5.9.3 flow).
    private final List<DecodeTrackSelector> trackSelectors = new ArrayList<>(2);
    // Auto tunneling for a confidently interlaced live channel
    // (InterlaceDetector): hardware deinterlace via the tunneled
    // decoder path, for this playback only. Never written to
    // OutputSetting -- the user's manual tunneling preference is
    // untouched and returns as soon as the channel is not
    // interlaced. Effective tunneling is manual OR auto.
    private boolean autoTunneling;
    private boolean audioPassThrough;
    private @DolbyVisionOutputPolicy.Mode int dolbyVisionOutputPolicy;
    private final boolean decoderPrewarmingEnabled;
    private final int initialMotionFps;
    private final ExoPlayer player;
    private final FfmpegMotionInterpolationController motionController;

    ExoPlayerSession(AudioProcessor audioProcessor, PriorityTaskManager priorityTaskManager) {
        this.audioPassThrough = OutputSetting.isAudioPassThrough();
        this.dolbyVisionOutputPolicy = OutputSetting.getDolbyVisionOutputPolicy();
        this.initialMotionFps = OutputSetting.getMotionFps();
        this.decoderPrewarmingEnabled = PreloadSetting.shouldPrewarmDecoder();
        DecoderMode audioMode = DecoderMode.fromCommonDecoderMode(PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_AUDIO));
        DecoderMode videoMode = DecoderMode.fromCommonDecoderMode(PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_VIDEO));
        this.decoderManager = new DecoderManager(audioMode, videoMode);
        String audioDecoder = PlayerSetting.getPreferredDecoderName(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_AUDIO);
        String videoDecoder = PlayerSetting.getPreferredDecoderName(PlayerSetting.ENGINE_EXO, C.TRACK_TYPE_VIDEO);
        if (audioDecoder != null && !audioDecoder.isEmpty()) preferredDecoders.set(C.TRACK_TYPE_AUDIO, audioDecoder);
        if (videoDecoder != null && !videoDecoder.isEmpty()) preferredDecoders.set(C.TRACK_TYPE_VIDEO, videoDecoder);
        // Degraded: upstream also calls
        // decoderManager.setTunnelingEnabled(...); the shim has no
        // such method, so tunneling keeps being applied per track
        // selector in createTrackSelector() (5.9.3 flow).
        TrackSelector.Factory decodeTrackSelectorFactory = context -> createTrackSelector();
        SecondaryTextTrackSelector.Factory secondaryTextTrackSelectorFactory = new SecondaryTextTrackSelector.Factory(decodeTrackSelectorFactory);
        SecondaryTextOutput secondaryTextOutput = new SecondaryTextOutput();
        this.libassPlaybackSession = createLibassPlaybackSession();
        this.subtitleTranscriptSession = new SubtitleTranscriptSession();
        this.subtitleTranscriptSession.setLoader(new SubtitleFileContent());
        this.mediaSourceFactorySupplier = ExoMediaSourceFactory.supplier(libassPlaybackSession, subtitleTranscriptSession, loadErrorPolicy);
        DefaultPreloadManager.Builder builder = createPreloadManagerBuilder(audioProcessor, secondaryTextTrackSelectorFactory, secondaryTextOutput);
        this.preloadManager = builder.build();
        this.player = ExoUtil.buildPlayer(builder, priorityTaskManager);
        this.nextPreload = new NextMediaItemPreload(player, preloadManager, this::onPreloadStarted, this::onPreloadRemoved);
        this.motionController = new FfmpegMotionInterpolationController(player);
        this.subtitleTranscriptSession.setPlayer(player);
        this.decoderManager.attach(player);
        this.libassSubtitleController = new LibassSubtitleController(player, libassPlaybackSession, secondaryTextTrackSelectorFactory, secondaryTextOutput, this::canAutoSelectSubtitle);
    }

    private boolean canAutoSelectSubtitle(Format format) {
        MediaItem.SubtitleConfiguration subtitle = subtitleTranscriptSession.getExternalSubtitle(format);
        return subtitle == null || !SubtitleTranslation.isTranslated(subtitle.id);
    }

    ExoPlayer player() {
        return player;
    }

    void setFastFailLive(boolean fastFailLive) {
        loadErrorPolicy.fastFailLive = fastFailLive;
    }

    void setFastRetryVod(boolean fastRetryVod) {
        loadErrorPolicy.fastRetryVod = fastRetryVod;
    }

    DecoderManager decoderManager() {
        return decoderManager;
    }

    void setPreferredDecoderName(@C.TrackType int trackType, String name) {
        if (name == null) name = "";
        if (name.equals(preferredDecoders.get(trackType))) return;
        preferredDecoders.set(trackType, name);
        // Re-evaluate track selections; a running MediaCodec
        // renderer still only picks the new codec up when it is
        // recreated (format change / re-prepare) -- public media3
        // has no force-recreate API. See ExoPlayerEngine.
        for (DecodeTrackSelector selector : new ArrayList<>(trackSelectors)) {
            if (selector != null) selector.invalidateTrackSelections();
        }
    }

    FfmpegMotionInterpolationController motionController() {
        return motionController;
    }

    LibassPlaybackSession libassPlaybackSession() {
        return libassPlaybackSession;
    }

    SubtitleTranscriptSession subtitleTranscriptSession() {
        return subtitleTranscriptSession;
    }

    LibassSubtitleController libassSubtitleController() {
        return libassSubtitleController;
    }

    boolean hasSettingsChanged() {
        return hasPlaybackSettingsChanged() || decoderPrewarmingEnabled != PreloadSetting.shouldPrewarmDecoder();
    }

    boolean hasPlaybackSettingsChanged() {
        boolean outputChanged = isTunnelingEnabled() != effectiveTunneling() || audioPassThrough != OutputSetting.isAudioPassThrough() || dolbyVisionOutputPolicy != OutputSetting.getDolbyVisionOutputPolicy();
        return outputChanged || getConfiguredMotionFps() != OutputSetting.getMotionFps();
    }

    void setDolbyVisionOutputPolicy(@DolbyVisionOutputPolicy.Mode int policy) {
        // Degraded: public ExoPlayer/DefaultPreloadManager have no
        // setDolbyVisionOutputPolicy, so the policy cannot change on the
        // running player. The field deliberately keeps the build-time
        // value: hasPlaybackSettingsChanged() then reports a change and
        // the engine is rebuilt for the next playback, where the
        // renderers factory reads the new OutputSetting value. Until
        // then the current playback keeps the old Dolby Vision policy.
    }

    void setAudioPassThrough(boolean enabled) {
        // Degraded: public ExoPlayer/DefaultPreloadManager have no
        // setAudioPassthroughEnabled, so passthrough cannot toggle on
        // the running player. As above, the field keeps the build-time
        // value so the next playback rebuilds the engine and the
        // renderers factory picks up the new OutputSetting value; the
        // current playback keeps the old passthrough behaviour.
    }

    void setTunnelingEnabled(boolean enabled) {
        // Manual toggle: the caller persists OutputSetting; the
        // selector follows the effective (manual OR auto) state so
        // turning manual off mid-interlaced-channel does not drop
        // hardware deinterlace until the channel changes.
        applyTunneling(enabled || autoTunneling);
    }

    /** Auto (interlace-detected) tunneling; see autoTunneling. */
    void setAutoTunneling(boolean enabled) {
        if (autoTunneling == enabled) return;
        autoTunneling = enabled;
        applyTunneling(effectiveTunneling());
    }

    boolean isAutoTunneling() {
        return autoTunneling;
    }

    private boolean effectiveTunneling() {
        return OutputSetting.isTunnelingEnabled() || autoTunneling;
    }

    private void applyTunneling(boolean enabled) {
        // Snapshot: createTrackSelector can run on a preload
        // thread while this runs on the main thread; iterating the
        // live list could throw ConcurrentModificationException
        // (or read a null slot) mid-zap.
        for (DecodeTrackSelector selector : new ArrayList<>(trackSelectors)) {
            if (selector != null) selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(enabled));
        }
    }

    private boolean isTunnelingEnabled() {
        // Plain TrackSelectionParameters can land here (e.g. set
        // through the media session by an external controller);
        // casting blindly crashed the next zap's rebuild check.
        return player.getTrackSelectionParameters() instanceof DefaultTrackSelector.Parameters parameters
                && parameters.tunnelingEnabled;
    }

    private DecodeTrackSelector createTrackSelector() {
        DecodeTrackSelector selector = preloadAudioSelection.createTrackSelector(App.get());
        decoderManager.registerTrackSelector(selector);
        ExoUtil.configureTrackSelector(selector);
        // Upstream applies the initial tunneling state through
        // DecoderManager; here it is set on each selector directly
        // (ExoUtil no longer sets it during configuration).
        selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(effectiveTunneling()));
        trackSelectors.add(selector);
        return selector;
    }

    private int getConfiguredMotionFps() {
        return motionController.isSupported() ? motionController.getTargetFps() : initialMotionFps;
    }

    void preload(MediaItem mediaItem, long startPositionMs, long endingMs, Supplier<Boolean> canStart, Runnable onError) {
        preloadAudioSelection.clear();
        nextPreload.preload(mediaItem, startPositionMs, endingMs, canStart, error -> onPreloadError(error, onError));
    }

    NextMediaItemPreload nextPreload() {
        return nextPreload;
    }

    private void onPreloadStarted(MediaItem mediaItem) {
        preloadAudioSelection.set(mediaItem, findAudioPreference(mediaItem));
        // Degraded: upstream passes the transcript session into
        // LibassPlaybackSession.setPreloadMediaItem; the shims keep
        // the two preload registrations separate (5.9.3 flow).
        libassPlaybackSession.setPreloadMediaItem(mediaItem);
        subtitleTranscriptSession.setPreloadMediaItem(mediaItem);
    }

    private void onPreloadRemoved() {
        libassPlaybackSession.setPreloadMediaItem(null);
        subtitleTranscriptSession.setPreloadMediaItem(null);
    }

    private void onPreloadError(PreloadException error, Runnable onError) {
        Log.w(TAG, "Preload failed", error);
        preloadAudioSelection.clear();
        onError.run();
    }

    void updatePreloadAudioPreference() {
        MediaItem item = nextPreload.getRegisteredMediaItem();
        if (item != null) preloadAudioSelection.update(item, findAudioPreference(item));
    }

    @Nullable
    private Function<Tracks, @org.jspecify.annotations.Nullable TrackSelectionOverride> findAudioPreference(MediaItem mediaItem) {
        Track track = Track.find(mediaItem.mediaId).stream().filter(item -> item.getType() == C.TRACK_TYPE_AUDIO && !item.isSecondary()).findFirst().orElse(null);
        return track == null ? null : tracks -> TrackUtil.findRestorationOverride(tracks, track);
    }

    MediaSource createMediaSource(MediaItem mediaItem) {
        preloadAudioSelection.clear();
        MediaSource preloaded = nextPreload.getMediaSourceForPlayback(mediaItem);
        return preloaded != null ? preloaded : mediaSourceFactorySupplier.get().createMediaSource(mediaItem);
    }

    void clearPreload() {
        preloadAudioSelection.clear();
        nextPreload.clear();
    }

    void onTrackRestoreRequested() {
        preloadAudioSelection.onTrackParametersRestored(player);
    }

    void release() {
        nextPreload.release();
        motionController.release();
        libassSubtitleController.close();
        subtitleTranscriptSession.close();
        preloadManager.release();
        decoderManager.detach();
        player.release();
        libassPlaybackSession.close();
    }

    private DefaultPreloadManager.Builder createPreloadManagerBuilder(AudioProcessor audioProcessor, SecondaryTextTrackSelector.Factory secondaryTextTrackSelectorFactory, SecondaryTextOutput secondaryTextOutput) {
        return new DefaultPreloadManager.Builder(App.get(), ignored -> DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(nextPreload == null ? 0 : nextPreload.getStartPositionMs(), PRELOAD_DURATION_MS)).setMediaSourceFactorySupplier(mediaSourceFactorySupplier).setRenderersFactory(ExoUtil.buildRenderersFactory(audioProcessor, secondaryTextOutput, libassPlaybackSession, decoderManager, preferredDecoders, initialMotionFps, decoderPrewarmingEnabled)).setTrackSelectorFactory(secondaryTextTrackSelectorFactory).setLoadControl(ExoUtil.buildLoadControl(MAX_PRELOAD_BUFFER_BYTES));
    }

    private static LibassPlaybackSession createLibassPlaybackSession() {
        File fontConfig = ExternalFont.prepareAndroidFontConfig();
        String fontConfigPath = fontConfig != null && fontConfig.length() > 0 ? fontConfig.getAbsolutePath() : null;
        ExternalFont.Item font = SubtitleSetting.getFont();
        String fontFamily = font == null ? null : font.familyName();
        String fontsDirectory = ExternalFont.getDirectory().getAbsolutePath();
        LibassConfiguration configuration = new LibassConfiguration.Builder().setFontConfig(fontConfigPath).setFontsDirectory(fontsDirectory).setDefaultFontFamily(fontFamily).setMaximumRenderPixels(getMaximumLibassRenderPixels()).setMaximumGlyphCount(LIBASS_MAX_GLYPH_COUNT).setMaximumBitmapCacheSizeMb(LIBASS_MAX_BITMAP_CACHE_SIZE_MB).build();
        return new LibassPlaybackSession(configuration);
    }

    private static int getMaximumLibassRenderPixels() {
        ActivityManager manager = App.get().getSystemService(ActivityManager.class);
        return manager != null && manager.isLowRamDevice() ? LIBASS_LOW_RAM_MAX_RENDER_PIXELS : LIBASS_MAX_RENDER_PIXELS;
    }

    /**
     * Plain live only (fastFailLive, set per media item by the
     * engine): the delay between load retries is capped at 1s and
     * the minimum loadable retry count drops to 1. The stock
     * policy backs off several seconds per retry and re-runs a
     * dead manifest/segment host three more times inside every
     * serial fallback path, which is the retry stacking behind
     * the ten-plus spinner rounds; one fast retry still covers a
     * transient hiccup (live-edge segment not yet published,
     * gateway hiccup), and the tune budget / alternate line is
     * the next chance.
     *
     * Both caps are scoped to plain live: a global delay cap (or
     * a global super(1) retry count) would also change DASH/MPD,
     * DRM, SABR and VOD retry behaviour, and the N1 MPD path must
     * not change. Those keep the stock policy exactly, fatal
     * errors (C.TIME_UNSET) included.
     *
     * Plain VOD (PlaySpec.isFastRetryVod, same MPD/DRM/SABR
     * exclusion) gets the delay cap only: the stock escalating
     * backoff between first-load retries is serial spinner time
     * at VOD start, while the retry count stays stock so a
     * transient segment failure keeps its recovery chances.
     */
    private static final class FastRetryLoadErrorHandlingPolicy extends DefaultLoadErrorHandlingPolicy {

        private static final long MAX_RETRY_DELAY_MS = 1_000;

        // Written on the playback thread when a media item is set,
        // read on loader threads when a load fails.
        volatile boolean fastFailLive;
        volatile boolean fastRetryVod;

        @Override
        public int getMinimumLoadableRetryCount(int dataType) {
            return fastFailLive ? 1 : super.getMinimumLoadableRetryCount(dataType);
        }

        @Override
        public long getRetryDelayMsFor(@NonNull LoadErrorHandlingPolicy.LoadErrorInfo info) {
            long delay = super.getRetryDelayMsFor(info);
            if ((!fastFailLive && !fastRetryVod) || delay == C.TIME_UNSET) return delay;
            return Math.min(delay, MAX_RETRY_DELAY_MS);
        }
    }
}
