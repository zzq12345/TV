package androidx.media3.exoplayer.source;

import android.net.Uri;
import android.os.Bundle;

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
 * <p>Degradation vs the private variant: probing is synchronous on
 * the calling thread (only for otherwise-unidentifiable http(s)
 * URLs; identifiable URLs never probe), so a slow server can delay
 * source creation for those URLs. Probe failures fall back to the
 * delegate's default handling instead of failing playback.
 */
public final class ContentTypeResolvingMediaSource extends WrappingMediaSource {

    public ContentTypeResolvingMediaSource(MediaSource mediaSource) {
        super(mediaSource);
    }

    public static final class Factory implements MediaSource.Factory {

        private static final Map<String, String> RESOLVED_MIME_TYPES = new ConcurrentHashMap<>();
        private static final int PROBE_BYTES = 4096;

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
            MediaItem resolved = resolve(mediaItem);
            return new ContentTypeResolvingMediaSource(delegate.createMediaSource(resolved));
        }

        private MediaItem resolve(MediaItem mediaItem) {
            if (mediaItem.localConfiguration == null) return mediaItem;
            Uri uri = mediaItem.localConfiguration.uri;
            String mimeType = mediaItem.localConfiguration.mimeType;
            String path = uri.getPath();
            if (Util.inferContentType(path == null ? "" : path, mimeType) != C.CONTENT_TYPE_OTHER) {
                return mediaItem;
            }
            String scheme = uri.getScheme();
            if (!"http".equals(scheme) && !"https".equals(scheme)) return mediaItem;
            String cacheKey = uri.toString();
            String resolvedMimeType = RESOLVED_MIME_TYPES.get(cacheKey);
            if (resolvedMimeType == null) {
                resolvedMimeType = probe(mediaItem, uri);
                if (resolvedMimeType != null) RESOLVED_MIME_TYPES.put(cacheKey, resolvedMimeType);
            }
            if (resolvedMimeType == null) return mediaItem;
            return mediaItem.buildUpon().setMimeType(resolvedMimeType).build();
        }

        @Nullable
        private String probe(MediaItem mediaItem, Uri uri) {
            DataSource dataSource = dataSourceFactory.createDataSource();
            try {
                DataSpec dataSpec = new DataSpec.Builder()
                        .setUri(uri)
                        .setPosition(0)
                        .setLength(PROBE_BYTES)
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
                } catch (IOException ignored) {
                    // Probe cleanup must never fail playback.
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
                        "audio/mpegurl", "audio/x-mpegurl" -> MimeTypes.APPLICATION_M3U8;
                case "application/dash+xml" -> MimeTypes.APPLICATION_MPD;
                case "application/vnd.ms-sstr+xml" -> MimeTypes.APPLICATION_SS;
                case "application/octet-stream", "binary/octet-stream", "" -> null;
                default -> type.contains("/") ? type : null;
            };
        }

        @Nullable
        private static String sniffMimeType(byte[] buffer, int length) {
            if (length <= 0) return null;
            String head = new String(buffer, 0, Math.min(length, 512),
                    java.nio.charset.StandardCharsets.UTF_8);
            String trimmed = head.stripLeading();
            if (trimmed.startsWith("#EXTM3U")) return MimeTypes.APPLICATION_M3U8;
            if (trimmed.contains("<MPD")) return MimeTypes.APPLICATION_MPD;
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
