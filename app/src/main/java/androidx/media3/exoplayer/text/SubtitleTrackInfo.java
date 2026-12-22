package androidx.media3.exoplayer.text;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;

import java.util.Objects;

/**
 * Compatibility shim: how the app can obtain the full content of one
 * subtitle track (whole sidecar file, embedded Matroska track, or only
 * live cue output while playing).
 *
 * <p>Field set is exactly what PlayerManager reads: {@code externalUri},
 * {@code embeddedMimeType}, {@code matroskaTrackNumber} and
 * {@code liveOutput}. {@link LiveOutput#NONE} and {@link LiveOutput#BITMAP}
 * are the values call sites compare against; {@link LiveOutput#TEXT} is
 * the inferred name for the live-text case (no call site names it, so if
 * the private variant used a different name nothing in the app breaks,
 * but the mpv AAR's {@code getSubtitleLiveOutput} return value must be
 * checked against this enum in the Actions build).
 */
public final class SubtitleTrackInfo {

    public enum LiveOutput {
        /** Whole-track content is obtainable (or no live output at all). */
        NONE,
        /** Only live text cues are observable during playback. */
        TEXT,
        /** Only live bitmap cues are observable during playback. */
        BITMAP
    }

    /** Sidecar subtitle file URI, or null for embedded tracks. */
    @Nullable
    public final Uri externalUri;
    /** Embedded track mime type when whole-track extraction is possible. */
    @Nullable
    public final String embeddedMimeType;
    /** Matroska track number for embedded extraction, or INDEX_UNSET. */
    public final int matroskaTrackNumber;
    public final LiveOutput liveOutput;

    public SubtitleTrackInfo(@Nullable Uri externalUri, @Nullable String embeddedMimeType,
                             int matroskaTrackNumber, LiveOutput liveOutput) {
        this.externalUri = externalUri;
        this.embeddedMimeType = embeddedMimeType;
        this.matroskaTrackNumber = matroskaTrackNumber;
        this.liveOutput = liveOutput == null ? LiveOutput.NONE : liveOutput;
    }

    public static SubtitleTrackInfo external(Uri uri) {
        return new SubtitleTrackInfo(uri, null, C.INDEX_UNSET, LiveOutput.NONE);
    }

    public static SubtitleTrackInfo liveOnly(LiveOutput liveOutput) {
        return new SubtitleTrackInfo(null, null, C.INDEX_UNSET, liveOutput);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof SubtitleTrackInfo that)) return false;
        return matroskaTrackNumber == that.matroskaTrackNumber
                && liveOutput == that.liveOutput
                && Objects.equals(externalUri, that.externalUri)
                && Objects.equals(embeddedMimeType, that.embeddedMimeType);
    }

    @Override
    public int hashCode() {
        return Objects.hash(externalUri, embeddedMimeType, matroskaTrackNumber, liveOutput);
    }

    @Override
    public String toString() {
        return "SubtitleTrackInfo{externalUri=" + externalUri
                + ", embeddedMimeType=" + embeddedMimeType
                + ", matroskaTrackNumber=" + matroskaTrackNumber
                + ", liveOutput=" + liveOutput + '}';
    }
}
