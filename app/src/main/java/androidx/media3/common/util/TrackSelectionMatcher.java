package androidx.media3.common.util;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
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

    /**
     * Stable signature of a format for saved-selection matching
     * (5.9.8): length-prefixed descriptive fields, so equal keys
     * mean the same track description across sessions.
     */
    public static String getFormatKey(Format format) {
        StringBuilder key = new StringBuilder();
        appendField(key, format.id);
        appendField(key, format.label);
        appendField(key, format.codecs);
        appendField(key, format.language);
        appendField(key, format.sampleMimeType);
        appendField(key, format.containerMimeType);
        key.append(format.width).append(',')
                .append(format.height).append(',')
                .append(format.sampleRate).append(',')
                .append(format.channelCount).append(',')
                .append(format.bitrate).append(',')
                .append(format.roleFlags).append(',')
                .append(format.selectionFlags);
        return key.toString();
    }

    private static void appendField(StringBuilder key, @Nullable String value) {
        if (value == null) key.append("-1:");
        else key.append(value.length()).append(':').append(value);
        key.append(',');
    }

    /** The first format of a selection, or null when it selects nothing (5.9.8). */
    @Nullable
    public static Format getFormat(TrackSelectionOverride selection) {
        if (selection == null || selection.trackIndices.isEmpty()) return null;
        int index = selection.trackIndices.get(0);
        return index < 0 || index >= selection.mediaTrackGroup.length
                ? null : selection.mediaTrackGroup.getFormat(index);
    }

    /**
     * Ordinal of a selection among tracks of its type, counting
     * every track in group order (the same counting {@link #find}
     * uses for its ordinal fallback), or {@link C#INDEX_UNSET}
     * when the selection is not in {@code tracks} (5.9.8).
     */
    public static int getTrackOrdinal(Tracks tracks, TrackSelectionOverride selection) {
        if (selection == null || selection.trackIndices.isEmpty()) return C.INDEX_UNSET;
        int ordinal = 0;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != selection.getType()) continue;
            if (group.getMediaTrackGroup().equals(selection.mediaTrackGroup)) {
                int index = selection.trackIndices.get(0);
                return index < 0 || index >= group.length ? C.INDEX_UNSET : ordinal + index;
            }
            ordinal += group.length;
        }
        return C.INDEX_UNSET;
    }

    /**
     * Finds the text track whose external subtitle URI (from
     * {@code uriGetter}) equals {@code uri}, or null (5.9.8).
     */
    @Nullable
    public static TrackSelectionOverride findExternalSubtitle(
            Tracks tracks, Uri uri,
            Function<TrackSelectionOverride, Uri> uriGetter) {
        if (uri == null) return null;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < group.length; i++) {
                TrackSelectionOverride candidate = override(group, i);
                if (uri.equals(uriGetter.apply(candidate))) return candidate;
            }
        }
        return null;
    }

    private static TrackSelectionOverride override(Tracks.Group group, int index) {
        return new TrackSelectionOverride(group.getMediaTrackGroup(), List.of(index));
    }
}
