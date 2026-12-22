package androidx.media3.common.text;

import androidx.media3.common.TrackSelectionOverride;

import java.util.List;
import java.util.Objects;

/**
 * Compatibility shim: snapshot of primary/secondary subtitle selection.
 *
 * <p>Half-implementation: the value object is complete (fields and
 * identity helpers exactly as read by PlayerManager, TrackDialog,
 * SubtitleSettingPanel, SubtitleOffsetPanel and PlaybackContentPanel),
 * but the producer lives inside the engines' subtitle controllers
 * (libass session on Exo, MpvPlayer on mpv). Until those batches land,
 * engines return {@link #EMPTY}: dual-subtitle role badges, secondary
 * track options and translation source selection stay inactive, while
 * primary subtitle playback is unaffected.
 *
 * <p>equals/hashCode are load-bearing: SubtitleOffsetPanel compares
 * snapshots to detect selection changes.
 */
public final class SubtitleSelectionState {

    public static final SubtitleSelectionState EMPTY =
            new SubtitleSelectionState(null, null, null, List.of(), false);

    /** Currently rendering primary selection, or null if none. */
    public final TrackSelectionOverride primarySelection;
    /** Currently rendering secondary selection, or null if inactive. */
    public final TrackSelectionOverride activeSecondarySelection;
    /** Secondary selection the user asked for, before engine resolution. */
    public final TrackSelectionOverride requestedSecondarySelection;
    /** Tracks eligible to become the secondary selection. */
    public final List<TrackSelectionOverride> secondaryCandidates;
    /** True when the requested secondary track was promoted to primary. */
    public final boolean secondaryPromotedToPrimary;

    public SubtitleSelectionState(TrackSelectionOverride primarySelection,
                                  TrackSelectionOverride activeSecondarySelection,
                                  TrackSelectionOverride requestedSecondarySelection,
                                  List<TrackSelectionOverride> secondaryCandidates,
                                  boolean secondaryPromotedToPrimary) {
        this.primarySelection = primarySelection;
        this.activeSecondarySelection = activeSecondarySelection;
        this.requestedSecondarySelection = requestedSecondarySelection;
        this.secondaryCandidates = secondaryCandidates == null ? List.of() : List.copyOf(secondaryCandidates);
        this.secondaryPromotedToPrimary = secondaryPromotedToPrimary;
    }

    public boolean isPrimary(TrackSelectionOverride selection) {
        return selection != null && selection.equals(primarySelection);
    }

    public boolean isActiveSecondary(TrackSelectionOverride selection) {
        return selection != null && selection.equals(activeSecondarySelection);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof SubtitleSelectionState that)) return false;
        return secondaryPromotedToPrimary == that.secondaryPromotedToPrimary
                && Objects.equals(primarySelection, that.primarySelection)
                && Objects.equals(activeSecondarySelection, that.activeSecondarySelection)
                && Objects.equals(requestedSecondarySelection, that.requestedSecondarySelection)
                && secondaryCandidates.equals(that.secondaryCandidates);
    }

    @Override
    public int hashCode() {
        return Objects.hash(primarySelection, activeSecondarySelection,
                requestedSecondarySelection, secondaryCandidates, secondaryPromotedToPrimary);
    }

    @Override
    public String toString() {
        return "SubtitleSelectionState{primary=" + primarySelection
                + ", activeSecondary=" + activeSecondarySelection
                + ", requestedSecondary=" + requestedSecondarySelection
                + ", candidates=" + secondaryCandidates.size()
                + ", promoted=" + secondaryPromotedToPrimary + '}';
    }
}
