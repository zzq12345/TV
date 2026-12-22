package androidx.media3.exoplayer.hls;

import android.net.Uri;

import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Compatibility shim: detects CMG (China Media Group) HLS streams,
 * which the app forces onto the Exo engine and excludes from preload.
 *
 * <p>Degradation: the private variant's exact CMG URL pattern is not
 * known to this shim, so detection is a narrow heuristic — a host
 * under cmg.cn / containing a ".cmg." label, or a "cmg" path segment
 * or query key. A CMG stream whose URL matches none of these will be
 * treated as a regular stream (the mpv engine may be chosen and
 * preload allowed), which can fail for streams that need the private
 * CMG handling; conversely the narrow pattern avoids forcing Exo for
 * unrelated URLs that merely contain the letters elsewhere.
 */
public final class CmgConfiguration {

    /** Implemented by media item tags that carry a CMG configuration. */
    public interface Provider {

        @Nullable
        CmgConfiguration getCmgConfiguration();
    }

    public final Uri uri;

    private CmgConfiguration(Uri uri) {
        this.uri = uri;
    }

    /** @param pageUrl CMG page URL (optionally with a pid query). */
    public CmgConfiguration(String pageUrl) {
        this.uri = Uri.parse(pageUrl);
    }

    @Nullable
    public static CmgConfiguration fromMediaUri(@Nullable Uri uri) {
        if (uri == null) return null;
        String host = uri.getHost();
        if (host != null) {
            String lowerHost = host.toLowerCase(Locale.ROOT);
            if (lowerHost.equals("cmg.cn") || lowerHost.endsWith(".cmg.cn")
                    || lowerHost.contains(".cmg.")) {
                return new CmgConfiguration(uri);
            }
        }
        String path = uri.getPath();
        if (path != null) {
            for (String segment : path.toLowerCase(Locale.ROOT).split("/")) {
                if (segment.equals("cmg") || segment.startsWith("cmg-")
                        || segment.startsWith("cmg_")) {
                    return new CmgConfiguration(uri);
                }
            }
        }
        String query = uri.getQuery();
        if (query != null) {
            for (String pair : query.toLowerCase(Locale.ROOT).split("&")) {
                String key = pair.split("=", 2)[0];
                if (key.equals("cmg") || key.startsWith("cmg_") || key.startsWith("cmg-")) {
                    return new CmgConfiguration(uri);
                }
            }
        }
        return null;
    }
}
