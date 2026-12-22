package androidx.media3.common.text;

import androidx.media3.common.C;

import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Compatibility shim: extracted subtitle content for one selected track.
 *
 * <p>Half-implementation: the data model is complete and behaves like the
 * private variant's (immutable entry list plus load state), but the
 * producers (DefaultSubtitleContentLoader, libass/mpv transcript sessions)
 * live in later batches / the old NewTV2 AARs. Until those land, engines
 * return {@link #UNSUPPORTED} or {@link #LOADING}, which disables the
 * subtitle-translation and playback-content subtitle lists without
 * breaking normal subtitle rendering.
 *
 * <p>State set is exactly what call sites switch on
 * (PlaybackContentPanel.getEmptyMessage): COMPLETE, LOADING, ERROR,
 * UNSUPPORTED, PARTIAL, TRUNCATED.
 */
public final class SubtitleContent {

    public enum State {
        COMPLETE,
        LOADING,
        ERROR,
        UNSUPPORTED,
        PARTIAL,
        TRUNCATED
    }

    public static final SubtitleContent UNSUPPORTED = new SubtitleContent(List.of(), State.UNSUPPORTED);
    public static final SubtitleContent LOADING = new SubtitleContent(List.of(), State.LOADING);
    public static final SubtitleContent ERROR = new SubtitleContent(List.of(), State.ERROR);

    public final List<Entry> entries;
    public final State state;

    public SubtitleContent(List<Entry> entries, State state) {
        this.entries = entries == null ? List.of() : List.copyOf(entries);
        this.state = state == null ? State.UNSUPPORTED : state;
    }

    /**
     * One subtitle cue. {@code image} marks bitmap cues (PGS/DVB/VobSub)
     * whose {@code text} is empty; call sites branch on it before reading
     * text (TranslatedSubtitleWriter, PlaybackContentPanel, PlayerManager).
     * Times are microseconds on the media timeline; {@code endTimeUs} may
     * be {@code C.TIME_UNSET} for open-ended cues.
     */
    public static final class Entry {

        public final long startTimeUs;
        public final long endTimeUs;
        public final String text;
        public final boolean image;

        public Entry(long startTimeUs, long endTimeUs, String text, boolean image) {
            this.startTimeUs = startTimeUs;
            this.endTimeUs = endTimeUs;
            this.text = text == null ? "" : text;
            this.image = image;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Entry that)) return false;
            return startTimeUs == that.startTimeUs && endTimeUs == that.endTimeUs
                    && image == that.image && text.equals(that.text);
        }

        @Override
        public int hashCode() {
            return Objects.hash(startTimeUs, endTimeUs, text, image);
        }

        @Override
        public String toString() {
            return "Entry{startTimeUs=" + startTimeUs + ", endTimeUs=" + endTimeUs
                    + ", image=" + image + ", text=" + text + '}';
        }
    }

    /**
     * Index of the entry showing {@code text} at
     * {@code positionUs} (5.9.8), or {@link C#INDEX_UNSET}. An
     * entry containing the position with matching text wins;
     * otherwise the latest matching entry starting at or before
     * the position is used, so a cue that just ended still
     * resolves to its dialogue context.
     */
    public int getCurrentTextIndex(long positionUs, String text) {
        if (text == null || text.isEmpty()) return C.INDEX_UNSET;
        int latestMatch = C.INDEX_UNSET;
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.image || !text.equals(entry.text)) continue;
            boolean contains = entry.startTimeUs <= positionUs
                    && (entry.endTimeUs == C.TIME_UNSET || positionUs < entry.endTimeUs);
            if (contains) return i;
            if (entry.startTimeUs <= positionUs) latestMatch = i;
        }
        return latestMatch;
    }

    /**
     * Visits indices of text entries starting in
     * ({@code positionUs}, {@code deadlineUs}] in order (5.9.8);
     * the visitor returns false to stop early. Bitmap and empty
     * entries are skipped.
     */
    public void visitUpcomingTextIndices(long positionUs, long deadlineUs,
                                         Predicate<Integer> visitor) {
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.startTimeUs <= positionUs) continue;
            if (entry.startTimeUs > deadlineUs) break;
            if (entry.image || entry.text.isEmpty()) continue;
            if (!visitor.test(i)) return;
        }
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof SubtitleContent that)) return false;
        return state == that.state && entries.equals(that.entries);
    }

    @Override
    public int hashCode() {
        return Objects.hash(entries, state);
    }

    @Override
    public String toString() {
        return "SubtitleContent{state=" + state + ", entries=" + entries.size() + '}';
    }
}
