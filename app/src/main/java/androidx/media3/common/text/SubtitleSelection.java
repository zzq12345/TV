package androidx.media3.common.text;

import androidx.annotation.Nullable;
import androidx.media3.common.TrackSelectionOverride;

/**
 * Compatibility shim (added for the 5.9.8 port): result of applying a
 * primary subtitle selection, new in upstream 5.9.8.
 *
 * <p>Value object only, exactly as read by PlayerManager
 * ({@code applied}, {@code promotedSelection}). The producers are the
 * engines' subtitle controllers (LibassSubtitleController on Exo,
 * MpvPlayer on mpv); until those gain
 * {@code applyPrimaryTextTrackSelectionOverride}, an engine that
 * cannot apply the selection should return
 * {@link PrimaryResult#NOT_APPLIED} so PlayerManager leaves the saved
 * track state untouched.
 */
public final class SubtitleSelection {

    private SubtitleSelection() {
    }

    public static final class PrimaryResult {

        public static final PrimaryResult NOT_APPLIED = new PrimaryResult(false, null);

        /** True when the primary selection was applied to the player. */
        public final boolean applied;

        /**
         * The former secondary selection promoted to primary, when the
         * applied selection displaced it; null otherwise.
         */
        @Nullable
        public final TrackSelectionOverride promotedSelection;

        public PrimaryResult(boolean applied, @Nullable TrackSelectionOverride promotedSelection) {
            this.applied = applied;
            this.promotedSelection = promotedSelection;
        }
    }
}
