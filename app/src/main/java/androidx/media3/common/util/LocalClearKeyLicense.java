package androidx.media3.common.util;

import android.util.Base64;

import androidx.annotation.Nullable;
import androidx.media3.common.MediaItem;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Compatibility shim: parses locally-configured ClearKey material into a
 * key-id -&gt; key map.
 *
 * Accepted input forms (the DRM "key" string / license URI configured by
 * the user):
 * - ClearKey license JSON: {"keys":[{"kty":"oct","k":"&lt;base64url&gt;",
 *   "kid":"&lt;base64url&gt;"}],"type":"temporary"}
 * - "kid:key" hex pair (32 hex chars each; kid may be a dashed UUID),
 *   multiple pairs separated by ';'
 * - a single 32-hex-char key (key id taken as all-zero UUID)
 * Anything else (e.g. a real license server URL) yields an empty map,
 * which call sites use to decide the scheme is not ClearKey.
 *
 * NOTE: the return type Map&lt;UUID, byte[]&gt; is inferred from
 * MediaItemFactory's isEmpty() check and the setMp4ClearKeys call site;
 * the private DefaultExtractorsFactory signature is unverified and that
 * call site belongs to the exoplayer group regardless.
 */
public final class LocalClearKeyLicense {

    private LocalClearKeyLicense() {
    }

    public static Map<UUID, byte[]> parse(@Nullable MediaItem.DrmConfiguration configuration) {
        if (configuration == null || configuration.licenseUri == null) return Collections.emptyMap();
        return parse(configuration.licenseUri.toString());
    }

    public static Map<UUID, byte[]> parse(@Nullable String key) {
        if (key == null) return Collections.emptyMap();
        String value = key.trim();
        if (value.isEmpty()) return Collections.emptyMap();
        try {
            if (value.startsWith("{")) return parseJson(value);
            Map<UUID, byte[]> keys = new LinkedHashMap<>();
            for (String part : value.split(";", -1)) {
                String item = part.trim();
                if (item.isEmpty()) continue;
                int separator = item.indexOf(':');
                if (separator < 0) separator = item.indexOf('=');
                if (separator > 0) {
                    String kid = item.substring(0, separator).trim().replace("-", "");
                    String keyHex = item.substring(separator + 1).trim();
                    if (!isHex(kid, 32) || !isHex(keyHex, 32)) return Collections.emptyMap();
                    keys.put(uuidFromBytes(hexToBytes(kid)), hexToBytes(keyHex));
                } else if (isHex(item, 32)) {
                    keys.put(new UUID(0, 0), hexToBytes(item));
                } else {
                    return Collections.emptyMap();
                }
            }
            return keys.isEmpty() ? Collections.emptyMap() : keys;
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    /**
     * Builds the ClearKey license response for locally configured key
     * material, or {@code null} when {@code key} is not local ClearKey
     * material (e.g. a real license-server URL). Live configs
     * (#KODIPROP license_key, spider drm fields) hand us the license
     * JSON itself as the "license URI"; feeding that to
     * HttpMediaDrmCallback makes it try to fetch the JSON as a URL and
     * playback dies with ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED
     * (MalformedURLException: no protocol). The JSON is already a
     * valid ClearKey license response, so it is returned verbatim for
     * LocalMediaDrmCallback; hex kid:key pairs are converted to the
     * same JSON form. No network request is ever made for these.
     */
    @Nullable
    public static byte[] toLicenseResponse(@Nullable String key) {
        if (key == null) return null;
        String value = key.trim();
        Map<UUID, byte[]> keys = parse(value);
        if (keys.isEmpty()) return null;
        if (value.startsWith("{")) return value.getBytes(StandardCharsets.UTF_8);
        try {
            JSONArray array = new JSONArray();
            for (Map.Entry<UUID, byte[]> entry : keys.entrySet()) {
                JSONObject item = new JSONObject();
                item.put("kty", "oct");
                item.put("kid", encodeBase64Url(uuidToBytes(entry.getKey())));
                item.put("k", encodeBase64Url(entry.getValue()));
                array.put(item);
            }
            JSONObject root = new JSONObject();
            root.put("keys", array);
            root.put("type", "temporary");
            return root.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static String encodeBase64Url(byte[] bytes) {
        return Base64.encodeToString(bytes,
                Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    private static byte[] uuidToBytes(UUID uuid) {
        byte[] bytes = new byte[16];
        long most = uuid.getMostSignificantBits();
        long least = uuid.getLeastSignificantBits();
        for (int i = 7; i >= 0; i--) {
            bytes[i] = (byte) most;
            most >>>= 8;
        }
        for (int i = 15; i >= 8; i--) {
            bytes[i] = (byte) least;
            least >>>= 8;
        }
        return bytes;
    }

    private static Map<UUID, byte[]> parseJson(String json) throws Exception {
        JSONObject root = new JSONObject(json);
        JSONArray array = root.optJSONArray("keys");
        if (array == null) return Collections.emptyMap();
        Map<UUID, byte[]> keys = new LinkedHashMap<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject entry = array.getJSONObject(i);
            String kid = entry.optString("kid");
            String k = entry.optString("k");
            if (kid.isEmpty() || k.isEmpty()) continue;
            byte[] kidBytes = decodeBase64Url(kid);
            byte[] keyBytes = decodeBase64Url(k);
            if (kidBytes.length != 16 || keyBytes.length == 0) continue;
            keys.put(uuidFromBytes(kidBytes), keyBytes);
        }
        return keys.isEmpty() ? Collections.emptyMap() : keys;
    }

    private static byte[] decodeBase64Url(String value) {
        String normalized = value.replace('-', '+').replace('_', '/');
        int padding = (4 - normalized.length() % 4) % 4;
        return Base64.decode(normalized + "===".substring(0, padding), Base64.DEFAULT);
    }

    private static boolean isHex(String value, int length) {
        if (value.length() != length) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean digit = c >= '0' && c <= '9';
            boolean lower = c >= 'a' && c <= 'f';
            boolean upper = c >= 'A' && c <= 'F';
            if (!digit && !lower && !upper) return false;
        }
        return true;
    }

    private static byte[] hexToBytes(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    private static UUID uuidFromBytes(byte[] bytes) {
        long most = 0;
        long least = 0;
        for (int i = 0; i < 8; i++) most = (most << 8) | (bytes[i] & 0xffL);
        for (int i = 8; i < 16; i++) least = (least << 8) | (bytes[i] & 0xffL);
        return new UUID(most, least);
    }
}
