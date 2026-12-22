package com.fongmi.android.tv.player.mpv;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DecoderMode;
import androidx.media3.common.DiscMenuController;
import androidx.media3.common.DolbyVisionOutputPolicy;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.audio.BufferedPlaybackPcmCapture;
import androidx.media3.common.audio.PlaybackPcmCapture;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.text.SubtitleContent;
import androidx.media3.common.text.SubtitleOffsets;
import androidx.media3.common.text.SubtitleSelectionState;
import androidx.media3.common.util.Consumer;
import androidx.media3.common.util.NullableType;
import androidx.media3.exoplayer.text.SubtitleTrackInfo;
import androidx.media3.mpvplayer.MpvPlayer;
import androidx.media3.mpvplayer.MpvPlayerConfig;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.player.audio.AudioSubtitleTranslation;
import com.fongmi.android.tv.player.audio.RealtimeAudioTranslation;
import com.fongmi.android.tv.player.effect.PlayerEffect;
import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.fongmi.android.tv.player.media.ConcatenatingUrl;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.media.PlaySpec;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.SubtitleSetting;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONException;

import java.util.List;

import okhttp3.WebSocket;

/**
 * mpv engine on the NewTV2 AAR. Core playback (build, setMediaItem,
 * Player interface) is the old AAR's; the newer private-variant
 * surface (scripts, motion interpolation, PCM capture, secondary
 * subtitles, subtitle content/offsets, end-trim, disc data source,
 * runtime Dolby Vision / audio-passthrough switching, verbose
 * logging) does not exist there and is degraded per method below,
 * mostly to app-layer state or an explicit unsupported result.
 */
public class MpvPlayerEngine implements PlayerEngine, Player.Listener {

    private final MpvErrorMessageProvider provider;
    private final MpvPlayerEffect effect;
    private final MpvScriptSession scripts;
    private final MpvPlayer player;
    private final AudioSubtitleTranslation audioTranslation;
    private boolean audioPassThrough;
    private @DolbyVisionOutputPolicy.Mode int dolbyVisionOutputPolicy;
    private boolean gpuNext;
    private boolean vulkan;
    private SubtitleOffsets subtitleOffsets = SubtitleOffsets.ZERO;
    @Nullable private TrackSelectionOverride requestedSecondarySelection;
    @Nullable private Runnable audioOutputListener;

    public MpvPlayerEngine(Player.Listener listener) {
        this(listener, RealtimeAudioTranslation::openSocket);
    }

    MpvPlayerEngine(Player.Listener listener, WebSocket.Factory translationSocket) {
        List<MpvScripts.Item> scriptItems = MpvUtil.readScripts();
        this.gpuNext = OutputSetting.isMpvGpuNext();
        this.vulkan = OutputSetting.isMpvVulkan();
        this.audioPassThrough = OutputSetting.isAudioPassThrough();
        this.dolbyVisionOutputPolicy = OutputSetting.getDolbyVisionOutputPolicy();
        MpvUtil.VideoOptions videoOptions = MpvUtil.getVideoOptions();
        MpvPlayerConfig config = MpvUtil.buildConfig(videoOptions);
        this.player = MpvUtil.buildPlayer(listener, config);
        // Degraded: no getPlaybackPcmCapture on the old AAR, so
        // realtime audio-subtitle translation has no PCM tap on mpv
        // and reports NATIVE_CAPTURE_UNAVAILABLE instead of running.
        this.audioTranslation = new AudioSubtitleTranslation(player, new BufferedPlaybackPcmCapture(unavailablePcmCapture()), translationSocket, this::getAudioTranslationOutputError);
        this.scripts = new MpvScriptSession(player, scriptItems);
        this.provider = new MpvErrorMessageProvider();
        this.effect = new MpvPlayerEffect(player);
        this.player.setAudioOutputListener(this::onAudioOutputChanged);
        this.player.addListener(this);
    }

    private static PlaybackPcmCapture unavailablePcmCapture() {
        return new PlaybackPcmCapture() {
            @Override
            public Status getStatus() {
                return Status.NATIVE_CAPTURE_UNAVAILABLE;
            }

            @Override
            public boolean startCapture(Object token, Sink sink) {
                return false;
            }

            @Override
            public void stopCapture(Object token) {
            }

            @Override
            public void drain(Runnable onDrained) {
                onDrained.run();
            }
        };
    }

    public static boolean isAvailable() {
        return MpvUtil.isAvailable();
    }

    @Override
    public Type getType() {
        return Type.MPV;
    }

    @Override
    public boolean needsRebuild() {
        boolean outputChanged = audioPassThrough != OutputSetting.isAudioPassThrough() || dolbyVisionOutputPolicy != OutputSetting.getDolbyVisionOutputPolicy();
        return outputChanged || gpuNext != OutputSetting.isMpvGpuNext() || vulkan != OutputSetting.isMpvVulkan();
    }

    public ListenableFuture<Boolean> setDolbyVisionOutputPolicy(@DolbyVisionOutputPolicy.Mode int policy) {
        // Degraded: no runtime setDolbyVisionOutputPolicy on the old
        // AAR. The policy is only read at engine build time through
        // MpvAndroidOptions, so the built value is deliberately left
        // stale: needsRebuild() then forces a rebuild (applying the
        // new policy) before the next playback. Not reloaded now.
        return Futures.immediateFuture(false);
    }

    public ListenableFuture<Void> setAudioPassThrough(boolean enabled) {
        // Degraded: same as setDolbyVisionOutputPolicy; audio
        // passthrough applies at the next engine rebuild through
        // MpvAndroidOptions, not to the running player.
        return Futures.immediateVoidFuture();
    }

    @Nullable
    public Boolean getPendingVideoOutput(MpvVideoOutputOption option) {
        // Degraded: the NewTV2 mpv AAR has no VideoOutputOption /
        // runtime video-output switching, so nothing is ever pending.
        return null;
    }

    public ListenableFuture<Void> setVideoOutput(MpvVideoOutputOption option, boolean enabled) {
        // Degraded: see getPendingVideoOutput. Cancelled so callers
        // revert their switches without showing an error. The saved
        // gpu-next/vulkan preferences still apply at engine build time
        // through MpvUtil config, and needsRebuild() still detects
        // preference changes made elsewhere.
        return Futures.immediateCancelledFuture();
    }

    @Override
    public Player getPlayer() {
        return player;
    }

    @Override
    @Nullable
    public DiscMenuController getDiscMenuController() {
        // Degraded: the old MpvPlayer does not implement
        // DiscMenuController, so disc menus are unavailable on mpv.
        return null;
    }

    @Override
    public int getAudioChannelCount() {
        return player.getAudioChannelCount();
    }

    @Override
    public void setAudioOutputListener(@Nullable Runnable listener) {
        audioOutputListener = listener;
    }

    private void onAudioOutputChanged() {
        effect.applyAudioEffect();
        audioTranslation.onOutputChanged();
        if (audioOutputListener != null) audioOutputListener.run();
    }

    @Override
    public AudioSubtitleTranslation getAudioSubtitleTranslation() {
        return audioTranslation;
    }

    @Override
    public int getAudioSubtitleTranslationError() {
        int error = getAudioTranslationOutputError();
        return error == AudioSubtitleTranslation.OUTPUT_PENDING ? R.string.audio_translation_pcm : error;
    }

    private int getAudioTranslationOutputError() {
        // Degraded: see unavailablePcmCapture.
        return AudioSubtitleTranslation.getOutputError(PlaybackPcmCapture.Status.NATIVE_CAPTURE_UNAVAILABLE);
    }

    @Override
    public PlayerEffect getEffect() {
        return effect;
    }

    @Override
    public void release() {
        audioTranslation.stop();
        scripts.release();
        player.removeListener(this);
        player.setAudioOutputListener(null);
        player.release();
    }

    @Override
    public void applySubtitleStyle() {
        MpvUtil.applySubtitleStyle(player);
    }

    @Override
    public void setSubtitleOutputVisibility(boolean primaryVisible, boolean secondaryVisible) {
        // Degraded: no setSubtitleOutputVisibility on the old AAR;
        // mpv-rendered subtitles cannot be hidden while a translated
        // overlay is shown, so both may be visible together.
    }

    public boolean runScript(MpvScripts.Item item) {
        return scripts.run(item);
    }

    public MpvScriptSession.Status getScriptStatus(String id) {
        return scripts.status(id);
    }

    public List<String> getScriptBindings() throws JSONException {
        return scripts.bindings();
    }

    public void reloadScripts(boolean reloadStartupScripts, String reloadButtonId) {
        scripts.reload(MpvUtil.readScripts(), reloadStartupScripts, reloadButtonId);
    }

    @Override
    public SubtitleSelectionState getSubtitleSelectionState() {
        // Degraded: no getSubtitleSelectionState / secondary-track
        // API on the old AAR. The primary selection is derived from
        // the player's current tracks at the app layer; the requested
        // secondary selection is remembered but never active, and no
        // secondary candidates are offered.
        return new SubtitleSelectionState(primaryTextSelection(), null, requestedSecondarySelection, List.of(), false);
    }

    @Nullable
    private TrackSelectionOverride primaryTextSelection() {
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < group.length; i++) {
                if (group.isTrackSelected(i)) return new TrackSelectionOverride(group.getMediaTrackGroup(), i);
            }
        }
        return null;
    }

    @Override
    public SubtitleContent getSubtitleContent(TrackSelectionOverride selection) {
        // Degraded: no whole-track subtitle content on mpv.
        return SubtitleContent.UNSUPPORTED;
    }

    @Override
    public SubtitleOffsets getSubtitleOffsets() {
        return subtitleOffsets;
    }

    @Override
    public void setSubtitleOffsets(SubtitleOffsets offsets) {
        // Degraded: stored at the app layer only; the old AAR cannot
        // shift mpv subtitle timing, and supportsSubtitleOffsets()
        // is false so the offset panel stays disabled on mpv.
        subtitleOffsets = offsets == null ? SubtitleOffsets.ZERO : offsets;
    }

    @Override
    public boolean supportsSubtitleOffsets() {
        return false;
    }

    @Override
    public void setSubtitleContentEnabled(boolean enabled) {
        // Degraded: no subtitle content extraction to enable.
    }

    @Override
    public boolean supportsSubtitleTranscript() {
        return false;
    }

    @Override
    public boolean canRetrySubtitleContent(Format format) {
        return false;
    }

    @Override
    public void retrySubtitleContent(Format format) {
        // Degraded: see getSubtitleContent.
    }

    @Override
    public void setSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        // Degraded: dual subtitles cannot be rendered by the old
        // AAR; the request is remembered for state reporting only.
        requestedSecondarySelection = SubtitleSetting.getSecondaryMode() == SubtitleSetting.SECONDARY_MODE_DEFAULT ? null : selection;
    }

    @Override
    public void restoreSecondarySubtitleSelection(@Nullable TrackSelectionOverride selection) {
        requestedSecondarySelection = selection;
    }

    @Override
    public void prepareForNewMedia() {
        requestedSecondarySelection = null;
    }

    @Nullable
    @Override
    public SubtitleTrackInfo getSubtitleTrackInfo(TrackSelectionOverride selection) {
        // App-layer replacement: a sidecar subtitle declared on the
        // current media item is still whole-file readable for
        // translation; embedded tracks have no extraction or live
        // output path on the old AAR.
        Uri external = getExternalSubtitleUri(selection);
        return external == null ? SubtitleTrackInfo.liveOnly(SubtitleTrackInfo.LiveOutput.NONE) : SubtitleTrackInfo.external(external);
    }

    @Override
    public SubtitleTrackInfo.LiveOutput getSubtitleLiveOutput(TrackSelectionOverride selection) {
        return SubtitleTrackInfo.LiveOutput.NONE;
    }

    @Override
    public Runnable observeSubtitleText(TrackSelectionOverride selection, Consumer<String> listener) {
        // Degraded: no live subtitle text observation on mpv, so
        // live text translation never receives cues here.
        return () -> {
        };
    }

    @Override
    public Runnable observeBitmapSubtitleOutput(TrackSelectionOverride selection, Consumer<CueGroup> listener) {
        // Degraded: no live bitmap subtitle observation on mpv, so
        // bitmap OCR translation never receives cues here.
        return () -> {
        };
    }

    @Nullable
    @Override
    public Uri getExternalSubtitleUri(TrackSelectionOverride selection) {
        if (selection == null || selection.trackIndices.size() != 1) return null;
        MediaItem item = player.getCurrentMediaItem();
        if (item == null || item.localConfiguration == null) return null;
        Format format = selection.mediaTrackGroup.getFormat(selection.trackIndices.get(0));
        for (MediaItem.SubtitleConfiguration subtitle : item.localConfiguration.subtitleConfigurations) {
            if (subtitle.id != null && subtitle.id.equals(format.id)) return subtitle.uri;
        }
        return null;
    }

    @Override
    public boolean canAddTranslatedSubtitle() {
        // Degraded: no addSubtitleUnselected on the old AAR, so a
        // translated subtitle cannot be published unselected (the
        // one-argument addSubtitle would hijack the primary track).
        return false;
    }

    @Override
    public boolean addTranslatedSubtitle(MediaItem.SubtitleConfiguration subtitle, Consumer<@NullableType TrackSelectionOverride> onCompleted) {
        return false;
    }

    @Override
    public void setEnding(long endingMs) {
        // Degraded: no end-trim on the old AAR. The ending value is
        // kept by PlayerManager/PlaySpec and the app-layer ending
        // check (VodPlaybackController) still ends playback; only
        // the player's own trimmed timeline is missing.
    }

    @Override
    public boolean isEndingManaged() {
        return false;
    }

    @Override
    public long getOriginalDurationMs() {
        // No trimming happens, so the player duration already is the
        // original duration; TIME_UNSET makes PlayerManager use it.
        return C.TIME_UNSET;
    }

    @Override
    public SubtitleAddition addSubtitle(Sub sub, Consumer<Boolean> onCompleted) {
        int state = player.getPlaybackState();
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return SubtitleAddition.REJECTED;
        // One-argument addSubtitle is what the old AAR has; it has
        // no completion callback, so the boolean result is reported
        // synchronously instead of on track publication.
        boolean added = player.addSubtitle(MediaItemFactory.buildSubConfig(sub));
        if (added) onCompleted.accept(true);
        return added ? SubtitleAddition.SUBMITTED : SubtitleAddition.REJECTED;
    }

    @Override
    public List<DecoderMode> getSupportedDecoderModes(@C.TrackType int trackType) {
        return trackType == C.TRACK_TYPE_VIDEO ? List.of(DecoderMode.AUTO, DecoderMode.HARDWARE, DecoderMode.FFMPEG) : List.of();
    }

    @Override
    @Nullable
    public DecoderMode getDecoderMode(@C.TrackType int trackType) {
        if (trackType != C.TRACK_TYPE_VIDEO) return null;
        // Degraded: the NewTV2 mpv AAR has no MpvDecoderMode, so the
        // mode cannot be pushed into the player at runtime. Report the
        // saved preference; hwdec selection stays with mpv config.
        return PlayerSetting.getDecoderMode(PlayerSetting.ENGINE_MPV, trackType);
    }

    @Override
    public void setDecoderMode(@C.TrackType int trackType, DecoderMode mode) {
        if (!getSupportedDecoderModes(trackType).contains(mode)) return;
        // Degraded: persist only (see getDecoderMode); the caller
        // already saves through PlayerSetting, this keeps the engine
        // contract without pretending the AAR applied it.
        PlayerSetting.putDecoderMode(PlayerSetting.ENGINE_MPV, trackType, mode);
    }

    @Override
    public void onTracksChanged(@NonNull Tracks tracks) {
        effect.applyVideoEffect();
    }

    private MediaItem createMediaItem(PlaySpec spec) {
        MediaItem item = MediaItemFactory.from(spec);
        List<ConcatenatingUrl.Segment> segments = ConcatenatingUrl.parse(item.localConfiguration.uri.toString());
        if (segments.isEmpty()) return item;
        // mpv natively supports edl:// URIs; build one directly
        // instead of the private MpvEdl builder absent from the AAR.
        // Each segment uses the %byte-length% escaping form so URLs
        // containing separators survive, with length in seconds.
        StringBuilder edl = new StringBuilder("edl://");
        for (int i = 0; i < segments.size(); i++) {
            ConcatenatingUrl.Segment segment = segments.get(i);
            if (i > 0) edl.append(';');
            edl.append('%').append(segment.url().length()).append('%').append(segment.url());
            edl.append(",length=").append(segment.durationMs() / 1000.0);
        }
        return item.buildUpon().setUri(Uri.parse(edl.toString())).build();
    }

    @Override
    public boolean setMediaItem(PlaySpec spec, long startPositionMs) {
        effect.applyVideoEffect();
        effect.clearAudioEffect();
        // Degraded: no setDiscDataSourceFactory on the old AAR, so
        // disc/ISO playback on mpv does not get the app data source
        // with the spec's headers/auth.
        player.setMediaItem(createMediaItem(spec), startPositionMs);
        setEnding(spec.getEnding());
        return true;
    }

    @Override
    public void stop() {
        player.stop();
    }

    @Override
    public String getErrorMessage(PlaybackException e) {
        return provider.get(e);
    }

    @Override
    public ErrorAction handleError(PlaybackException e) {
        return ErrorAction.FATAL;
    }
}
