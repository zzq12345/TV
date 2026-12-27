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
        // The sniff below only ever looks at the first 512 bytes
        // (text head) / 377 bytes (TS sync); reading the old 4096
        // before deciding was pure serial wait on dribble-rate
        // CDNs, and the ranged request asked for bytes nobody read.
        private static final int PROBE_BYTES = 512;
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
            String normalised = normalisedMimeType(uri, mimeType,
                    mediaItem.localConfiguration.drmConfiguration != null);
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
            // Hash the URI for the cache key: signed live URLs carry
            // tokens that must not sit in a process-lifetime map,
            // and a changed token is a different stream anyway.
            String cacheKey = cacheKey(uri);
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
        private static String normalisedMimeType(Uri uri, @Nullable String mimeType, boolean hasDrm) {
            if (mimeType != null) {
                String type = mimeType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
                switch (type) {
                    case "application/vnd.apple.mpegurl", "application/x-mpegurl",
                            "audio/mpegurl", "audio/x-mpegurl", "application/mpegurl",
                            // Bare format tokens from live configs that did
                            // not pass through LiveParser's conversion.
                            "hls", "m3u8" -> {
                        // A manifest label must not cover an .flv
                        // path: live configs carrying a stray
                        // manifest_type=mpd/hls for the Phoenix FLV
                        // channel sent FLV bytes into the DASH XML
                        // parser (Manifest Malformed, position:TEXT
                        // FLV) with no recovery. The concrete path
                        // extension wins, mirroring the explicit
                        // progressive label winning over a query
                        // ".mpd" below. DRM items keep their manifest
                        // label untouched: a protected DASH stream is
                        // never relabelled progressive here.
                        return flvPathOverridesManifestLabel(uri.getPath(), hasDrm)
                                ? "video/x-flv" : MimeTypes.APPLICATION_M3U8;
                    }
                    case "application/dash+xml", "video/vnd.mpeg.dash.mpd",
                            "dash", "mpd" -> {
                        return flvPathOverridesManifestLabel(uri.getPath(), hasDrm)
                                ? "video/x-flv" : MimeTypes.APPLICATION_MPD;
                    }
                    case "application/vnd.ms-sstr+xml" -> {
                        return flvPathOverridesManifestLabel(uri.getPath(), hasDrm)
                                ? "video/x-flv" : MimeTypes.APPLICATION_SS;
                    }
                    default -> {
                        // An explicit progressive type from the spider /
                        // live config wins over every URI/query signal
                        // and must never be probed: a format=flv channel
                        // whose signed query merely mentions ".mpd" was
                        // relabelled DASH and died in the MPD XML parser
                        // (Manifest Malformed), and probing a live FLV/TS
                        // endpoint spends its single connection/token so
                        // the real playback then 404s. If the label turns
                        // out wrong, the engine's container retry still
                        // recovers (Container Unsupported -> retry HLS).
                        // application/octet-stream is the engine retry's
                        // "do not resolve" sentinel for the same reason:
                        // without it the loopback default below re-adds
                        // the HLS label the retry just removed.
                        String progressive = progressiveMimeType(type);
                        if (progressive != null) return progressive;
                        if (type.startsWith("video/") || type.startsWith("audio/")
                                || type.equals("application/octet-stream")) {
                            return type;
                        }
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
                // A known progressive extension is identification
                // enough: label it and never probe. Live FLV/TS
                // gateways commonly allow one connection (or a
                // single-use token); the probe's ranged GET -- and its
                // unbounded retry -- spent it, so playback itself then
                // got 404/403 even though the channel was fine. A
                // playlist mis-served at such a path still recovers
                // through the engine's Container Unsupported retry.
                String progressive = progressiveMimeTypeForPath(lowerPath);
                if (progressive != null) return progressive;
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
                String value = marker.trim().toLowerCase(Locale.ROOT);
                switch (value) {
                    case "hls", "m3u8" -> {
                        return MimeTypes.APPLICATION_M3U8;
                    }
                    case "dash", "mpd" -> {
                        return MimeTypes.APPLICATION_MPD;
                    }
                    default -> {
                        // An explicit progressive marker (format=flv
                        // and friends) is identification too: honour
                        // it instead of falling through to the query
                        // substring scan below, which relabelled such
                        // channels HLS/DASH whenever the signed query
                        // mentioned a playlist name.
                        String progressive = progressiveMimeType(value);
                        if (progressive != null) return progressive;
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
                // be relabelled HLS/DASH over its own extension, and
                // the extension must end a parameter value: ".mpd"
                // inside a longer token/filename is not a manifest.
                String lowerQuery = query.toLowerCase(Locale.ROOT);
                if (hasQueryExtension(lowerQuery, ".m3u8")) return MimeTypes.APPLICATION_M3U8;
                if (hasQueryExtension(lowerQuery, ".mpd")) return MimeTypes.APPLICATION_MPD;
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

        /**
         * Bare progressive format token (flv, ts, mp4...) to its mime
         * type. Every container the progressive extractors / mpv can
         * open belongs here: a missing token (avi/mpg/wmv/rmvb/3gp/
         * ogv/f4v/vob and the audio containers before) sent an
         * already-identified path URL into the serial network probe
         * -- up to the 2.5s main-thread wait, plus a spent
         * single-use token on some gateways -- for no information.
         * The label only has to route to the progressive source;
         * extractor sniffing still picks the real container parser.
         */
        @Nullable
        private static String progressiveMimeType(String token) {
            return switch (token) {
                case "flv", "f4v" -> "video/x-flv";
                case "ts", "m2ts", "mts" -> MimeTypes.VIDEO_MP2T;
                case "mp4", "m4v" -> MimeTypes.VIDEO_MP4;
                case "mkv" -> MimeTypes.VIDEO_MATROSKA;
                case "webm" -> MimeTypes.VIDEO_WEBM;
                case "mov" -> "video/quicktime";
                case "avi", "divx" -> "video/x-msvideo";
                case "mpg", "mpeg", "m2v", "vob" -> "video/mpeg";
                case "wmv", "asf" -> "video/x-ms-asf";
                case "rm", "rmvb" -> "video/vnd.rn-realvideo";
                case "3gp", "3gpp" -> "video/3gpp";
                case "ogv" -> "video/ogg";
                case "mp3" -> MimeTypes.AUDIO_MPEG;
                case "m4a" -> MimeTypes.AUDIO_MP4;
                case "mka" -> "audio/x-matroska";
                case "aac" -> MimeTypes.AUDIO_AAC;
                case "ogg", "opus" -> "audio/ogg";
                case "flac" -> "audio/flac";
                case "wav" -> "audio/wav";
                default -> null;
            };
        }

        /**
         * True when an .flv/.f4v path must override an HLS/DASH/SS
         * manifest label. Narrow on purpose: FLV is the live-gateway
         * container a stray manifest_type label misroutes into the
         * manifest parsers, while other progressive extensions keep
         * the established label-wins behaviour. DRM never overrides.
         * Pure, for tests.
         */
        public static boolean flvPathOverridesManifestLabel(@Nullable String path, boolean hasDrm) {
            if (hasDrm || path == null) return false;
            String lower = path.toLowerCase(Locale.ROOT);
            return lower.endsWith(".flv") || lower.endsWith(".f4v");
        }

        /** Progressive mime type for a path's extension, or null. */
        @Nullable
        private static String progressiveMimeTypeForPath(String lowerPath) {
            int dot = lowerPath.lastIndexOf('.');
            int slash = lowerPath.lastIndexOf('/');
            if (dot < 0 || dot < slash || dot == lowerPath.length() - 1) return null;
            return progressiveMimeType(lowerPath.substring(dot + 1));
        }

        /** True when the extension ends a query parameter value. */
        private static boolean hasQueryExtension(String lowerQuery, String extension) {
            int index = lowerQuery.indexOf(extension);
            while (index >= 0) {
                int after = index + extension.length();
                if (after == lowerQuery.length()) return true;
                char next = lowerQuery.charAt(after);
                if (next == '&' || next == '#' || next == ';' || next == '%'
                        || next == '"' || next == '\'') {
                    return true;
                }
                index = lowerQuery.indexOf(extension, index + 1);
            }
            return false;
        }

        private static boolean hasKnownMediaExtension(@Nullable String path) {
            if (path == null) return false;
            String lower = path.toLowerCase(Locale.ROOT);
            for (String extension : new String[]{".mp4", ".m4v", ".mkv", ".webm", ".ts", ".m2ts",
                    ".mts", ".flv", ".f4v", ".mov", ".avi", ".divx", ".mpg", ".mpeg", ".m2v",
                    ".vob", ".wmv", ".asf", ".rm", ".rmvb", ".3gp", ".3gpp", ".ogv",
                    ".mp3", ".m4a", ".mka", ".aac", ".ogg", ".opus", ".flac", ".wav"}) {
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
                String result = probe(mediaItem, uri, new ProbeAttempt());
                if (result == null) rememberProbeFailure(cacheKey);
                return result;
            }
            ProbeAttempt attempt = new ProbeAttempt();
            Future<String> future = PROBE_EXECUTOR.submit(() -> probe(mediaItem, uri, attempt));
            try {
                String result = future.get(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (result == null) rememberProbeFailure(cacheKey);
                return result;
            } catch (TimeoutException e) {
                // Abandoning the wait is not enough: the probe thread
                // stays blocked in read() (OkHttp read timeout is 30s)
                // holding the gateway's single connection, so the real
                // playback that follows is rejected. Close its data
                // source from here to release the connection at once.
                future.cancel(true);
                attempt.close();
                rememberProbeFailure(cacheKey);
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                attempt.close();
                return null;
            } catch (ExecutionException e) {
                rememberProbeFailure(cacheKey);
                return null;
            }
        }

        private static String cacheKey(Uri uri) {
            try {
                byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(uri.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b));
                return hex.toString();
            } catch (Exception e) {
                return Integer.toHexString(uri.toString().hashCode());
            }
        }

        private static void rememberProbeFailure(String cacheKey) {
            if (PROBE_FAILED_AT.size() > 512) PROBE_FAILED_AT.clear();
            PROBE_FAILED_AT.put(cacheKey, System.currentTimeMillis());
        }

        /**
         * One probe attempt, so a main-thread timeout can close the
         * data source the probe thread is blocked on and release the
         * connection immediately instead of after the read timeout.
         */
        private static final class ProbeAttempt {
            @Nullable volatile DataSource dataSource;
            volatile boolean responded;

            void close() {
                DataSource source = dataSource;
                if (source == null) return;
                try {
                    source.close();
                } catch (IOException | RuntimeException ignored) {
                    // Releasing the probe connection is best-effort.
                }
            }
        }

        @Nullable
        private String probe(MediaItem mediaItem, Uri uri, ProbeAttempt attempt) {
            String result = probe(mediaItem, uri, PROBE_BYTES, attempt);
            if (result != null) return result;
            // Only a ranged request that never got a response (many
            // live gateways reject Range with 403/416 while a plain
            // GET returns the playlist) earns the unbounded retry.
            // When the ranged probe did answer but the head sniffed as
            // unknown, a second GET returns the same head -- it only
            // spends another connection/token on single-connection
            // gateways, and playback then 404s.
            if (attempt.responded) return null;
            return probe(mediaItem, uri, C.LENGTH_UNSET, attempt);
        }

        @Nullable
        private String probe(MediaItem mediaItem, Uri uri, long length, ProbeAttempt attempt) {
            DataSource dataSource = dataSourceFactory.createDataSource();
            attempt.dataSource = dataSource;
            try {
                DataSpec dataSpec = new DataSpec.Builder()
                        .setUri(uri)
                        .setPosition(0)
                        .setLength(length)
                        .setHttpRequestHeaders(extractHeaders(mediaItem))
                        .build();
                dataSource.open(dataSpec);
                attempt.responded = true;
                String fromHeader = mimeTypeFromContentType(
                        firstHeader(dataSource.getResponseHeaders(), "Content-Type"));
                if (fromHeader != null) return fromHeader;
                byte[] buffer = new byte[PROBE_BYTES];
                int read = 0;
                while (read < buffer.length) {
                    int result = dataSource.read(buffer, read, buffer.length - read);
                    if (result == C.RESULT_END_OF_INPUT) break;
                    read += result;
                    // Stop as soon as the head is decisive instead of
                    // filling all 4096 bytes: a live TS/FLV gateway
                    // that ignores Range streams endlessly, and at
                    // low bitrates (or behind a slow-start edge) the
                    // fill was pure serial wait before prepare could
                    // start -- the sniff itself needs at most 377
                    // bytes (TS syncs), 512 for an XML head, and
                    // under 8 for everything else. Closing early also
                    // releases the gateway's single connection sooner.
                    String decisive = sniffDecisive(buffer, read);
                    if (decisive != null) return decisive.isEmpty() ? null : decisive;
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
                        "video/x-msvideo", "video/mpeg", "video/x-ms-asf",
                        "video/x-ms-wmv", "video/vnd.rn-realvideo",
                        "video/3gpp", "video/ogg",
                        "audio/mpeg", "audio/mp4", "audio/aac",
                        "audio/ogg", "audio/opus", "audio/flac",
                        "audio/wav", "audio/x-wav", "audio/x-matroska" -> type;
                default -> null;
            };
        }

        /**
         * Incremental sniff verdict for a partially filled probe
         * buffer: a mime type when decisive, "" when decisively
         * unknown (no type sniffMimeType recognises can still
         * match), or null when more bytes could change the answer.
         * The recognisable heads are exhaustive: FLV/ID3 (3 bytes),
         * EBML (4), ftyp (8), #EXTM3U/#EXT-X- (7), an XML head
         * carrying &lt;MPD within the 512-byte scan window, and
         * MPEG-TS sync bytes at 0/188/376. Anything else is
         * unknown at 8 bytes instead of after a 4096-byte fill.
         */
        @Nullable
        private static String sniffDecisive(byte[] buffer, int length) {
            String sniffed = sniffMimeType(buffer, length);
            if (sniffed != null) return sniffed;
            if (length < 8) return null;
            // RIFF form type (AVI / WAVE) sits at bytes 8-11.
            if (length < 12 && buffer[0] == 'R' && buffer[1] == 'I'
                    && buffer[2] == 'F' && buffer[3] == 'F') return null;
            if (buffer[0] == 0x47 && length <= 376
                    && (length <= 188 || buffer[188] == 0x47)) return null;
            String head = new String(buffer, 0, Math.min(length, 512),
                    java.nio.charset.StandardCharsets.UTF_8);
            String trimmed = head.stripLeading().replaceFirst("^\\uFEFF", "").stripLeading();
            if (trimmed.isEmpty()) return length < 512 ? null : "";
            char first = trimmed.charAt(0);
            if (first == '<') return length < 512 ? null : "";
            if (first == '#') return trimmed.length() < 7 ? null : "";
            return "";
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
            // Extension-less VOD containers beyond the original set:
            // without a signature the probe answered "unknown" and
            // the item fell through unlabelled (still progressive,
            // so playable, but any HLS/DASH mislabel upstream then
            // had nothing to correct it). All heads are <= 12 bytes,
            // inside sniffDecisive's exhaustive list (RIFF waits for
            // its form type there).
            if (length >= 4 && buffer[0] == 'O' && buffer[1] == 'g'
                    && buffer[2] == 'g' && buffer[3] == 'S') {
                return "audio/ogg";
            }
            if (length >= 4 && buffer[0] == 'f' && buffer[1] == 'L'
                    && buffer[2] == 'a' && buffer[3] == 'C') {
                return "audio/flac";
            }
            if (length >= 12 && buffer[0] == 'R' && buffer[1] == 'I'
                    && buffer[2] == 'F' && buffer[3] == 'F') {
                if (buffer[8] == 'A' && buffer[9] == 'V' && buffer[10] == 'I') {
                    return "video/x-msvideo";
                }
                if (buffer[8] == 'W' && buffer[9] == 'A' && buffer[10] == 'V'
                        && buffer[11] == 'E') {
                    return "audio/wav";
                }
            }
            if (length >= 4 && (buffer[0] & 0xFF) == 0x30 && (buffer[1] & 0xFF) == 0x26
                    && (buffer[2] & 0xFF) == 0xB2 && (buffer[3] & 0xFF) == 0x75) {
                return "video/x-ms-asf";
            }
            if (length >= 4 && buffer[0] == '.' && buffer[1] == 'R'
                    && buffer[2] == 'M' && buffer[3] == 'F') {
                return "video/vnd.rn-realvideo";
            }
            if (length >= 4 && buffer[0] == 0 && buffer[1] == 0
                    && buffer[2] == 1 && (buffer[3] & 0xFF) == 0xBA) {
                return "video/mpeg";
            }
            if (length >= 2 && (buffer[0] & 0xFF) == 0xFF
                    && ((buffer[1] & 0xF6) == 0xF0)) {
                // ADTS sync (FFF1/FFF9); checked before the MP3
                // frame sync below, which shares the FFF prefix.
                return MimeTypes.AUDIO_AAC;
            }
            if (length >= 2 && (buffer[0] & 0xFF) == 0xFF
                    && (buffer[1] & 0xE0) == 0xE0) {
                return MimeTypes.AUDIO_MPEG;
            }
            return null;
        }
    }
}
