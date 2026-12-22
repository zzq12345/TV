package androidx.media3.exoplayer.trackselection;

import android.content.Context;
import android.util.Pair;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.RendererConfiguration;
import androidx.media3.exoplayer.trackselection.MappingTrackSelector.MappedTrackInfo;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.TrackGroupArray;

import com.google.common.base.Function;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * Compatibility shim: carries the user's saved audio-track preference
 * into preload track selection, so the preloaded next episode starts
 * with the same audio track the user picked for the current one.
 *
 * <p>Real implementation: selectors created here post-process the
 * {@link DecodeTrackSelector} result. While a preference is set, the
 * preference function is applied to a {@link Tracks} snapshot built
 * from the renderers' track groups; if it returns an override whose
 * group belongs to the audio renderer of the media being selected,
 * that track replaces the audio selection. The group-identity guard
 * (plus a media-id check when the timeline exposes it) keeps the
 * preference from hijacking the main player's current episode, whose
 * selector comes from the same factory.
 *
 * <p>Selection hook: {@link PreloadDecodeTrackSelector} overrides
 * {@link DecodeTrackSelector}'s {@code MappingTrackSelector}
 * {@code selectTracks(MappedTrackInfo, ...)} (the public extension
 * point; {@code DefaultTrackSelector}'s version is final), so the
 * timeline media-id guard and post-override replacement below keep
 * working exactly as written.
 *
 * <p>Degradation: only the first track index of the override is used
 * (audio overrides are single-track in practice), and the Tracks
 * snapshot reports every track as supported/selected, which is enough
 * for the restoration lookup the app performs.
 */
public final class PreloadAudioTrackSelection {

    private final List<WeakReference<DecodeTrackSelector>> selectors = new ArrayList<>();
    @Nullable private volatile MediaItem mediaItem;
    @Nullable private volatile Function<Tracks, TrackSelectionOverride> preference;

    public DecodeTrackSelector createTrackSelector(Context context) {
        DecodeTrackSelector selector = new PreloadDecodeTrackSelector(context);
        synchronized (selectors) {
            selectors.add(new WeakReference<>(selector));
        }
        return selector;
    }

    public void set(MediaItem mediaItem,
                    @Nullable Function<Tracks, TrackSelectionOverride> preference) {
        this.mediaItem = mediaItem;
        this.preference = preference;
    }

    public void update(MediaItem mediaItem,
                       @Nullable Function<Tracks, TrackSelectionOverride> preference) {
        set(mediaItem, preference);
        invalidateSelectors();
    }

    public void clear() {
        mediaItem = null;
        preference = null;
    }

    /** Main-player track parameters were restored; drop the preference. */
    public void onTrackParametersRestored(ExoPlayer player) {
        clear();
    }

    private void invalidateSelectors() {
        List<DecodeTrackSelector> live = new ArrayList<>();
        synchronized (selectors) {
            selectors.removeIf(reference -> reference.get() == null);
            for (WeakReference<DecodeTrackSelector> reference : selectors) {
                DecodeTrackSelector selector = reference.get();
                if (selector != null) live.add(selector);
            }
        }
        for (DecodeTrackSelector selector : live) selector.invalidateTrackSelections();
    }

    @Nullable
    private TrackSelectionOverride resolvePreference(
            MappedTrackInfo mappedTrackInfo,
            Timeline timeline,
            int[] audioRendererIndex) {
        Function<Tracks, TrackSelectionOverride> function = preference;
        MediaItem expected = mediaItem;
        if (function == null || expected == null) return null;
        if (!timeline.isEmpty()) {
            MediaItem windowItem = timeline.getWindow(0, new Timeline.Window()).mediaItem;
            if (windowItem != null && !expected.mediaId.equals(windowItem.mediaId)) return null;
        }
        int audioIndex = -1;
        TrackGroupArray[] rendererTrackGroupArrays =
                new TrackGroupArray[mappedTrackInfo.getRendererCount()];
        for (int i = 0; i < mappedTrackInfo.getRendererCount(); i++) {
            rendererTrackGroupArrays[i] = mappedTrackInfo.getTrackGroups(i);
            if (audioIndex == -1
                    && mappedTrackInfo.getRendererType(i) == C.TRACK_TYPE_AUDIO) {
                audioIndex = i;
            }
        }
        if (audioIndex == -1) return null;
        audioRendererIndex[0] = audioIndex;
        TrackSelectionOverride override = function.apply(buildTracks(rendererTrackGroupArrays));
        if (override == null || override.trackIndices.isEmpty()) return null;
        TrackGroupArray audioGroups = rendererTrackGroupArrays[audioIndex];
        for (int i = 0; i < audioGroups.length; i++) {
            if (audioGroups.get(i) == override.mediaTrackGroup) return override;
        }
        return null;
    }

    private static Tracks buildTracks(TrackGroupArray[] rendererTrackGroupArrays) {
        List<Tracks.Group> groups = new ArrayList<>();
        List<TrackGroup> seen = new ArrayList<>();
        for (TrackGroupArray array : rendererTrackGroupArrays) {
            for (int i = 0; i < array.length; i++) {
                TrackGroup group = array.get(i);
                // The same group is offered to every renderer of its
                // type; list it once so ordinal matching stays correct.
                boolean duplicate = false;
                for (TrackGroup existing : seen) {
                    if (existing == group) {
                        duplicate = true;
                        break;
                    }
                }
                if (duplicate) continue;
                seen.add(group);
                int[] trackSupport = new int[group.length];
                boolean[] trackSelected = new boolean[group.length];
                for (int j = 0; j < group.length; j++) {
                    trackSupport[j] = C.FORMAT_HANDLED;
                    trackSelected[j] = true;
                }
                groups.add(new Tracks.Group(group, false, trackSupport, trackSelected));
            }
        }
        return new Tracks(groups);
    }

    private final class PreloadDecodeTrackSelector extends DecodeTrackSelector {

        PreloadDecodeTrackSelector(Context context) {
            super(context);
        }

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
            ExoTrackSelection[] selections = result.second.clone();
            int[] audioRendererIndex = {-1};
            TrackSelectionOverride override = resolvePreference(
                    mappedTrackInfo, timeline, audioRendererIndex);
            if (override != null && audioRendererIndex[0] != -1) {
                // Prefer the renderer DecodeTrackSelector actually
                // selected audio on (the extension/ffmpeg renderer in
                // FFMPEG mode) over the first audio renderer, so the
                // preload preference does not undo the decoder-mode
                // renderer move.
                int target = audioRendererIndex[0];
                for (int i = 0; i < selections.length; i++) {
                    if (selections[i] != null
                            && mappedTrackInfo.getRendererType(i) == C.TRACK_TYPE_AUDIO) {
                        target = i;
                        break;
                    }
                }
                selections[target] = new FixedTrackSelection(
                        override.mediaTrackGroup, override.trackIndices.get(0));
            }
            return Pair.create(result.first, selections);
        }
    }
}
