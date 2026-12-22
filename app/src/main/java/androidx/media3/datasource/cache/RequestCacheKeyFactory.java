package androidx.media3.datasource.cache;

import androidx.annotation.Nullable;
import androidx.media3.datasource.DataSpec;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Compatibility shim (added for the 5.9.8 port): cache keys scoped
 * by namespace, auth scope and request headers, new in upstream
 * 5.9.8. Public media3 1.11.2 has no such type.
 *
 * <p>Real implementation: the key is a SHA-256 hash of the
 * namespace, auth scope, resource URI (or the data spec's custom
 * key) and the sorted request headers, so responses fetched under
 * different credentials/headers never share cache entries, while
 * preload and playback with the same headers produce identical
 * keys and hit each other's cache. Header values are hashed, not
 * stored in the key.
 */
public final class RequestCacheKeyFactory implements CacheKeyFactory {

    private final String namespace;
    private final String authScope;
    private final Map<String, String> headers;

    public RequestCacheKeyFactory(String namespace, @Nullable String authScope,
                                  @Nullable Map<String, String> headers) {
        this.namespace = namespace == null ? "" : namespace;
        this.authScope = authScope == null ? "" : authScope;
        this.headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    @Override
    public String buildCacheKey(DataSpec dataSpec) {
        StringBuilder material = new StringBuilder();
        material.append(namespace).append('\0');
        material.append(authScope).append('\0');
        material.append(dataSpec.key != null ? dataSpec.key : dataSpec.uri.toString());
        List<String> names = new ArrayList<>(headers.keySet());
        names.sort(String.CASE_INSENSITIVE_ORDER);
        for (String name : names) {
            material.append('\0')
                    .append(name.toLowerCase(Locale.ROOT))
                    .append('=')
                    .append(headers.get(name));
        }
        return namespace + ":" + sha256Hex(material.toString());
    }

    private static String sha256Hex(String material) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) hex.append(String.format(Locale.ROOT, "%02x", value));
            return hex.toString();
        } catch (NoSuchAlgorithmException error) {
            // SHA-256 is guaranteed on Android; fall back to a stable hash.
            return Integer.toHexString(material.hashCode());
        }
    }
}
