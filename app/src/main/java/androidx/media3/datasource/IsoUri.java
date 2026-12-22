package androidx.media3.datasource;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaEdition;

/**
 * Compatibility shim: carries a selected ISO edition index on a media URI.
 *
 * <p>The private media3 variant encodes the edition index in the URI so its
 * ISO data source / extractor can pick that edition. The public media3 has
 * no ISO edition support, so this shim only preserves the information: the
 * index is stored in the URI fragment ({@code #isoEditionIndex=<n>}), which
 * is not sent to HTTP servers and does not change the file path, so plain
 * ISO playback through the public data sources is unaffected. Edition
 * selection itself stays degraded (the default edition plays) until an ISO
 * batch reads {@link #getEditionIndex(Uri)} and implements selection.
 */
public final class IsoUri {

    private static final String FRAGMENT_KEY = "isoEditionIndex=";

    private IsoUri() {
    }

    /** Returns {@code uri} with the edition index recorded in its fragment. */
    public static Uri withEditionIndex(Uri uri, int editionIndex) {
        if (uri == null || editionIndex == C.INDEX_UNSET) return uri;
        String fragment = withoutEditionIndex(uri).getFragment();
        String encoded = FRAGMENT_KEY + editionIndex;
        return uri.buildUpon().fragment(fragment == null || fragment.isEmpty() ? encoded : fragment + "&" + encoded).build();
    }

    /**
     * Returns {@code uri} with the selected edition recorded
     * (5.9.8), or unchanged when {@code edition} is null.
     */
    public static Uri withEditionSelection(Uri uri, @Nullable MediaEdition edition) {
        return edition == null ? uri : withEditionIndex(uri, edition.index);
    }

    /** Returns the edition index recorded by {@link #withEditionIndex}, or {@link C#INDEX_UNSET}. */
    public static int getEditionIndex(@Nullable Uri uri) {
        String fragment = uri == null ? null : uri.getFragment();
        if (fragment == null) return C.INDEX_UNSET;
        for (String part : fragment.split("&")) {
            if (part.startsWith(FRAGMENT_KEY)) {
                try {
                    return Integer.parseInt(part.substring(FRAGMENT_KEY.length()));
                } catch (NumberFormatException ignored) {
                    return C.INDEX_UNSET;
                }
            }
        }
        return C.INDEX_UNSET;
    }

    /** Returns {@code uri} with any recorded edition index removed. */
    public static Uri withoutEditionIndex(Uri uri) {
        if (uri == null || getEditionIndex(uri) == C.INDEX_UNSET) return uri;
        StringBuilder fragment = new StringBuilder();
        for (String part : uri.getFragment().split("&")) {
            if (part.startsWith(FRAGMENT_KEY) || part.isEmpty()) continue;
            if (fragment.length() > 0) fragment.append('&');
            fragment.append(part);
        }
        return uri.buildUpon().fragment(fragment.length() == 0 ? null : fragment.toString()).build();
    }
}
