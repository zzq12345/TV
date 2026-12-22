package androidx.media3.common.util;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Compatibility shim: reapplies saved track selections once tracks become
 * available, retrying on subsequent track changes until each selection
 * resolves. Semantics inferred from PlayerManager:
 * - restore() registers pending selections and tries immediately.
 * - onTracksChanged() retries still-pending selections.
 * - cancel(type, secondary) drops a pending selection (user changed it).
 * - clear() drops everything (new playback / engine switch).
 * Primary selections are applied through TrackSelectionParameters;
 * secondary (dual-subtitle) selections go through the consumer callback.
 * A selection whose finder returns null stays pending; a finder returning
 * an override with empty trackIndices means "explicitly none selected".
 */
public final class TrackSelectionRestorer {

    public static final class Selection {

        public final int trackType;
        public final boolean secondary;
        public final boolean selected;
        public final Function<Tracks, TrackSelectionOverride> finder;

        public Selection(int trackType, boolean secondary, boolean selected,
                         Function<Tracks, TrackSelectionOverride> finder) {
            this.trackType = trackType;
            this.secondary = secondary;
            this.selected = selected;
            this.finder = finder;
        }
    }

    private final List<Selection> pending = new ArrayList<>();
    @Nullable private Predicate<TrackSelectionOverride> secondaryRequested;

    public void restore(Player player, List<Selection> selections,
                        Consumer<TrackSelectionOverride> secondaryConsumer) {
        pending.clear();
        pending.addAll(selections);
        apply(player, player.getCurrentTracks(), secondaryConsumer);
    }

    public void onTracksChanged(Player player, Tracks tracks,
                                Consumer<TrackSelectionOverride> secondaryConsumer) {
        if (!pending.isEmpty()) apply(player, tracks, secondaryConsumer);
    }

    // 5.9.8: secondary selections are only restored while still
    // requested (the user may have changed/cleared them meanwhile).
    public void restore(Player player, List<Selection> selections,
                        Consumer<TrackSelectionOverride> secondaryConsumer,
                        Predicate<TrackSelectionOverride> secondaryRequested) {
        this.secondaryRequested = secondaryRequested;
        restore(player, selections, secondaryConsumer);
    }

    public void onTracksChanged(Player player, Tracks tracks,
                                Consumer<TrackSelectionOverride> secondaryConsumer,
                                Predicate<TrackSelectionOverride> secondaryRequested) {
        this.secondaryRequested = secondaryRequested;
        onTracksChanged(player, tracks, secondaryConsumer);
    }

    public void cancel(int trackType, boolean secondary) {
        pending.removeIf(selection -> selection.trackType == trackType
                && selection.secondary == secondary);
    }

    public void clear() {
        pending.clear();
    }

    /**
     * Resolves a saved primary selection against current tracks
     * (5.9.8), with the 5.9.3 TrackUtil semantics: a found
     * selection is applied as-is when it was selected, or as an
     * explicit empty override when it was not; a missing selected
     * track stays unresolved (null, retry on later track changes);
     * a missing unselected text track resolves to an explicit
     * empty override so subtitles stay off.
     */
    @Nullable
    public static TrackSelectionOverride resolvePrimaryOverride(
            Tracks tracks, int trackType, boolean selected,
            @Nullable TrackSelectionOverride found) {
        if (found != null) {
            return selected ? found
                    : new TrackSelectionOverride(found.mediaTrackGroup, List.of());
        }
        if (selected || trackType != C.TRACK_TYPE_TEXT) return null;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() == C.TRACK_TYPE_TEXT) {
                return new TrackSelectionOverride(group.getMediaTrackGroup(), List.of());
            }
        }
        return null;
    }

    private void apply(Player player, Tracks tracks,
                       Consumer<TrackSelectionOverride> secondaryConsumer) {
        if (tracks.isEmpty()) return;
        TrackSelectionParameters.Builder builder = null;
        List<Selection> resolved = new ArrayList<>();
        for (Selection selection : pending) {
            TrackSelectionOverride override = selection.finder.apply(tracks);
            if (override == null) continue;
            resolved.add(selection);
            if (selection.secondary) {
                if (secondaryRequested == null || secondaryRequested.test(override)) {
                    secondaryConsumer.accept(override);
                }
            } else {
                if (builder == null) builder = player.getTrackSelectionParameters().buildUpon();
                builder.setOverrideForType(override);
                if (selection.trackType == C.TRACK_TYPE_TEXT) {
                    builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, override.trackIndices.isEmpty());
                }
            }
        }
        pending.removeAll(resolved);
        if (builder != null) player.setTrackSelectionParameters(builder.build());
    }
}
