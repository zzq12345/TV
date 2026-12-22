package androidx.media3.common.text;

import java.io.File;
import java.util.Objects;

/**
 * Compatibility shim: reference to an external subtitle font file plus the
 * face index inside a font collection (TTC). Produced by ExternalFont and
 * consumed by the libass/mpv subtitle layers.
 */
public final class SubtitleFontFile {

    public final File file;
    public final int faceIndex;

    public SubtitleFontFile(File file, int faceIndex) {
        this.file = file;
        this.faceIndex = faceIndex;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof SubtitleFontFile that)) return false;
        return faceIndex == that.faceIndex && Objects.equals(file, that.file);
    }

    @Override
    public int hashCode() {
        return Objects.hash(file, faceIndex);
    }

    @Override
    public String toString() {
        return "SubtitleFontFile{file=" + file + ", faceIndex=" + faceIndex + '}';
    }
}
