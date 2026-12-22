package androidx.media3.exoplayer.libass;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.text.SubtitleContent;
import androidx.media3.common.text.SubtitleSelectionState;
import androidx.media3.common.util.Consumer;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.text.SecondaryTextOutput;
import androidx.media3.exoplayer.text.SubtitleTrackInfo;
import androidx.media3.exoplayer.text.SubtitleTranscriptSession;
import androidx.media3.exoplayer.trackselection.SecondaryTextTrackSelector;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Compatibility shim: subtitle selection/content controller that used to
 * coordinate libass rendering, dual subtitles and transcript content.
 *
 * <p>What really works without native libass:
 * <ul>
 *   <li>Selection state is derived from the player's current tracks
 *   (primary = selected text track, candidates = other text tracks,
 *   requested/auto secondary tracked here). If the
 *   SecondaryTextTrackSelector batch actually selects a second text
 *   track, it is reported as the active secondary.</li>
 *   <li>Whole-track content delegates to {@link SubtitleTranscriptSession}
 *   (captured cues / asynchronous sidecar loading).</li>
 *   <li>Live text/bitmap observation routes through
 *   {@link Player.Listener#onCues} for the primary track and
 *   {@link SecondaryTextOutput} for the secondary track, so live
 *   translation keeps receiving cues.</li>
 *   <li>Track info reports sidecar URI, embedded Matroska extraction
 *   eligibility (local .mkv/.mka/.webm file + numeric track id) and
 *   live-output kind for the translation UI.</li>
 * </ul>
 *
 * <p>Secondary selection requests are forwarded to the
 * SecondaryTextTrackSelector factory's shared state, so the second
 * text renderer really renders the requested/auto secondary track.
 * ASS styling is plain cue rendering (see {@link LibassPlaybackSession}).
 */
public final class LibassSubtitleController implements AutoCloseable {

    private final ExoPlayer player;
    private final LibassPlaybackSession session;
    @Nullable
    private final SecondaryTextTrackSelector.Factory secondaryTextTrackSelectorFactory;
    private final SecondaryTextOutput secondaryTextOutput;
    @Nullable
    private final Predicate<Format> canAutoSelectSubtitle;

    @Nullable
    private TrackSelectionOverride requestedSecondarySelection;
    private boolean secondaryAutoSelectionEnabled;
    private boolean closed;

    public LibassSubtitleController(ExoPlayer player,
                                    LibassPlaybackSession session,
                                    @Nullable SecondaryTextTrackSelector.Factory secondaryTextTrackSelectorFactory,
                                    SecondaryTextOutput secondaryTextOutput,
                                    @Nullable Predicate<Format> canAutoSelectSubtitle) {
        this.player = player;
        this.session = session;
        this.secondaryTextTrackSelectorFactory = secondaryTextTrackSelectorFactory;
        this.secondaryTextOutput = secondaryTextOutput;
        this.canAutoSelectSubtitle = canAutoSelectSubtitle;
    }

    public ExoPlayer getPlayer() {
        return player;
    }

    public LibassPlaybackSession getSession() {
        return session;
    }

    public SecondaryTextOutput getSecondaryTextOutput() {
        return secondaryTextOutput;
    }

    @Nullable
    public SecondaryTextTrackSelector.Factory getSecondaryTextTrackSelectorFactory() {
        return secondaryTextTrackSelectorFactory;
    }

    // --- Secondary selection ---

    public synchronized void setSecondaryTextTrackSelectionOverride(@Nullable TrackSelectionOverride selection) {
        requestedSecondarySelection = selection;
        if (secondaryTextTrackSelectorFactory != null) {
            secondaryTextTrackSelectorFactory.setSecondaryTextTrackSelectionOverride(selection);
        }
    }

    @Nullable
    public synchronized TrackSelectionOverride getRequestedSecondarySelection() {
        return requestedSecondarySelection;
    }

    public synchronized void setSecondaryTextTrackAutoSelectionEnabled(boolean enabled) {
        secondaryAutoSelectionEnabled = enabled;
        if (secondaryTextTrackSelectorFactory != null) {
            secondaryTextTrackSelectorFactory.setSecondaryTextTrackAutoSelectionEnabled(enabled);
        }
    }

    public synchronized boolean isSecondaryTextTrackAutoSelectionEnabled() {
        return secondaryAutoSelectionEnabled;
    }

    /**
     * Sets the secondary selection together with its auto-selection
     * mode (5.9.8). An explicit selection is kept even when auto
     * selection is off (restore path).
     */
    public synchronized void setSecondaryTextTrackSelection(
            boolean autoSelectionEnabled, @Nullable TrackSelectionOverride selection) {
        setSecondaryTextTrackAutoSelectionEnabled(autoSelectionEnabled);
        setSecondaryTextTrackSelectionOverride(selection);
    }

    /**
     * Applies a primary text selection to the player (5.9.8). When
     * the selection was the requested secondary, it is promoted:
     * the secondary request is cleared and the result reports the
     * promoted selection so the caller can persist the swap. An
     * empty-track selection disables text tracks.
     */
    public synchronized androidx.media3.common.text.SubtitleSelection.PrimaryResult
            applyPrimaryTextTrackSelectionOverride(@Nullable TrackSelectionOverride selection) {
        if (closed || selection == null) {
            return androidx.media3.common.text.SubtitleSelection.PrimaryResult.NOT_APPLIED;
        }
        TrackSelectionOverride promoted = selection.equals(requestedSecondarySelection)
                ? selection : null;
        if (promoted != null) setSecondaryTextTrackSelectionOverride(null);
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, selection.trackIndices.isEmpty())
                .setOverrideForType(selection)
                .build());
        return new androidx.media3.common.text.SubtitleSelection.PrimaryResult(true, promoted);
    }

    public SubtitleSelectionState getSubtitleSelectionState() {
        List<TrackSelectionOverride> selected = new ArrayList<>();
        List<TrackSelectionOverride> candidates = new ArrayList<>();
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < group.length; i++) {
                TrackSelectionOverride override =
                        new TrackSelectionOverride(group.getMediaTrackGroup(), i);
                if (group.isTrackSelected(i)) selected.add(override);
                else candidates.add(override);
            }
        }
        TrackSelectionOverride primary = selected.isEmpty() ? null : selected.get(0);
        TrackSelectionOverride requested;
        boolean autoEnabled;
        synchronized (this) {
            requested = requestedSecondarySelection;
            autoEnabled = secondaryAutoSelectionEnabled;
        }
        boolean promoted = requested != null && requested.equals(primary);
        TrackSelectionOverride activeSecondary = null;
        if (selected.size() > 1) {
            // The track selector really selected a second text track.
            activeSecondary = selected.get(1);
        } else if (requested != null && !promoted && containsSelection(candidates, requested)) {
            activeSecondary = requested;
        } else if (autoEnabled) {
            activeSecondary = autoSelectSecondary(primary, candidates);
        }
        if (activeSecondary != null) candidates.remove(activeSecondary);
        return new SubtitleSelectionState(primary, activeSecondary, requested, candidates, promoted);
    }

    @Nullable
    private TrackSelectionOverride autoSelectSecondary(@Nullable TrackSelectionOverride primary,
                                                       List<TrackSelectionOverride> candidates) {
        String primaryLanguage = primary == null ? null : formatOf(primary).language;
        for (TrackSelectionOverride candidate : candidates) {
            Format format = formatOf(candidate);
            if (canAutoSelectSubtitle != null && !canAutoSelectSubtitle.test(format)) continue;
            if (primaryLanguage != null && primaryLanguage.equals(format.language)) continue;
            return candidate;
        }
        return null;
    }

    private static boolean containsSelection(List<TrackSelectionOverride> selections,
                                             TrackSelectionOverride target) {
        for (TrackSelectionOverride selection : selections) {
            if (selection.equals(target)) return true;
        }
        return false;
    }

    // --- Track info / content ---

    @Nullable
    public SubtitleTrackInfo getSubtitleTrackInfo(TrackSelectionOverride selection,
                                                  SubtitleTranscriptSession transcriptSession) {
        Format format = formatOf(selection);
        if (format == null) return null;
        MediaItem.SubtitleConfiguration external = transcriptSession == null
                ? null : transcriptSession.getExternalSubtitle(format);
        if (external != null) return SubtitleTrackInfo.external(external.uri);
        String embeddedMimeType = null;
        int matroskaTrackNumber = C.INDEX_UNSET;
        MediaItem item = transcriptSession == null ? null : transcriptSession.getCurrentMediaItem();
        if (item != null && item.localConfiguration != null
                && isLocalMatroska(item.localConfiguration.uri) && isSubtitleMimeType(format.sampleMimeType)) {
            Integer trackNumber = parseTrackNumber(format.id);
            if (trackNumber != null) {
                embeddedMimeType = format.sampleMimeType;
                matroskaTrackNumber = trackNumber;
            }
        }
        SubtitleTrackInfo.LiveOutput liveOutput = isBitmapMimeType(format.sampleMimeType)
                ? SubtitleTrackInfo.LiveOutput.BITMAP : SubtitleTrackInfo.LiveOutput.TEXT;
        return new SubtitleTrackInfo(null, embeddedMimeType, matroskaTrackNumber, liveOutput);
    }

    public SubtitleTrackInfo.LiveOutput getSubtitleLiveOutput(TrackSelectionOverride selection,
                                                              SubtitleTranscriptSession transcriptSession) {
        SubtitleTrackInfo info = getSubtitleTrackInfo(selection, transcriptSession);
        return info == null ? SubtitleTrackInfo.LiveOutput.NONE : info.liveOutput;
    }

    public SubtitleContent getSubtitleContent(TrackSelectionOverride selection,
                                              SubtitleTranscriptSession transcriptSession) {
        if (transcriptSession == null) return SubtitleContent.UNSUPPORTED;
        return transcriptSession.getSubtitleContent(selection);
    }

    // --- Live cue observation ---

    /**
     * Observes live text of a selection (primary via player cues,
     * secondary via the secondary output). Returns a detach runnable.
     */
    public Runnable observeSubtitleText(TrackSelectionOverride selection,
                                        SubtitleTranscriptSession transcriptSession,
                                        Consumer<String> listener) {
        return observeCues(selection, cueGroup -> listener.accept(cueText(cueGroup)));
    }

    /** Observes live cue groups (bitmap subtitles) of a selection. */
    public Runnable observeBitmapSubtitleOutput(TrackSelectionOverride selection,
                                                Consumer<CueGroup> listener) {
        return observeCues(selection, listener);
    }

    private Runnable observeCues(TrackSelectionOverride selection, Consumer<CueGroup> listener) {
        if (closed || listener == null) return () -> {
        };
        SubtitleSelectionState state = getSubtitleSelectionState();
        boolean secondary = selection != null
                && (selection.equals(state.activeSecondarySelection)
                || selection.equals(state.requestedSecondarySelection))
                && !selection.equals(state.primarySelection);
        if (secondary) {
            secondaryTextOutput.addListener(listener);
            listener.accept(secondaryTextOutput.getCurrentCues());
            return () -> secondaryTextOutput.removeListener(listener);
        }
        Player.Listener playerListener = new Player.Listener() {
            @Override
            public void onCues(CueGroup cueGroup) {
                listener.accept(cueGroup);
            }
        };
        player.addListener(playerListener);
        return () -> player.removeListener(playerListener);
    }

    private static String cueText(CueGroup cueGroup) {
        StringBuilder text = new StringBuilder();
        for (Cue cue : cueGroup.cues) {
            if (cue.text == null || cue.text.length() == 0) continue;
            if (text.length() > 0) text.append('\n');
            text.append(cue.text);
        }
        return text.toString();
    }

    @Override
    public synchronized void close() {
        closed = true;
        requestedSecondarySelection = null;
    }

    // --- Helpers ---

    @Nullable
    private static Format formatOf(@Nullable TrackSelectionOverride selection) {
        if (selection == null || selection.trackIndices.size() != 1) return null;
        return selection.mediaTrackGroup.getFormat(selection.trackIndices.get(0));
    }

    private static boolean isLocalMatroska(@Nullable Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme();
        if (scheme != null && !"file".equals(scheme)) return false;
        String path = uri.getPath();
        if (path == null) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mkv") || lower.endsWith(".mka") || lower.endsWith(".webm");
    }

    private static boolean isSubtitleMimeType(@Nullable String mimeType) {
        if (mimeType == null) return false;
        return mimeType.startsWith("text/")
                || MimeTypes.APPLICATION_SUBRIP.equals(mimeType)
                || MimeTypes.APPLICATION_TTML.equals(mimeType)
                || isBitmapMimeType(mimeType);
    }

    private static boolean isBitmapMimeType(@Nullable String mimeType) {
        return MimeTypes.APPLICATION_PGS.equals(mimeType)
                || MimeTypes.APPLICATION_DVBSUBS.equals(mimeType)
                || MimeTypes.APPLICATION_VOBSUB.equals(mimeType);
    }

    @Nullable
    private static Integer parseTrackNumber(@Nullable String formatId) {
        if (formatId == null) return null;
        try {
            int value = Integer.parseInt(formatId.strip());
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public String toString() {
        return "LibassSubtitleController{closed=" + closed
                + ", requestedSecondary=" + Objects.toString(requestedSecondarySelection, "null") + '}';
    }
}
