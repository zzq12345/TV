package androidx.media3.exoplayer.source;

import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Compatibility shim: media source factory that resolves the real
 * content type of extension-less / mislabelled stream URLs before
 * delegating, so HLS/DASH URLs without a recognisable suffix do not
 * fall through to the progressive extractor.
 *
 * <p>Real resolution: when neither the media item mime type nor the
 * URI path identifies the type and the URI is http(s), the factory
 * opens the data source with a small ranged request, reads the
 * response Content-Type, and sniffs the first bytes (#EXTM3U, &lt;MPD,
 * ftyp, EBML, MPEG-TS sync, FLV, ID3). The resolved mime type is set
 * on a copy of the media item and the delegate factory creates the
 * source. Results are cached per URI.
 *
 * <p>Degradation vs the private variant: probing is synchronous from
 * the caller's point of view (only for otherwise-unidentifiable
 * http(s) URLs; identifiable URLs never probe), but the network work
 * itself never runs on the main thread: createMediaSource is normally
 * called on the main thread (parse success -> setMediaItem), where a
 * direct probe throws NetworkOnMainThreadException -- including from
 * the finally-block close, which writes an HTTP/2 RST frame -- and
 * crashes playback instead of falling through to the next site. On
 * the main thread the probe therefore runs on a background executor
 * and the caller waits at most {@code PROBE_TIMEOUT_MS}; on timeout
 * or failure the delegate's default handling applies and the failure
 * is remembered briefly so automatic site switching does not stall
 * on the same URL repeatedly. Probe failures fall back to the
 * delegate's default handling instead of failing playback.
 */
public final class ContentTypeResolvingMediaSource extends WrappingMediaSource {

    public ContentTypeResolvingMediaSource(MediaSource mediaSource) {
        super(mediaSource);
    }

    public static final class Factory implements MediaSource.Factory {

        private static final Map<String, String> RESOLVED_MIME_TYPES = new ConcurrentHashMap<>();
        private static final Map<String, Long> PROBE_FAILED_AT = new ConcurrentHashMap<>();
        private static final ExecutorService PROBE_EXECUTOR = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "content-type-probe");
            thread.setDaemon(true);
            return thread;
        });
        private static final int PROBE_BYTES = 4096;
        private static final long PROBE_TIMEOUT_MS = 2_500;
        private static final long PROBE_FAILURE_TTL_MS = 60_000;

        private final MediaSource.Factory delegate;
        private final DataSource.Factory dataSourceFactory;

        public Factory(MediaSource.Factory delegate, DataSource.Factory dataSourceFactory) {
            this.delegate = delegate;
            this.dataSourceFactory = dataSourceFactory;
        }

        @NonNull
        @Override
        public MediaSource.Factory setDrmSessionManagerProvider(
                @NonNull DrmSessionManagerProvider drmSessionManagerProvider) {
            delegate.setDrmSessionManagerProvider(drmSessionManagerProvider);
            return this;
        }

        @NonNull
        @Override
        public MediaSource.Factory setLoadErrorHandlingPolicy(
                @NonNull LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
            delegate.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy);
            return this;
        }

        @NonNull
        @Override
        public @C.ContentType int[] getSupportedTypes() {
            return delegate.getSupportedTypes();
        }

        @NonNull
        @Override
        public MediaSource createMediaSource(@NonNull MediaItem mediaItem) {
            // Return the delegate source unwrapped: this factory only
            // fixes the mime type on the item, and an extra
            // WrappingMediaSource layer between the player and the
            // HLS/progressive source is one more timeline/period
            // forwarding surface that can break playback.
            return delegate.createMediaSource(resolve(mediaItem));
        }

        private MediaItem resolve(MediaItem mediaItem) {
            if (mediaItem.localConfiguration == null) return mediaItem;
            Uri uri = mediaItem.localConfiguration.uri;
            String mimeType = mediaItem.localConfiguration.mimeType;
            // Normalise every unambiguous HLS/DASH signal to the exact
            // mime type the delegate recognises, before any inference:
            // spiders/live configs variously report format as
            // application/vnd.apple.mpegurl, application/x-mpegURL or
            // nothing at all, and a .m3u8 path must never reach the
            // progressive extractor ("Container Unsupported" on the
            // playlist text). This also covers loopback proxy URLs
            // carrying ?type=m3u8, for any host.
            String normalised = normalisedMimeType(uri, mimeType);
            if (normalised != null) {
                return normalised.equals(mimeType) ? mediaItem
                        : mediaItem.buildUpon().setMimeType(normalised).build();
            }
            if (Util.inferContentTypeForUriAndMimeType(uri, mimeType) != C.CONTENT_TYPE_OTHER) {
                return mediaItem;
            }
            String scheme = uri.getScheme();
            if (!"http".equals(scheme) && !"https".equals(scheme)) return mediaItem;
            if (isLoopback(uri)) {
                // Local spider proxy (e.g. yangshipin.py): the URL is
                // http://127.0.0.1:port/proxy?type=m3u8&slug=... with no
                // format field, so it lands here. Probing it is harmful:
                // the proxy may wait seconds for the first frame (script
                // default 12s), far beyond the probe timeout, and the
                // abandoned probe request disturbs its single session;
                // the timeout fallback then sends an HLS stream to the
                // progressive extractor and playback fails to load.
                // Never probe loopback: honour an explicit type marker
                // in the query instead, otherwise leave the item alone.
                String loopbackMimeType = loopbackMimeType(uri);
                // No marker: local proxies overwhelmingly serve HLS
                // playlists (e.g. /youtube.php?id=... live lists with
                // no extension and no type parameter). Leaving the
                // item unlabelled sends the playlist text to the
                // progressive extractor -> Container Unsupported.
                // Default to HLS; if the proxy actually serves a
                // progressive file, the engine retries without the
                // HLS label on Container Malformed.
                return mediaItem.buildUpon()
                        .setMimeType(loopbackMimeType == null
                                ? MimeTypes.APPLICATION_M3U8 : loopbackMimeType)
                        .build();
            }
            String cacheKey = uri.toString();
            String resolvedMimeType = RESOLVED_MIME_TYPES.get(cacheKey);
            if (resolvedMimeType == null) {
                resolvedMimeType = probeOffMainThread(mediaItem, uri, cacheKey);
                if (resolvedMimeType != null) {
                    if (RESOLVED_MIME_TYPES.size() > 512) RESOLVED_MIME_TYPES.clear();
                    RESOLVED_MIME_TYPES.put(cacheKey, resolvedMimeType);
                    PROBE_FAILED_AT.remove(cacheKey);
                }
            }
            if (resolvedMimeType == null) return mediaItem;
            return mediaItem.buildUpon().setMimeType(resolvedMimeType).build();
        }

        @Nullable
        private static String normalisedMimeType(Uri uri, @Nullable String mimeType) {
            if (mimeType != null) {
                String type = mimeType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                switch (type) {
                    case "application/vnd.apple.mpegurl", "application/x-mpegurl",
                            "audio/mpegurl", "audio/x-mpegurl", "application/mpegurl",
                            // Bare format tokens from live configs that did
                            // not pass through LiveParser's conversion.
                            "hls", "m3u8" -> {
                        return MimeTypes.APPLICATION_M3U8;
                    }
                    case "application/dash+xml", "dash", "mpd" -> {
                        return MimeTypes.APPLICATION_MPD;
                    }
                    case "application/vnd.ms-sstr+xml" -> {
                        return MimeTypes.APPLICATION_SS;
                    }
                    default -> {
                        // fall through to URI signals
                    }
                }
            }
            if (!uri.isHierarchical()) {
                // Opaque URIs (data:, magnet:, edl:...) have no path or
                // query; getQueryParameter/getEncodedQuery throw
                // UnsupportedOperationException ("This isn't a
                // hierarchical URI"). The YouTube extractor returns
                // non-live streams as data:application/dash+xml;base64,...
                // so recognise the embedded mime type and let the
                // delegate's DataSchemeDataSource serve it as DASH.
                if ("data".equalsIgnoreCase(uri.getScheme())) {
                    String part = uri.getSchemeSpecificPart();
                    String embedded = part == null ? "" : part.split("[;,]", 2)[0]
                            .trim().toLowerCase(Locale.ROOT);
                    return switch (embedded) {
                        case "application/dash+xml" -> MimeTypes.APPLICATION_MPD;
                        case "application/vnd.apple.mpegurl", "application/x-mpegurl",
                                "audio/mpegurl", "audio/x-mpegurl",
                                "application/mpegurl" -> MimeTypes.APPLICATION_M3U8;
                        case "application/vnd.ms-sstr+xml" -> MimeTypes.APPLICATION_SS;
                        default -> null;
                    };
                }
                return null;
            }
            String path = uri.getPath();
            if (path != null) {
                String lowerPath = path.toLowerCase(Locale.ROOT);
                if (lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".m3u")) {
                    return MimeTypes.APPLICATION_M3U8;
                }
                if (lowerPath.endsWith(".mpd")) return MimeTypes.APPLICATION_MPD;
                // Extension buried mid-path, e.g. /live/index.m3u8/token
                // or a YouTube HLS manifest .../hls_variant/.../index.m3u8
                // already covered above; DASH manifests commonly look
                // like /api/manifest/dash/... with no .mpd suffix at all
                // (YouTube live), and HLS ones like /api/manifest/hls_*.
                if (lowerPath.contains(".m3u8/") || lowerPath.contains("/hls_variant/")
                        || lowerPath.contains("/hls_playlist/")) {
                    return MimeTypes.APPLICATION_M3U8;
                }
                if (lowerPath.contains(".mpd/") || lowerPath.contains("/manifest/dash/")
                        || lowerPath.endsWith("/manifest/dash")) {
                    return MimeTypes.APPLICATION_MPD;
                }
            }
            // Explicit format markers in the query, any host: live
            // gateways often expose extension-less URLs like
            // /live?id=..&format=hls or ?manifest_type=dash.
            for (String parameter : new String[]{"manifest_type", "format"}) {
                String marker = uri.getQueryParameter(parameter);
                if (marker == null) continue;
                switch (marker.trim().toLowerCase(Locale.ROOT)) {
                    case "hls", "m3u8" -> {
                        return MimeTypes.APPLICATION_M3U8;
                    }
                    case "dash", "mpd" -> {
                        return MimeTypes.APPLICATION_MPD;
                    }
                    default -> {
                        // not a format marker; keep looking
                    }
                }
            }
            // Extension only present in the query (signed/tokenised
            // live URLs such as /play?url=..index.m3u8&token=..).
            String query = uri.getEncodedQuery();
            if (query != null && !hasKnownMediaExtension(path)) {
                // A signed progressive URL whose query merely mentions
                // a playlist name (redirect/token parameters) must not
                // be relabelled HLS/DASH over its own extension.
                String lowerQuery = query.toLowerCase(Locale.ROOT);
                if (lowerQuery.contains(".m3u8")) return MimeTypes.APPLICATION_M3U8;
                if (lowerQuery.contains(".mpd")) return MimeTypes.APPLICATION_MPD;
            }
            // ?type=m3u8 is the local spider-proxy convention; only
            // honour it for loopback/proxy URLs so an unrelated site's
            // type parameter cannot mislabel a progressive stream.
            boolean proxyLike = isLoopback(uri)
                    || (path != null && path.toLowerCase(Locale.ROOT).contains("proxy"));
            String type = proxyLike ? uri.getQueryParameter("type") : null;
            if (type != null) {
                return switch (type.toLowerCase(Locale.ROOT)) {
                    case "m3u8", "hls" -> MimeTypes.APPLICATION_M3U8;
                    case "mpd", "dash" -> MimeTypes.APPLICATION_MPD;
                    default -> null;
                };
            }
            return null;
        }

        static boolean isLoopback(Uri uri) {
            // Keep in sync with AdblockDataSource.isLoopbackHost:
            // "127." alone is not loopback ("127.example.com" is a
            // remote host and must be probed/filtered like any other).
            String host = uri.getHost();
            if (host == null) return false;
            if (host.equalsIgnoreCase("localhost") || host.equals("::1") || host.equals("[::1]")) return true;
            String[] parts = host.split("\\.", -1);
            if (parts.length != 4 || !parts[0].equals("127")) return false;
            for (String part : parts) {
                if (part.isEmpty() || part.length() > 3) return false;
                for (int i = 0; i < part.length(); i++) {
                    if (!Character.isDigit(part.charAt(i))) return false;
                }
                if (Integer.parseInt(part) > 255) return false;
            }
            return true;
        }

        private static boolean hasKnownMediaExtension(@Nullable String path) {
            if (path == null) return false;
            String lower = path.toLowerCase(Locale.ROOT);
            for (String extension : new String[]{".mp4", ".m4v", ".mkv", ".webm", ".ts", ".flv",
                    ".mov", ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav"}) {
                if (lower.endsWith(extension)) return true;
            }
            return false;
        }

        @Nullable
        private static String loopbackMimeType(Uri uri) {
            if (!uri.isHierarchical()) return null;
            String type = uri.getQueryParameter("type");
            if (type != null) {
                return switch (type.toLowerCase(Locale.ROOT)) {
                    case "m3u8", "hls" -> MimeTypes.APPLICATION_M3U8;
                    case "mpd", "dash" -> MimeTypes.APPLICATION_MPD;
                    default -> null;
                };
            }
            String query = uri.getEncodedQuery();
            if (query != null && query.toLowerCase(Locale.ROOT).contains("m3u8")) {
                return MimeTypes.APPLICATION_M3U8;
            }
            return null;
        }

        /**
         * Runs the network probe without ever touching the network on
         * the main thread. Off-main callers (preload/loader threads)
         * probe directly; main-thread callers wait a bounded time for
         * a background probe so source creation cannot crash with
         * NetworkOnMainThreadException or stall indefinitely on a
         * dead site while switching to the next one.
         */
        @Nullable
        private String probeOffMainThread(MediaItem mediaItem, Uri uri, String cacheKey) {
            Long failedAt = PROBE_FAILED_AT.get(cacheKey);
            if (failedAt != null && System.currentTimeMillis() - failedAt < PROBE_FAILURE_TTL_MS) {
                return null;
            }
            if (Looper.myLooper() != Looper.getMainLooper()) {
                String result = probe(mediaItem, uri);
                if (result == null) rememberProbeFailure(cacheKey);
                return result;
            }
            Future<String> future = PROBE_EXECUTOR.submit(() -> probe(mediaItem, uri));
            try {
                String result = future.get(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (result == null) rememberProbeFailure(cacheKey);
                return result;
            } catch (TimeoutException e) {
                // The probe thread keeps its own data source and closes
                // it there; interrupting only abandons the wait.
                future.cancel(true);
                rememberProbeFailure(cacheKey);
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                return null;
            } catch (ExecutionException e) {
                rememberProbeFailure(cacheKey);
                return null;
            }
        }

        private static void rememberProbeFailure(String cacheKey) {
            if (PROBE_FAILED_AT.size() > 512) PROBE_FAILED_AT.clear();
            PROBE_FAILED_AT.put(cacheKey, System.currentTimeMillis());
        }

        @Nullable
        private String probe(MediaItem mediaItem, Uri uri) {
            String result = probe(mediaItem, uri, PROBE_BYTES);
            if (result != null) return result;
            // Many live gateways reject ranged requests (403/416) or
            // answer them with an error page, while a plain GET returns
            // the playlist. Retry unbounded and read only the head;
            // without this the item falls through to the progressive
            // extractor and dies with Container Unsupported even
            // though the same URL plays as HLS/DASH.
            return probe(mediaItem, uri, C.LENGTH_UNSET);
        }

        @Nullable
        private String probe(MediaItem mediaItem, Uri uri, long length) {
            DataSource dataSource = dataSourceFactory.createDataSource();
            try {
                DataSpec dataSpec = new DataSpec.Builder()
                        .setUri(uri)
                        .setPosition(0)
                        .setLength(length)
                        .setHttpRequestHeaders(extractHeaders(mediaItem))
                        .build();
                dataSource.open(dataSpec);
                String fromHeader = mimeTypeFromContentType(
                        firstHeader(dataSource.getResponseHeaders(), "Content-Type"));
                if (fromHeader != null) return fromHeader;
                byte[] buffer = new byte[PROBE_BYTES];
                int read = 0;
                while (read < buffer.length) {
                    int result = dataSource.read(buffer, read, buffer.length - read);
                    if (result == C.RESULT_END_OF_INPUT) break;
                    read += result;
                }
                return sniffMimeType(buffer, read);
            } catch (IOException | RuntimeException e) {
                return null;
            } finally {
                try {
                    dataSource.close();
                } catch (IOException | RuntimeException ignored) {
                    // Probe cleanup must never fail playback. Closing an
                    // HTTP/2 response writes a RST frame, so on the main
                    // thread it can throw NetworkOnMainThreadException
                    // (a RuntimeException) even when open/read already
                    // failed and were handled above.
                }
            }
        }

        private static Map<String, String> extractHeaders(MediaItem mediaItem) {
            Bundle extras = mediaItem.requestMetadata.extras;
            if (extras == null) return Map.of();
            Map<String, String> headers = new HashMap<>();
            for (String key : extras.keySet()) {
                String value = extras.getString(key);
                if (value != null) headers.put(key, value);
            }
            return headers;
        }

        @Nullable
        private static String firstHeader(Map<String, List<String>> headers, String name) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)
                        && !entry.getValue().isEmpty()) {
                    return entry.getValue().get(0);
                }
            }
            return null;
        }

        @Nullable
        private static String mimeTypeFromContentType(@Nullable String contentType) {
            if (contentType == null) return null;
            String type = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            return switch (type) {
                case "application/vnd.apple.mpegurl", "application/x-mpegurl",
                        "audio/mpegurl", "audio/x-mpegurl",
                        "application/mpegurl" -> MimeTypes.APPLICATION_M3U8;
                case "application/dash+xml", "video/vnd.mpeg.dash.mpd" -> MimeTypes.APPLICATION_MPD;
                case "application/vnd.ms-sstr+xml" -> MimeTypes.APPLICATION_SS;
                case "application/octet-stream", "binary/octet-stream", "" -> null;
                // Only known media types may short-circuit the byte
                // sniffing below. Servers/CDNs often label playlists
                // text/html or text/plain; returning that as the mime
                // type sends an HLS URL to the progressive extractor
                // and playback fails for every such site.
                case "video/mp4", "video/x-matroska", "video/webm",
                        "video/mp2t", "video/x-flv", "video/quicktime",
                        "audio/mpeg", "audio/mp4", "audio/aac",
                        "audio/ogg", "audio/flac" -> type;
                default -> null;
            };
        }

        @Nullable
        private static String sniffMimeType(byte[] buffer, int length) {
            if (length <= 0) return null;
            String head = new String(buffer, 0, Math.min(length, 512),
                    java.nio.charset.StandardCharsets.UTF_8);
            String trimmed = head.stripLeading().replaceFirst("^\\uFEFF", "").stripLeading();
            if (trimmed.startsWith("#EXTM3U") || trimmed.startsWith("#EXT-X-")) {
                return MimeTypes.APPLICATION_M3U8;
            }
            if (trimmed.contains("<MPD ") || trimmed.contains("<MPD>") || trimmed.contains("<MPD\n")
                    || trimmed.contains("<MPD\r") || trimmed.contains("<MPD\t") || trimmed.contains("<MPD/")
                    || java.util.regex.Pattern.compile("<[A-Za-z_][\\w.-]*:MPD[\\s/>]").matcher(trimmed).find()) {
                return MimeTypes.APPLICATION_MPD;
            }
            if (length >= 8 && buffer[4] == 'f' && buffer[5] == 't'
                    && buffer[6] == 'y' && buffer[7] == 'p') {
                return MimeTypes.VIDEO_MP4;
            }
            if (length >= 4 && (buffer[0] & 0xFF) == 0x1A && (buffer[1] & 0xFF) == 0x45
                    && (buffer[2] & 0xFF) == 0xDF && (buffer[3] & 0xFF) == 0xA3) {
                return MimeTypes.VIDEO_MATROSKA;
            }
            if (length > 376 && buffer[0] == 0x47 && buffer[188] == 0x47 && buffer[376] == 0x47) {
                return MimeTypes.VIDEO_MP2T;
            }
            if (length >= 3 && buffer[0] == 'F' && buffer[1] == 'L' && buffer[2] == 'V') {
                return "video/x-flv";
            }
            if (length >= 3 && buffer[0] == 'I' && buffer[1] == 'D' && buffer[2] == '3') {
                return MimeTypes.AUDIO_MPEG;
            }
            return null;
        }
    }
}
