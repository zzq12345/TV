package androidx.media3.common;

import java.util.Objects;

/**
 * Compatibility shim: immutable pinch-zoom video transform.
 * {@code panX}/{@code panY} are normalized offsets (fraction of the scaled
 * content size), as derived from TouchInput's conversion math.
 * NOTE: MAX_SCALE's exact value in the private variant is unverified;
 * ExoCommand only uses it as an upper bound for the video-scale property.
 * 4.0 matches the pinch-zoom range the UI was designed around and is a
 * safe bound; revisit if the private value becomes known.
 */
public final class VideoTransform {

    public static final float MAX_SCALE = 4.0f;

    public static final VideoTransform DEFAULT = new VideoTransform(1.0f, 1.0f, 0.0f, 0.0f);

    public final float scaleX;
    public final float scaleY;
    public final float panX;
    public final float panY;

    public VideoTransform(float scaleX, float scaleY, float panX, float panY) {
        this.scaleX = scaleX;
        this.scaleY = scaleY;
        this.panX = panX;
        this.panY = panY;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof VideoTransform that)) return false;
        return Float.compare(scaleX, that.scaleX) == 0 && Float.compare(scaleY, that.scaleY) == 0
                && Float.compare(panX, that.panX) == 0 && Float.compare(panY, that.panY) == 0;
    }

    @Override
    public int hashCode() {
        return Objects.hash(scaleX, scaleY, panX, panY);
    }

    @Override
    public String toString() {
        return "VideoTransform{scaleX=" + scaleX + ", scaleY=" + scaleY
                + ", panX=" + panX + ", panY=" + panY + '}';
    }
}
