package androidx.media3.common.util;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;

import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Compatibility shim: finds the track matching a previously saved
 * selection. Matching strategy inferred from TrackUtil.findSelection:
 * prefer an exact format-signature match (the predicate), then fall back
 * to label/language/mime agreement, then to the saved ordinal position.
 * Returns null when no track of the type exists.
 */
public final class TrackSelectionMatcher {

    private TrackSelectionMatcher() {
    }

    @Nullable
    public static TrackSelectionOverride find(Tracks tracks, int trackType, int ordinal,
                                              @Nullable String label, @Nullable String language,
                                              @Nullable String mimeType,
                                              @Nullable Predicate<Format> signatureMatcher) {
        Tracks.Group exactGroup = null;
        int exactIndex = -1;
        Tracks.Group descriptiveGroup = null;
        int descriptiveIndex = -1;
        Tracks.Group ordinalGroup = null;
        int ordinalIndex = -1;
        int currentOrdinal = 0;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != trackType) continue;
            for (int i = 0; i < group.length; i++) {
                Format format = group.getTrackFormat(i);
                if (exactGroup == null && signatureMatcher != null && signatureMatcher.test(format)) {
                    exactGroup = group;
                    exactIndex = i;
                }
                if (descriptiveGroup == null
                        && Objects.equals(label, format.label)
                        && Objects.equals(language, format.language)
                        && Objects.equals(mimeType, format.sampleMimeType)
                        && (label != null || language != null || mimeType != null)) {
                    descriptiveGroup = group;
                    descriptiveIndex = i;
                }
                if (currentOrdinal == ordinal) {
                    ordinalGroup = group;
                    ordinalIndex = i;
                }
                currentOrdinal++;
            }
        }
        if (exactGroup != null) return override(exactGroup, exactIndex);
        if (descriptiveGroup != null) return override(descriptiveGroup, descriptiveIndex);
        if (ordinalGroup != null) return override(ordinalGroup, ordinalIndex);
        return null;
    }

    private static TrackSelectionOverride override(Tracks.Group group, int index) {
        return new TrackSelectionOverride(group.getMediaTrackGroup(), List.of(index));
    }
}
