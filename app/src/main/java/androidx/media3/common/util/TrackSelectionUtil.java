package androidx.media3.common.util;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;

import java.util.ArrayList;
import java.util.List;

/**
 * Compatibility shim: mpv-style audio track commands (ExoCommand).
 * Track identity is Format.id, matching the ids mpv exposes.
 * The trailing boolean of cycleTrack is inferred to mean "include the
 * disabled/no-track state in the cycle" (true for plain cycle, false when
 * cycling an explicit id list); this is the main unverified semantic here.
 */
public final class TrackSelectionUtil {

    private TrackSelectionUtil() {
    }

    private record Candidate(Tracks.Group group, int index, String id) {
    }

    public static boolean cycleTrack(Player player, int trackType, boolean forward,
                                     boolean includeDisabled) {
        return cycle(player, trackType, null, forward, includeDisabled);
    }

    public static boolean cycleTrack(Player player, int trackType, List<String> trackIds,
                                     boolean forward, boolean includeDisabled) {
        return cycle(player, trackType, trackIds, forward, includeDisabled);
    }

    public static boolean selectTrack(Player player, int trackType, String trackId) {
        Candidate candidate = findById(player.getCurrentTracks(), trackType, trackId);
        if (candidate == null) return false;
        applySelection(player, trackType, candidate);
        return true;
    }

    public static boolean setTrackTypeDisabled(Player player, int trackType, boolean disabled) {
        TrackSelectionParameters parameters = player.getTrackSelectionParameters();
        // Public API: disabledTrackTypes is an ImmutableSet field;
        // there is no getTrackTypeDisabled(int) accessor.
        if (parameters.disabledTrackTypes.contains(trackType) == disabled) return true;
        player.setTrackSelectionParameters(parameters.buildUpon()
                .setTrackTypeDisabled(trackType, disabled).build());
        return true;
    }

    public static boolean resetTrackSelection(Player player, int trackType) {
        TrackSelectionParameters parameters = player.getTrackSelectionParameters();
        TrackSelectionParameters.Builder builder = parameters.buildUpon()
                .setTrackTypeDisabled(trackType, false);
        for (TrackSelectionOverride override : parameters.overrides.values()) {
            if (override.getType() == trackType) builder.clearOverride(override.mediaTrackGroup);
        }
        player.setTrackSelectionParameters(builder.build());
        return true;
    }

    /**
     * The first selected track of the given type as a single-track
     * override, or null when none is selected (5.9.8).
     */
    @Nullable
    public static TrackSelectionOverride getFirstSelectedTrack(Tracks tracks, int trackType) {
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != trackType) continue;
            for (int i = 0; i < group.length; i++) {
                if (group.isTrackSelected(i)) {
                    return new TrackSelectionOverride(group.getMediaTrackGroup(), i);
                }
            }
        }
        return null;
    }

    /**
     * Applies a track selection override and enables its track type
     * (5.9.8). Returns false for a null selection.
     */
    public static boolean setTrackSelectionOverride(
            Player player, @Nullable TrackSelectionOverride selection) {
        if (selection == null) return false;
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(selection.getType(), false)
                .setOverrideForType(selection)
                .build());
        return true;
    }

    /** Clears all track overrides and re-enables every track type (5.9.8). */
    public static void resetTrackSelections(Player player) {
        TrackSelectionParameters parameters = player.getTrackSelectionParameters();
        TrackSelectionParameters.Builder builder = parameters.buildUpon().clearOverrides();
        for (int trackType : parameters.disabledTrackTypes) {
            builder.setTrackTypeDisabled(trackType, false);
        }
        player.setTrackSelectionParameters(builder.build());
    }

    private static boolean cycle(Player player, int trackType, @Nullable List<String> trackIds,
                                 boolean forward, boolean includeDisabled) {
        List<Candidate> candidates = candidates(player.getCurrentTracks(), trackType, trackIds);
        if (candidates.isEmpty()) return false;
        int size = candidates.size() + (includeDisabled ? 1 : 0);
        int current = currentPosition(player, trackType, candidates, includeDisabled);
        int next = Math.floorMod(current + (forward ? 1 : -1), size);
        if (includeDisabled && next == candidates.size()) {
            return setTrackTypeDisabled(player, trackType, true);
        }
        applySelection(player, trackType, candidates.get(next));
        return true;
    }

    private static int currentPosition(Player player, int trackType, List<Candidate> candidates,
                                       boolean includeDisabled) {
        if (player.getTrackSelectionParameters().disabledTrackTypes.contains(trackType)) {
            return includeDisabled ? candidates.size() : -1;
        }
        for (int i = 0; i < candidates.size(); i++) {
            Candidate candidate = candidates.get(i);
            if (candidate.group().isTrackSelected(candidate.index())) return i;
        }
        return -1;
    }

    private static List<Candidate> candidates(Tracks tracks, int trackType,
                                              @Nullable List<String> trackIds) {
        List<Candidate> all = new ArrayList<>();
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != trackType) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i)) continue;
                Format format = group.getTrackFormat(i);
                all.add(new Candidate(group, i, format.id));
            }
        }
        if (trackIds == null) return all;
        List<Candidate> filtered = new ArrayList<>();
        for (String id : trackIds) {
            for (Candidate candidate : all) {
                if (id.equals(candidate.id())) filtered.add(candidate);
            }
        }
        return filtered;
    }

    @Nullable
    private static Candidate findById(Tracks tracks, int trackType, String trackId) {
        for (Candidate candidate : candidates(tracks, trackType, null)) {
            if (trackId.equals(candidate.id())) return candidate;
        }
        return null;
    }

    private static void applySelection(Player player, int trackType, Candidate candidate) {
        TrackSelectionOverride override = new TrackSelectionOverride(
                candidate.group().getMediaTrackGroup(), List.of(candidate.index()));
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(trackType, false)
                .setOverrideForType(override)
                .build());
    }

}
