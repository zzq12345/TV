package androidx.media3.exoplayer.trackselection;

import android.content.Context;
import android.util.Pair;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackGroup;
import androidx.media3.exoplayer.DecoderManager;
import androidx.media3.exoplayer.DecoderMode;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.RendererConfiguration;
import androidx.media3.exoplayer.source.MediaSource;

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
 * {@link C#FORMAT_HANDLED} for every selected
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
        // Public TrackSelector.invalidate requires the (nullable)
        // parameters to activate; null re-evaluates with current ones.
        invalidate(null);
    }

    // setParameters(TrackSelectionParameters) and
    // setParameters(Parameters.Builder) are inherited from the public
    // DefaultTrackSelector, which also accepts plain
    // TrackSelectionParameters (e.g. from
    // Player.getTrackSelectionParameters().buildUpon()).

    /**
     * Public MappingTrackSelector hook: the player-facing
     * {@code selectTracks(RendererCapabilities[], TrackGroupArray, ...)}
     * is final and returns a TrackSelectorResult; subclasses customise
     * selection here, receiving the mapped groups and per-renderer
     * format supports, and return configurations + selections.
     */
    @Override
    protected Pair<RendererConfiguration[], ExoTrackSelection[]> selectTracks(
            MappedTrackInfo mappedTrackInfo,
            @RendererCapabilities.Capabilities int[][][] rendererFormatSupports,
            @RendererCapabilities.AdaptiveSupport int[] rendererMixedMimeTypeAdaptationSupport,
            MediaSource.MediaPeriodId mediaPeriodId,
            Timeline timeline) throws ExoPlaybackException {
        Pair<RendererConfiguration[], ExoTrackSelection[]> result = super.selectTracks(
                mappedTrackInfo, rendererFormatSupports,
                rendererMixedMimeTypeAdaptationSupport, mediaPeriodId, timeline);
        DecoderManager manager = decoderManager;
        if (manager == null) return result;
        RendererConfiguration[] configurations = result.first.clone();
        ExoTrackSelection[] selections = result.second.clone();
        applyFfmpegPreference(configurations, selections, mappedTrackInfo,
                C.TRACK_TYPE_AUDIO, manager.getAudioMode());
        applyFfmpegPreference(configurations, selections, mappedTrackInfo,
                C.TRACK_TYPE_VIDEO, manager.getVideoMode());
        return Pair.create(configurations, selections);
    }

    private static void applyFfmpegPreference(
            RendererConfiguration[] configurations,
            ExoTrackSelection[] selections,
            MappedTrackInfo mappedTrackInfo,
            @C.TrackType int trackType,
            DecoderMode mode) {
        if (mode != DecoderMode.FFMPEG) return;
        int first = -1;
        int second = -1;
        for (int i = 0; i < mappedTrackInfo.getRendererCount(); i++) {
            if (mappedTrackInfo.getRendererType(i) != trackType) continue;
            if (first == -1) first = i;
            else {
                second = i;
                break;
            }
        }
        if (first == -1 || second == -1) return;
        ExoTrackSelection selection = selections[first];
        if (selection == null || selections[second] != null) return;
        TrackGroup group = selection.getTrackGroup();
        int groupIndex = -1;
        for (int i = 0; i < mappedTrackInfo.getTrackGroups(second).length; i++) {
            if (mappedTrackInfo.getTrackGroups(second).get(i) == group) {
                groupIndex = i;
                break;
            }
        }
        if (groupIndex == -1) return;
        for (int i = 0; i < selection.length(); i++) {
            int support = mappedTrackInfo.getTrackSupport(
                    second, groupIndex, selection.getIndexInTrackGroup(i));
            if (support != C.FORMAT_HANDLED) return;
        }
        selections[second] = selection;
        selections[first] = null;
        // Move the renderer configuration (e.g. tunneling) with the
        // selection so the extension renderer keeps the same setup.
        configurations[second] = configurations[first];
        configurations[first] = RendererConfiguration.DEFAULT;
    }
}
