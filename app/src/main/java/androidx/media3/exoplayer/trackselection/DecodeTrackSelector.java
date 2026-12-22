package androidx.media3.exoplayer.trackselection;

import android.content.Context;
import android.util.Pair;

import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.exoplayer.DecoderManager;
import androidx.media3.exoplayer.DecoderMode;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.RendererConfiguration;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.BandwidthMeter;

/**
 * Compatibility shim: track selector that additionally honours the
 * {@link DecoderManager} decoder modes.
 *
 * <p>Public-API shape: {@code DefaultTrackSelector.selectTracks(
 * MappedTrackInfo, ...)} is {@code final} in public media3, so this
 * class cannot extend {@code DefaultTrackSelector} and post-process
 * its result. The public extension point for that is
 * {@link MappingTrackSelector}'s abstract {@code selectTracks(
 * MappedTrackInfo, ...)}: this selector extends it and delegates the
 * actual selection to an internal {@link DefaultTrackSelector}, then
 * applies the FFMPEG renderer move to the finished result (after
 * overrides/disabled flags, so a user override cannot silently undo
 * the move -- which is what overriding {@code selectAllTracks},
 * called before overrides are applied, would allow). Parameter
 * accessors used by the app ({@link #getParameters()},
 * {@link #buildUponParameters()}, {@code setParameters} overloads)
 * are forwarded to the delegate, so {@code getParameters()} still
 * returns a {@link DefaultTrackSelector.Parameters} instance.
 * Lifecycle ({@code init}/{@code release}/
 * {@code onParametersActivated}), audio attributes and the renderer
 * capabilities listener are likewise forwarded, with the same
 * invalidation listener registered on both this selector and the
 * delegate so parameter changes made directly on either invalidate
 * the player's selections.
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
 * the only available signal. Also note the delegate never receives
 * {@code onSelectionActivated} (final on MappingTrackSelector, called
 * on this selector), so the delegate's own currentMappedTrackInfo
 * stays null; selection itself receives mapped info per call and
 * {@link #getCurrentMappedTrackInfo()} on this selector is correct.
 */
public class DecodeTrackSelector extends MappingTrackSelector {

    private final DefaultTrackSelector delegate;
    @Nullable private volatile DecoderManager decoderManager;

    public DecodeTrackSelector(Context context) {
        super();
        this.delegate = new DefaultTrackSelector(context);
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

    @Override
    public DefaultTrackSelector.Parameters getParameters() {
        return delegate.getParameters();
    }

    public DefaultTrackSelector.Parameters.Builder buildUponParameters() {
        return delegate.buildUponParameters();
    }

    @Override
    public void setParameters(TrackSelectionParameters parameters) {
        // Forwarded: the delegate holds the authoritative parameters
        // and invalidates through the shared listener (see init).
        // Plain TrackSelectionParameters (e.g. from
        // Player.getTrackSelectionParameters().buildUpon()) are
        // accepted by the public DefaultTrackSelector.
        delegate.setParameters(parameters);
    }

    public void setParameters(DefaultTrackSelector.Parameters.Builder parametersBuilder) {
        delegate.setParameters(parametersBuilder.build());
    }

    @Override
    public boolean isSetParametersSupported() {
        return delegate.isSetParametersSupported();
    }

    @Override
    public void init(InvalidationListener listener, BandwidthMeter bandwidthMeter) {
        super.init(listener, bandwidthMeter);
        // The delegate is never handed to a player directly, so
        // initialise it here with the same listener: it needs the
        // bandwidth meter for adaptive selection, and parameter
        // changes made on the delegate must invalidate the player.
        delegate.init(listener, bandwidthMeter);
    }

    @Override
    public void onParametersActivated(@Nullable TrackSelectionParameters parameters) {
        super.onParametersActivated(parameters);
        delegate.onParametersActivated(parameters);
    }

    @Override
    public void release() {
        delegate.release();
        super.release();
    }

    @Override
    public void setAudioAttributes(AudioAttributes audioAttributes) {
        delegate.setAudioAttributes(audioAttributes);
    }

    @Nullable
    @Override
    public RendererCapabilities.Listener getRendererCapabilitiesListener() {
        return delegate.getRendererCapabilitiesListener();
    }

    /**
     * Public MappingTrackSelector hook. The delegate's final
     * {@code selectTracks} is invoked directly -- same package, so
     * the protected method is accessible -- and the FFMPEG renderer
     * move is applied to its finished result.
     */
    @Override
    protected Pair<RendererConfiguration[], ExoTrackSelection[]> selectTracks(
            MappedTrackInfo mappedTrackInfo,
            @RendererCapabilities.Capabilities int[][][] rendererFormatSupports,
            @RendererCapabilities.AdaptiveSupport int[] rendererMixedMimeTypeAdaptationSupport,
            MediaSource.MediaPeriodId mediaPeriodId,
            Timeline timeline) throws ExoPlaybackException {
        Pair<RendererConfiguration[], ExoTrackSelection[]> result = delegate.selectTracks(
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
