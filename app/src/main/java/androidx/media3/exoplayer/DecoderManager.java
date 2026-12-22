package androidx.media3.exoplayer;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.trackselection.DecodeTrackSelector;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Compatibility shim: holds the per-track-type {@link DecoderMode} and
 * applies it as far as the public media3 API allows.
 *
 * <p>Real implementation of the mode bookkeeping plus two application
 * hooks:
 * <ul>
 *   <li>{@link #createMediaCodecSelector()} filters the platform codec
 *       list for HARDWARE (hardware-accelerated only) and SOFTWARE
 *       (software-only only), falling back to the full list when the
 *       filter would leave nothing playable. The renderers factory
 *       (ffmpeg group shim) is expected to install this selector via
 *       {@code DefaultRenderersFactory.setMediaCodecSelector}.</li>
 *   <li>FFMPEG preference is applied by {@link DecodeTrackSelector},
 *       which moves the track selection to the extension (ffmpeg)
 *       renderer when one is present; registered selectors are
 *       invalidated whenever a mode changes so the change takes effect
 *       without rebuilding the player.</li>
 * </ul>
 *
 * <p>Degradation vs the private variant: HARDWARE/SOFTWARE filtering
 * only affects renderers created or reconfigured after the change (a
 * MediaCodec renderer that is already running keeps its codec until
 * the next format change / media item), because the public API has no
 * way to force a renderer to recreate its codec in place.
 */
public final class DecoderManager {

    private final List<DecodeTrackSelector> trackSelectors = new CopyOnWriteArrayList<>();
    private volatile DecoderMode audioMode;
    private volatile DecoderMode videoMode;
    @Nullable private volatile ExoPlayer player;

    public DecoderManager(DecoderMode audioMode, DecoderMode videoMode) {
        this.audioMode = audioMode == null ? DecoderMode.AUTO : audioMode;
        this.videoMode = videoMode == null ? DecoderMode.AUTO : videoMode;
    }

    public void attach(ExoPlayer player) {
        this.player = player;
    }

    public void detach() {
        player = null;
        trackSelectors.clear();
    }

    @Nullable
    public ExoPlayer getPlayer() {
        return player;
    }

    public DecoderMode getAudioMode() {
        return audioMode;
    }

    public DecoderMode getVideoMode() {
        return videoMode;
    }

    @Nullable
    public DecoderMode getMode(@C.TrackType int trackType) {
        return switch (trackType) {
            case C.TRACK_TYPE_AUDIO -> audioMode;
            case C.TRACK_TYPE_VIDEO -> videoMode;
            default -> null;
        };
    }

    public void selectAudioDecoder(DecoderMode mode) {
        if (mode == null || mode == audioMode) return;
        audioMode = mode;
        invalidateTrackSelectors();
    }

    public void selectVideoDecoder(DecoderMode mode) {
        if (mode == null || mode == videoMode) return;
        videoMode = mode;
        invalidateTrackSelectors();
    }

    public void registerTrackSelector(DecodeTrackSelector trackSelector) {
        trackSelector.setDecoderManager(this);
        if (!trackSelectors.contains(trackSelector)) trackSelectors.add(trackSelector);
    }

    private void invalidateTrackSelectors() {
        for (DecodeTrackSelector selector : trackSelectors) {
            selector.invalidateTrackSelections();
        }
    }

    /**
     * MediaCodec selector honouring HARDWARE/SOFTWARE modes. AUTO and
     * FFMPEG return the platform order unchanged (FFMPEG preference is
     * a renderer-level choice handled by the track selector; the
     * MediaCodec renderer remains the fallback).
     */
    public MediaCodecSelector createMediaCodecSelector() {
        return (mimeType, requiresSecureDecoder, requiresTunnelingDecoder) -> {
            List<MediaCodecInfo> infos = MediaCodecSelector.DEFAULT.getDecoderInfos(
                    mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
            DecoderMode mode = MimeTypes.isAudio(mimeType) ? audioMode
                    : MimeTypes.isVideo(mimeType) ? videoMode : DecoderMode.AUTO;
            if (mode != DecoderMode.HARDWARE && mode != DecoderMode.SOFTWARE) return infos;
            List<MediaCodecInfo> filtered = new ArrayList<>();
            for (MediaCodecInfo info : infos) {
                boolean software = info.softwareOnly
                        || info.name.startsWith("OMX.google.")
                        || info.name.startsWith("c2.android.");
                if (mode == DecoderMode.SOFTWARE ? software : info.hardwareAccelerated && !software) {
                    filtered.add(info);
                }
            }
            // Never leave the renderer with no codec at all: an
            // unplayable stream is worse than ignoring the preference.
            return filtered.isEmpty() ? infos : filtered;
        };
    }
}
