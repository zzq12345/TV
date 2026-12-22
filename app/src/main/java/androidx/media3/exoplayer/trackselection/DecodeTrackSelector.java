package androidx.media3.exoplayer.trackselection;

import android.content.Context;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.exoplayer.DecoderManager;
import androidx.media3.exoplayer.DecoderMode;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.TrackGroupArray;

/**
 * Compatibility shim: {@link DefaultTrackSelector} that additionally
 * honours the {@link DecoderManager} decoder modes.
 *
 * <p>FFMPEG mode is applied for real: with
 * {@code EXTENSION_RENDERER_MODE_ON} the renderers factory puts the
 * MediaCodec renderer first and the extension (ffmpeg) renderer second
 * for each track type, and {@link DefaultTrackSelector} selects tracks
 * for the first suitable renderer. When the mode for a track type is
 * FFMPEG and a second renderer of that type exists and reports
 * {@link RendererCapabilities#FORMAT_HANDLED} for every selected
 * format, the selection is moved to that renderer. If the ffmpeg
 * renderer is absent or cannot handle the format, the MediaCodec
 * selection is kept, so playback never breaks.
 *
 * <p>HARDWARE/SOFTWARE modes are applied at codec level through
 * {@link DecoderManager#createMediaCodecSelector()} (installed by the
 * renderers factory), not here.
 *
 * <p>Assumption to verify on device: renderer order is core-then-
 * extension (true for the public DefaultRenderersFactory with
 * EXTENSION_RENDERER_MODE_ON, which ExoUtil sets). The public
 * RendererCapabilities API exposes no renderer identity, so order is
 * the only available signal.
 */
public class DecodeTrackSelector extends DefaultTrackSelector {

    @Nullable private volatile DecoderManager decoderManager;

    public DecodeTrackSelector(Context context) {
        super(context);
    }

    public void setDecoderManager(@Nullable DecoderManager decoderManager) {
        this.decoderManager = decoderManager;
    }

    @Nullable
    public DecoderManager getDecoderManager() {
        return decoderManager;
    }

    /** Forces track reselection (e.g. after a decoder-mode change). */
    public final void invalidateTrackSelections() {
        invalidate();
    }

    /**
     * Accepts the common {@link TrackSelectionParameters} type the app
     * passes (built from {@link #buildUponParameters()}, so it is a
     * {@link Parameters} instance at runtime). The public
     * DefaultTrackSelector only exposes the Parameters overload.
     */
    public void setParameters(TrackSelectionParameters parameters) {
        if (parameters instanceof Parameters defaultParameters) {
            super.setParameters(defaultParameters);
        } else {
            throw new IllegalArgumentException(
                    "Expected DefaultTrackSelector.Parameters, got " + parameters.getClass());
        }
    }

    public void setParameters(Parameters.Builder parametersBuilder) {
        super.setParameters(parametersBuilder.build());
    }

    @Override
    protected TrackSelection[] selectTracks(
            RendererCapabilities[] rendererCapabilities,
            TrackGroupArray[] rendererTrackGroupArrays,
            MediaSource.MediaPeriodId mediaPeriodId,
            Timeline timeline) throws ExoPlaybackException {
        TrackSelection[] selections = super.selectTracks(
                rendererCapabilities, rendererTrackGroupArrays, mediaPeriodId, timeline);
        DecoderManager manager = decoderManager;
        if (manager == null) return selections;
        applyFfmpegPreference(selections, rendererCapabilities, C.TRACK_TYPE_AUDIO, manager.getAudioMode());
        applyFfmpegPreference(selections, rendererCapabilities, C.TRACK_TYPE_VIDEO, manager.getVideoMode());
        return selections;
    }

    private static void applyFfmpegPreference(
            TrackSelection[] selections,
            RendererCapabilities[] rendererCapabilities,
            @C.TrackType int trackType,
            DecoderMode mode) {
        if (mode != DecoderMode.FFMPEG) return;
        int first = -1;
        int second = -1;
        for (int i = 0; i < rendererCapabilities.length; i++) {
            if (rendererCapabilities[i].getTrackType() != trackType) continue;
            if (first == -1) first = i;
            else {
                second = i;
                break;
            }
        }
        if (first == -1 || second == -1) return;
        TrackSelection selection = selections[first];
        if (selection == null || selections[second] != null) return;
        for (int i = 0; i < selection.length(); i++) {
            Format format = selection.getFormat(i);
            int support = RendererCapabilities.getFormatSupport(
                    rendererCapabilities[second].supportsFormat(format));
            if (support != RendererCapabilities.FORMAT_HANDLED) return;
        }
        selections[second] = selection;
        selections[first] = null;
    }
}
