package androidx.media3.exoplayer.trackselection;

import android.content.Context;
import android.util.Pair;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.RendererConfiguration;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.BandwidthMeter;
import androidx.media3.exoplayer.source.TrackGroupArray;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Compatibility shim: track selector that additionally selects a
 * secondary text track for the second text renderer (dual subtitles).
 *
 * <p>Real implementation by delegation: the delegate selector created
 * by the wrapped factory (the session's {@link DecodeTrackSelector},
 * including decoder-mode and preload-audio behaviour) performs the
 * primary selection; this selector then fills the second text
 * renderer's selection from the shared secondary state held by
 * {@link Factory}:
 * <ul>
 *   <li>an explicit override (set through the libass subtitle
 *       controller) is selected as-is when its group is present;</li>
 *   <li>otherwise, when auto-selection is enabled and a primary text
 *       track is selected, the first supported text track that differs
 *       from the primary (preferring a different language) is
 *       selected.</li>
 * </ul>
 *
 * <p>This class extends {@link DefaultTrackSelector} so that
 * {@code Player.get/setTrackSelectionParameters} keep working, and
 * forwards parameter reads/writes to the delegate so the parameters
 * the session configures on the delegate (tunneling, preferred
 * languages, overrides) stay authoritative.
 *
 * <p>Degradation vs the private variant: auto-selection is a simple
 * language-difference heuristic (no role/forced-flag ranking beyond
 * skipping forced tracks), and secondary selection is not reflected
 * in {@code Player.getCurrentTracks()} selected flags beyond what the
 * renderer assignment itself reports.
 */
public final class SecondaryTextTrackSelector extends DefaultTrackSelector {

    private final TrackSelector delegate;
    private final Factory factory;

    SecondaryTextTrackSelector(Context context, TrackSelector delegate, Factory factory) {
        super(context);
        this.delegate = delegate;
        this.factory = factory;
        if (delegate instanceof DefaultTrackSelector defaultDelegate) {
            super.setParameters(defaultDelegate.getParameters());
        }
    }

    @Override
    public Parameters getParameters() {
        return delegate instanceof DefaultTrackSelector defaultDelegate
                ? defaultDelegate.getParameters() : super.getParameters();
    }

    @Override
    public Parameters.Builder buildUponParameters() {
        return delegate instanceof DefaultTrackSelector defaultDelegate
                ? defaultDelegate.buildUponParameters() : super.buildUponParameters();
    }

    /**
     * The delegate performs the actual selection, so parameters are
     * forwarded to it; its invalidation reaches the player because
     * {@link #init} registers the same listener on the delegate. This
     * selector's own parameter state is synced back in
     * {@link #onParametersActivated}.
     */
    @Override
    public void setParameters(TrackSelectionParameters parameters) {
        delegate.setParameters(parameters);
    }

    @Override
    public void setParameters(Parameters.Builder parametersBuilder) {
        setParameters(parametersBuilder.build());
    }

    @Override
    public void init(InvalidationListener listener, BandwidthMeter bandwidthMeter) {
        super.init(listener, bandwidthMeter);
        // The delegate is created fresh for this selector by Factory
        // and is never handed to a player directly, so initialise it
        // here: it needs the bandwidth meter for adaptive selection
        // and the listener so parameter/decoder-mode changes made
        // directly on the delegate (the session holds references to
        // it) invalidate the player's selections.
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

    /** Forces track reselection (e.g. after secondary state changes). */
    public void invalidateTrackSelections() {
        invalidate(null);
    }

    /**
     * Public MappingTrackSelector hook (the player-facing selectTracks
     * is final). The delegate's own hook is invoked directly -- same
     * package, so the protected method is accessible -- preserving
     * decoder-mode (ffmpeg renderer move) and preload-audio behaviour;
     * the secondary text selection is then filled in.
     */
    @Override
    protected Pair<RendererConfiguration[], ExoTrackSelection[]> selectTracks(
            MappedTrackInfo mappedTrackInfo,
            @RendererCapabilities.Capabilities int[][][] rendererFormatSupports,
            @RendererCapabilities.AdaptiveSupport int[] rendererMixedMimeTypeAdaptationSupport,
            MediaSource.MediaPeriodId mediaPeriodId,
            Timeline timeline) throws ExoPlaybackException {
        Pair<RendererConfiguration[], ExoTrackSelection[]> result =
                delegate instanceof DefaultTrackSelector defaultDelegate
                        ? defaultDelegate.selectTracks(mappedTrackInfo, rendererFormatSupports,
                                rendererMixedMimeTypeAdaptationSupport, mediaPeriodId, timeline)
                        : super.selectTracks(mappedTrackInfo, rendererFormatSupports,
                                rendererMixedMimeTypeAdaptationSupport, mediaPeriodId, timeline);
        ExoTrackSelection[] selections = result.second.clone();
        applySecondaryTextSelection(selections, mappedTrackInfo);
        return Pair.create(result.first, selections);
    }

    private void applySecondaryTextSelection(
            ExoTrackSelection[] selections,
            MappedTrackInfo mappedTrackInfo) {
        int primaryIndex = -1;
        int secondaryIndex = -1;
        for (int i = 0; i < mappedTrackInfo.getRendererCount(); i++) {
            if (mappedTrackInfo.getRendererType(i) != C.TRACK_TYPE_TEXT) continue;
            if (primaryIndex == -1) primaryIndex = i;
            else {
                secondaryIndex = i;
                break;
            }
        }
        if (secondaryIndex == -1 || selections[secondaryIndex] != null) return;
        TrackGroupArray textGroups = mappedTrackInfo.getTrackGroups(secondaryIndex);
        TrackSelectionOverride override = factory.getSecondaryTextTrackSelectionOverride();
        if (override != null && !override.trackIndices.isEmpty()) {
            for (int i = 0; i < textGroups.length; i++) {
                if (textGroups.get(i) == override.mediaTrackGroup) {
                    selections[secondaryIndex] = new FixedTrackSelection(
                            override.mediaTrackGroup, override.trackIndices.get(0));
                    return;
                }
            }
            return;
        }
        if (!factory.isSecondaryTextTrackAutoSelectionEnabled()) return;
        ExoTrackSelection primary = primaryIndex == -1 ? null : selections[primaryIndex];
        if (primary == null || primary.length() == 0) return;
        Format primaryFormat = primary.getFormat(0);
        FixedTrackSelection fallback = null;
        for (int i = 0; i < textGroups.length; i++) {
            TrackGroup group = textGroups.get(i);
            for (int j = 0; j < group.length; j++) {
                if (group == primary.getTrackGroup() && j == primary.getIndexInTrackGroup(0)) continue;
                Format format = group.getFormat(j);
                if ((format.selectionFlags & C.SELECTION_FLAG_FORCED) != 0) continue;
                int support = mappedTrackInfo.getTrackSupport(secondaryIndex, i, j);
                if (support != C.FORMAT_HANDLED) continue;
                FixedTrackSelection candidate = new FixedTrackSelection(group, j);
                if (!Objects.equals(format.language, primaryFormat.language)) {
                    selections[secondaryIndex] = candidate;
                    return;
                }
                if (fallback == null) fallback = candidate;
            }
        }
        selections[secondaryIndex] = fallback;
    }

    /**
     * Creates {@link SecondaryTextTrackSelector}s wrapping selectors
     * from the delegate factory, and holds the secondary-selection
     * state shared by every created selector (main player and preload
     * player alike). The libass subtitle controller drives the state
     * through {@link #setSecondaryTextTrackSelectionOverride} and
     * {@link #setSecondaryTextTrackAutoSelectionEnabled}.
     */
    public static final class Factory implements TrackSelector.Factory {

        private final TrackSelector.Factory delegateFactory;
        private final List<WeakReference<SecondaryTextTrackSelector>> selectors = new ArrayList<>();
        @Nullable private volatile TrackSelectionOverride secondaryOverride;
        private volatile boolean autoSelectionEnabled;

        public Factory(TrackSelector.Factory delegateFactory) {
            this.delegateFactory = delegateFactory;
        }

        @Override
        public TrackSelector createTrackSelector(Context context) {
            SecondaryTextTrackSelector selector = new SecondaryTextTrackSelector(
                    context, delegateFactory.createTrackSelector(context), this);
            synchronized (selectors) {
                selectors.add(new WeakReference<>(selector));
            }
            return selector;
        }

        public TrackSelector.Factory getDelegateFactory() {
            return delegateFactory;
        }

        public void setSecondaryTextTrackSelectionOverride(
                @Nullable TrackSelectionOverride override) {
            if (Objects.equals(secondaryOverride, override)) return;
            secondaryOverride = override;
            invalidateSelectors();
        }

        @Nullable
        public TrackSelectionOverride getSecondaryTextTrackSelectionOverride() {
            return secondaryOverride;
        }

        public void setSecondaryTextTrackAutoSelectionEnabled(boolean enabled) {
            if (autoSelectionEnabled == enabled) return;
            autoSelectionEnabled = enabled;
            invalidateSelectors();
        }

        public boolean isSecondaryTextTrackAutoSelectionEnabled() {
            return autoSelectionEnabled;
        }

        private void invalidateSelectors() {
            List<SecondaryTextTrackSelector> live = new ArrayList<>();
            synchronized (selectors) {
                selectors.removeIf(reference -> reference.get() == null);
                for (WeakReference<SecondaryTextTrackSelector> reference : selectors) {
                    SecondaryTextTrackSelector selector = reference.get();
                    if (selector != null) live.add(selector);
                }
            }
            for (SecondaryTextTrackSelector selector : live) selector.invalidateTrackSelections();
        }
    }
}
