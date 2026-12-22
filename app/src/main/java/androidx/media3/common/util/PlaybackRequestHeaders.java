package androidx.media3.common.util;

import android.os.Bundle;

import androidx.media3.common.MediaItem;

import java.util.HashMap;
import java.util.Map;

/**
 * Compatibility shim (added for the 5.9.8 port): carries per-item HTTP
 * request headers through {@link MediaItem.RequestMetadata#extras},
 * new in upstream 5.9.8. Public media3 1.11.2 has no such helper.
 *
 * <p>This is exactly the mechanism the 5.9.3 custom build already used
 * (MediaItemFactory packed headers into extras, ExoUtil unpacked
 * them), so behaviour is unchanged; the helper just centralises it.
 */
public final class PlaybackRequestHeaders {

    private PlaybackRequestHeaders() {
    }

    public static Bundle toBundle(Map<String, String> headers) {
        Bundle bundle = new Bundle();
        if (headers != null) headers.forEach(bundle::putString);
        return bundle;
    }

    public static Map<String, String> from(MediaItem item) {
        if (item == null || item.requestMetadata == null) return new HashMap<>();
        Bundle extras = item.requestMetadata.extras;
        if (extras == null) return new HashMap<>();
        Map<String, String> headers = new HashMap<>();
        for (String key : extras.keySet()) {
            String value = extras.getString(key);
            if (value != null) headers.put(key, value);
        }
        return headers;
    }
}
