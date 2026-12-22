package androidx.media3.common;

import java.util.Objects;

/**
 * Compatibility shim: immutable edition (e.g. Blu-ray playlist) descriptor.
 * Fields are exactly those read by EditionAdapter / PlayerManager.
 * {@code durationUs} uses {@link C#TIME_UNSET} when unknown.
 */
public final class MediaEdition {

    public final int index;
    public final String label;
    public final long durationUs;
    public final boolean selected;

    public MediaEdition(int index, String label, long durationUs, boolean selected) {
        this.index = index;
        this.label = label == null ? "" : label;
        this.durationUs = durationUs;
        this.selected = selected;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof MediaEdition that)) return false;
        return index == that.index && durationUs == that.durationUs && selected == that.selected
                && label.equals(that.label);
    }

    @Override
    public int hashCode() {
        return Objects.hash(index, label, durationUs, selected);
    }

    @Override
    public String toString() {
        return "MediaEdition{index=" + index + ", label=" + label + ", durationUs=" + durationUs
                + ", selected=" + selected + '}';
    }
}
