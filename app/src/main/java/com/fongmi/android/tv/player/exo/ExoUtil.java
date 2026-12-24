package com.fongmi.android.tv.player.exo;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PriorityTaskManager;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.decoder.ffmpeg.FfmpegMotionRenderersFactory;
import androidx.media3.exoplayer.DecoderManager;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.libass.LibassPlaybackSession;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager;
import androidx.media3.exoplayer.text.TextOutput;
import androidx.media3.exoplayer.text.TextRenderer;
import androidx.media3.exoplayer.trackselection.DecodeTrackSelector;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.track.TrackUtil;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.SpeedSetting;
import com.github.catvod.utils.Auth;

import java.util.ArrayList;
import java.util.List;

public final class ExoUtil {

    public static ExoPlayer buildPlayer(DefaultPreloadManager.Builder preloadManagerBuilder, PriorityTaskManager priorityTaskManager) {
        // Degraded: upstream sets setStuckRebufferingDetectionTimeoutMs
        // (15s) on the private variant. Public media3 1.11.2 only has
        // the coarser stuck-buffering detection (default 10 minutes),
        // which also covers initial buffering; applying 15s there
        // would kill slow-starting streams (e.g. loopback proxy
        // sources that need ~12s to first frame), so the public
        // default is kept and stuck rebuffering is not fast-failed.
        ExoPlayer.Builder playerBuilder = new ExoPlayer.Builder(App.get()).setSkipSilenceEnabled(SpeedSetting.isSkipSilence()).setPriorityTaskManager(priorityTaskManager);
        ExoPlayer player = preloadManagerBuilder.buildExoPlayer(playerBuilder);
        player.setAudioAttributes(AudioAttributes.DEFAULT, true);
        player.setHandleAudioBecomingNoisy(true);
        player.setPlayWhenReady(true);
        return player;
    }

    static LoadControl buildLoadControl(int maxPreloadBufferBytes) {
        int buffer = PlayerSetting.getBuffer();
        return new DefaultLoadControl.Builder()
                .setBufferDurationsMsForStreaming(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS * buffer, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS * buffer, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
                .setBufferDurationsMsForLocalPlayback(DefaultLoadControl.DEFAULT_MIN_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer, DefaultLoadControl.DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS)
                .setPlayerTargetBufferBytes(PlayerId.PRELOAD.name, maxPreloadBufferBytes)
                .build();
    }

    public static Auth.Context extractAuth(MediaItem item) {
        if (item.localConfiguration == null) return null;
        Object tag = item.localConfiguration.tag;
        if (tag instanceof MediaItemFactory.CmgTag cmg) return cmg.auth();
        return tag instanceof Auth.Context auth ? auth : null;
    }

    static void configureTrackSelector(DecodeTrackSelector trackSelector) {
        DefaultTrackSelector.Parameters.Builder builder = trackSelector.buildUponParameters();
        trackSelector.setParameters(TrackUtil.buildSelectionParameters(builder));
    }

    static RenderersFactory buildRenderersFactory() {
        return new ExoRenderersFactory(null, null, null, null, null, 0);
    }

    static RenderersFactory buildRenderersFactory(@Nullable AudioProcessor audioProcessor, @Nullable TextOutput secondaryTextOutput, @Nullable LibassPlaybackSession libassPlaybackSession, DecoderManager decoderManager, @Nullable PreferredDecoders preferredDecoders, int motionFps, boolean decoderPrewarmingEnabled) {
        // Upstream 5.9.8 configures the factory through private
        // DefaultRenderersFactory setters (setSecondaryTextOutput,
        // setAudioProcessors, LibassPlaybackSession
        // .configureRendererFactory). Public media3 has none of
        // those, so the 5.9.3 custom subclass below keeps doing the
        // same wiring through the protected build*Renderers /
        // buildAudioSink hooks; only the two setters that exist
        // (shim setEnableRuntimeUpdates, public prewarming) are
        // applied here.
        return new ExoRenderersFactory(audioProcessor, secondaryTextOutput, libassPlaybackSession, decoderManager, preferredDecoders, motionFps)
                .setEnableRuntimeUpdates(true)
                .experimentalSetEnableMediaCodecVideoRendererPrewarming(decoderPrewarmingEnabled);
    }

    /**
     * Preferred MediaCodec decoder names per track type (upstream
     * keeps this state in the private DecoderManager). Held by the
     * session, read by the renderers factory's MediaCodecSelector
     * on every codec query, so changes apply to renderers created
     * afterwards without rebuilding the factory.
     */
    static final class PreferredDecoders {

        private volatile String audio = "";
        private volatile String video = "";

        String get(@C.TrackType int trackType) {
            return switch (trackType) {
                case C.TRACK_TYPE_AUDIO -> audio;
                case C.TRACK_TYPE_VIDEO -> video;
                default -> "";
            };
        }

        void set(@C.TrackType int trackType, String name) {
            // A null name (no preference recorded) must not reach the
            // selector, which dereferences the preferred name per query.
            String preferred = name == null ? "" : name;
            if (trackType == C.TRACK_TYPE_AUDIO) audio = preferred;
            else if (trackType == C.TRACK_TYPE_VIDEO) video = preferred;
        }
    }

    private static AudioSink buildAudioSink(Context context, boolean enableFloatOutput, boolean enableAudioOutputPlaybackParams, @Nullable AudioProcessor audioProcessor) {
        DefaultAudioSink.Builder builder = new DefaultAudioSink.Builder(context).setEnableFloatOutput(enableFloatOutput).setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams);
        if (audioProcessor != null) builder.setAudioProcessors(new AudioProcessor[]{audioProcessor});
        return builder.build();
    }

    private static final class ExoRenderersFactory extends FfmpegMotionRenderersFactory {

        @Nullable private final AudioProcessor audioProcessor;
        @Nullable private final TextOutput secondaryTextOutput;
        @Nullable private final LibassPlaybackSession libassPlaybackSession;

        private ExoRenderersFactory(@Nullable AudioProcessor audioProcessor, @Nullable TextOutput secondaryTextOutput, @Nullable LibassPlaybackSession libassPlaybackSession, @Nullable DecoderManager decoderManager, @Nullable PreferredDecoders preferredDecoders, int motionFps) {
            super(App.get(), motionFps == 0 ? 60 : motionFps, 480, motionFps != 0);
            this.audioProcessor = audioProcessor;
            this.secondaryTextOutput = secondaryTextOutput;
            this.libassPlaybackSession = libassPlaybackSession;
            if (decoderManager != null) setDecoderManager(decoderManager);
            setPreferredDecoderSelector(decoderManager, preferredDecoders);
            setEnableDecoderFallback(true);
            setEnableSurfaceControlFrameRetention(true);
            // Degraded: extension renderers OFF (upstream turns them
            // ON when no DecoderManager is set). The only ffmpeg/mpegh
            // decoder AARs available to this build are old binaries
            // compiled against a much older media3; loading them into
            // public media3 1.11.2 risks binary-incompatibility
            // failures (IllegalState/NoSuchMethod on the playback
            // thread, surfaced as Failed Runtime Check) on every
            // stream. MediaCodec renderers handle HLS/VOD/live audio
            // and video; FFMPEG decoder mode therefore has no
            // extension renderer to move to and stays on MediaCodec
            // until a matching ffmpeg AAR exists.
            setExtensionRendererMode(EXTENSION_RENDERER_MODE_OFF);
            setAudioPassthroughEnabled(OutputSetting.isAudioPassThrough());
            setDolbyVisionOutputPolicy(OutputSetting.getDolbyVisionOutputPolicy());
            // Degraded: upstream also calls
            // experimentalSetEnableDolbyVisionHdr10PlusConversion(true)
            // (automatic Dolby Vision to HDR10+ conversion) and
            // experimentalSetEnableDolbyVisionP7Fel(true); neither
            // the public media3 1.11.2 factory nor the shim has
            // either method, so both stay OFF here -- no DV->HDR10+
            // conversion and no Profile 7 FEL enhancement. The
            // Dolby Vision output policy above is likewise only
            // recorded by the shim factory, not applied to a public
            // renderer. Do not report DV conversion as working.
        }

        /**
         * Wraps the DecoderManager mode filter (installed by
         * setDecoderManager) and moves the preferred decoder name
         * for the mime type's track type to the front of the
         * compatible list. If the named codec is not compatible
         * with this stream (or not in the secure/tunneling list
         * being queried) the order is left unchanged -- the
         * preference never makes an incompatible codec selectable.
         *
         * <p>AVS+ / AVS2 / AVS3 MIME types additionally get hardware
         * decoders ordered first (AvsHardware.hardwareFirst): AVS is
         * hardware-only here, and a software AVS codec must never
         * shadow the box chip. Installed even without a
         * PreferredDecoders (preload factory) so the AVS ordering
         * always applies; with neither preference nor AVS mime the
         * base order is returned unchanged.
         */
        private void setPreferredDecoderSelector(@Nullable DecoderManager decoderManager, @Nullable PreferredDecoders preferredDecoders) {
            MediaCodecSelector base = decoderManager != null ? decoderManager.createMediaCodecSelector() : MediaCodecSelector.DEFAULT;
            setMediaCodecSelector((mimeType, requiresSecureDecoder, requiresTunnelingDecoder) -> {
                List<MediaCodecInfo> infos = base.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
                infos = AvsHardware.hardwareFirst(mimeType, infos);
                if (preferredDecoders == null) return infos;
                String preferred = preferredDecoders.get(MimeTypes.isAudio(mimeType) ? C.TRACK_TYPE_AUDIO
                        : MimeTypes.isVideo(mimeType) ? C.TRACK_TYPE_VIDEO : C.TRACK_TYPE_UNKNOWN);
                if (preferred == null || preferred.isEmpty() || infos == null
                        || infos.size() < 2 || infos.get(0).name.equals(preferred)) return infos;
                List<MediaCodecInfo> reordered = new ArrayList<>(infos.size());
                for (MediaCodecInfo info : infos) if (info.name.equals(preferred)) reordered.add(info);
                if (reordered.isEmpty()) return infos;
                for (MediaCodecInfo info : infos) if (!info.name.equals(preferred)) reordered.add(info);
                return reordered;
            });
        }

        @Override
        protected void buildAudioRenderers(@NonNull Context context, @ExtensionRendererMode int extensionRendererMode, @NonNull MediaCodecSelector mediaCodecSelector, boolean enableDecoderFallback, @NonNull AudioSink audioSink, @NonNull Handler eventHandler, @NonNull AudioRendererEventListener eventListener, @NonNull ArrayList<Renderer> out) {
            // Upstream setEnableAudioDecoderFallback(false): audio
            // renderers never fall back, video fallback stays on.
            super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, false, audioSink, eventHandler, eventListener, out);
        }

        @Override
        protected AudioSink buildAudioSink(@NonNull Context context, boolean enableFloatOutput, boolean enableAudioOutputPlaybackParams) {
            return ExoUtil.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams, audioProcessor);
        }

        @Override
        protected void buildMiscellaneousRenderers(@NonNull Context context, @NonNull Handler eventHandler, int extensionRendererMode, @NonNull ArrayList<Renderer> out) {
            super.buildMiscellaneousRenderers(context, eventHandler, extensionRendererMode, out);
            if (libassPlaybackSession != null && libassPlaybackSession.isAvailable()) out.add(libassPlaybackSession.createClockRenderer());
        }

        @Override
        protected void buildTextRenderers(@NonNull Context context, @NonNull TextOutput output, @NonNull Looper outputLooper, int extensionRendererMode, @NonNull ArrayList<Renderer> out) {
            super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out);
            if (secondaryTextOutput != null) out.add(new TextRenderer(secondaryTextOutput, outputLooper));
        }
    }
}
