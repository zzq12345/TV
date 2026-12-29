package com.fongmi.android.tv.player.exo;

import android.net.Uri;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import com.fongmi.android.tv.setting.Setting;
import com.github.catvod.utils.Task;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Exo-path ad filtering: wraps the data source and rewrites HLS media
 * playlists through {@link HlsAdFilter}. When the adblock preference
 * (also driven by the custom-settings "AI去廣告" toggle, which syncs into
 * {@link Setting#isAdblock()}) is off the wrapper is not installed at
 * all, so playback is bit-identical to before.
 *
 * <p>Which requests are inspected: http(s) requests whose path contains
 * {@code m3u8}, plus http(s) requests with no known media extension
 * (extension-less and {@code .php}/query-style playlist URLs are common
 * in Chinese VOD sources and used to bypass filtering entirely). Known
 * media extensions ({@code .ts}, {@code .mp4}, {@code .mpd}, ...) and
 * loopback (local spider proxy) requests pass through untouched.
 * Inspected requests are sniffed on their first bytes: only a response
 * starting with {@code #EXTM3U} is buffered and filtered; anything else
 * is streamed through after the sniffed prefix via the same
 * buffer-then-stream mechanism as an oversized playlist, so a large
 * media file behind an extension-less URL is never fully buffered.
 * Extension-less candidates are opened with the caller's original
 * {@link DataSpec}, preserving Range/position semantics exactly, and
 * are only filtered when the caller asked for the whole response
 * (position 0, unbounded length — the normal playlist load); a ranged
 * playlist response is streamed unfiltered rather than re-requested.
 * Definite {@code m3u8} paths keep the historical behaviour of opening
 * at position 0 unbounded and serving the requested window of the
 * filtered playlist.
 *
 * <p>mpv does not read through the app data source (it fetches URLs itself
 * and the old mpv AAR exposes no playlist-rewrite hook), so ad filtering
 * only applies to the Exo engine. That limitation is intentional and
 * documented rather than faked.
 */
@UnstableApi
final class AdblockDataSource implements DataSource {

    // A playlist larger than this is not buffered for filtering; it is
    // streamed through unfiltered instead of risking OOM (or reading an
    // endless mislabelled stream forever inside open()).
    private static final int MAX_PLAYLIST_BYTES = 16 * 1024 * 1024;
    // Sniffing gives up (treats the response as media) once this many
    // leading bytes still cannot decide: a real playlist starts with
    // #EXTM3U after at most a BOM and whitespace.
    private static final int MAX_SNIFF_BYTES = 4096;

    /** Extensions that are never playlists; never sniffed. */
    private static final String[] KNOWN_MEDIA_EXTENSIONS = {
            "ts", "m2ts", "mts", "m4s", "mp4", "m4v", "mov", "mkv", "webm",
            "avi", "flv", "mpd", "aac", "mp3", "m4a", "mp2", "ogg", "oga",
            "opus", "wav", "flac", "ac3", "eac3", "jpg", "jpeg", "png",
            "gif", "webp", "avif", "svg", "vtt", "srt", "ass", "ssa",
            "ttml", "dfxp", "key",
    };

    private final DataSource upstream;
    private byte[] filtered;
    private int filteredPosition;
    private long filteredRemaining;
    private boolean filtering;
    // Buffer-then-stream (oversized playlist, or a sniffed response that
    // turned out not to be a playlist): after the buffered prefix, keep
    // streaming from upstream, capped at the requested window.
    private boolean streamAfterBuffer;
    private long streamRemaining = C.LENGTH_UNSET;
    // Captured before the internal upstream close in filtering mode:
    // after close, upstream.getUri()/getResponseHeaders() are null/empty,
    // but HLS playlist loading resolves relative segment URIs against
    // getUri() after open() returns. Returning null there breaks every
    // playlist (IO unspecified), so the values are snapshotted here.
    private Uri filteredUri;
    private Map<String, List<String>> filteredHeaders;
    private boolean upstreamClosed;
    // Bumped on every open so a main-thread close handed to a
    // background thread cannot close a later reopen (playlist loaders
    // reuse this instance across refreshes/retries).
    private int openGeneration;

    private AdblockDataSource(DataSource upstream) {
        this.upstream = upstream;
    }

    static DataSource.Factory wrap(DataSource.Factory factory) {
        return () -> new AdblockDataSource(factory.createDataSource());
    }

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(@NonNull DataSpec dataSpec) throws IOException {
        synchronized (this) {
            openGeneration++;
            upstreamClosed = false;
        }
        boolean definite = isDefinitePlaylistPath(dataSpec.uri.getPath());
        filtering = isSniffCandidate(dataSpec.uri.getScheme(), dataSpec.uri.getHost(),
                dataSpec.uri.getPath());
        // Reset every field: a failed reopen must never serve the
        // previous playlist's bytes from read().
        filtered = null;
        filteredPosition = 0;
        filteredRemaining = 0;
        streamAfterBuffer = false;
        streamRemaining = C.LENGTH_UNSET;
        filteredUri = null;
        filteredHeaders = null;
        if (!filtering) {
            try {
                return upstream.open(dataSpec);
            } catch (IOException | RuntimeException e) {
                closeUpstreamAfterFailedOpen();
                throw e;
            }
        }
        try {
            // Definite playlists are read whole from position 0 and the
            // requested window is served from the filtered result, as
            // before. Extension-less candidates keep the caller's spec
            // so Range requests for actual media stay exact.
            long length = definite
                    ? upstream.open(dataSpec.buildUpon().setPosition(0).setLength(C.LENGTH_UNSET).build())
                    : upstream.open(dataSpec);
            filteredUri = upstream.getUri() != null ? upstream.getUri() : dataSpec.uri;
            filteredHeaders = upstream.getResponseHeaders();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            boolean eof = false;
            int sniff = 0;
            while (sniff == 0 && !eof) {
                int read = upstream.read(chunk, 0, chunk.length);
                if (read == C.RESULT_END_OF_INPUT) {
                    eof = true;
                    break;
                }
                if (read == 0) throw new IOException("Upstream returned 0 bytes");
                buffer.write(chunk, 0, read);
                sniff = sniffPlaylist(buffer.toByteArray());
                if (sniff == 0 && buffer.size() > MAX_SNIFF_BYTES) sniff = -1;
            }
            boolean wholeResponse = definite
                    || (dataSpec.position == 0 && dataSpec.length == C.LENGTH_UNSET);
            if (sniff != 1 || !wholeResponse) {
                // Not a playlist (or only a ranged slice of one): serve
                // the sniffed prefix, then stream the rest unfiltered.
                return serveBufferThenStream(buffer.toByteArray(), length, dataSpec,
                        !definite, eof, chunk);
            }
            boolean oversized = false;
            while (!eof) {
                int read = upstream.read(chunk, 0, chunk.length);
                if (read == C.RESULT_END_OF_INPUT) break;
                if (read == 0) throw new IOException("Upstream returned 0 bytes");
                if (buffer.size() + read > MAX_PLAYLIST_BYTES) {
                    oversized = true;
                    buffer.write(chunk, 0, read);
                    break;
                }
                buffer.write(chunk, 0, read);
            }
            byte[] original = buffer.toByteArray();
            if (oversized) {
                return serveBufferThenStream(original, length, dataSpec, !definite, false, chunk);
            }
            upstream.close();
            synchronized (this) {
                upstreamClosed = true;
            }
            String playlist = new String(original, StandardCharsets.UTF_8);
            String result = HlsAdFilter.filter(playlist, filteredUri.toString());
            // Unchanged playlists (live, master, no ads found) are
            // served byte-identical: re-encoding would mangle any
            // non-UTF-8 bytes the provider shipped.
            filtered = result.equals(playlist) ? original : result.getBytes(StandardCharsets.UTF_8);
            filteredPosition = (int) Math.min(dataSpec.position, filtered.length);
            long available = filtered.length - filteredPosition;
            if (dataSpec.length != C.LENGTH_UNSET) available = Math.min(available, dataSpec.length);
            filteredRemaining = available;
            return available;
        } catch (IOException | RuntimeException e) {
            // Callers do not reliably close() after a failed open();
            // do not leak the upstream connection on a read error.
            closeUpstreamAfterFailedOpen();
            throw e;
        }
    }

    /**
     * Serves {@code buffered} (already read from upstream) followed by
     * the rest of the upstream stream, honouring the caller's window.
     * When {@code upstreamAtWindowStart} the buffer starts exactly at
     * {@code dataSpec.position} (extension-less candidate opened with
     * the caller's spec); otherwise the buffer starts at position 0 and
     * the window is applied here, discarding from the stream when the
     * window starts past the buffered prefix.
     */
    private long serveBufferThenStream(byte[] buffered, long upstreamLength, DataSpec dataSpec,
                                       boolean upstreamAtWindowStart, boolean eof,
                                       byte[] chunk) throws IOException {
        long skip = upstreamAtWindowStart ? 0 : Math.min(dataSpec.position, buffered.length);
        long discard = upstreamAtWindowStart ? 0 : dataSpec.position - skip;
        while (discard > 0 && !eof) {
            int skipped = upstream.read(chunk, 0, (int) Math.min(chunk.length, discard));
            if (skipped == C.RESULT_END_OF_INPUT) break;
            if (skipped == 0) throw new IOException("Upstream returned 0 bytes");
            discard -= skipped;
        }
        filtered = buffered;
        filteredPosition = (int) skip;
        long bufferedAvailable = buffered.length - skip;
        long totalAvailable;
        if (eof) {
            totalAvailable = bufferedAvailable;
        } else if (upstreamAtWindowStart) {
            totalAvailable = upstreamLength;
        } else {
            totalAvailable = upstreamLength == C.LENGTH_UNSET ? C.LENGTH_UNSET
                    : Math.max(0, upstreamLength - dataSpec.position);
        }
        if (dataSpec.length != C.LENGTH_UNSET) {
            totalAvailable = totalAvailable == C.LENGTH_UNSET ? dataSpec.length
                    : Math.min(totalAvailable, dataSpec.length);
        }
        filteredRemaining = totalAvailable == C.LENGTH_UNSET ? bufferedAvailable
                : Math.min(bufferedAvailable, totalAvailable);
        streamAfterBuffer = true;
        streamRemaining = eof ? 0
                : totalAvailable == C.LENGTH_UNSET ? C.LENGTH_UNSET
                : totalAvailable - filteredRemaining;
        return totalAvailable;
    }

    private void closeUpstreamAfterFailedOpen() {
        synchronized (this) {
            if (upstreamClosed) return;
            upstreamClosed = true;
        }
        try {
            upstream.close();
        } catch (IOException | RuntimeException ignored) {
            // The original open failure is the one that matters.
        }
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (!filtering) return upstream.read(buffer, offset, length);
        if (filtered != null && filteredRemaining > 0 && filteredPosition < filtered.length) {
            int count = (int) Math.min(Math.min(length, filteredRemaining), filtered.length - filteredPosition);
            System.arraycopy(filtered, filteredPosition, buffer, offset, count);
            filteredPosition += count;
            filteredRemaining -= count;
            return count;
        }
        if (streamAfterBuffer && streamRemaining != 0) {
            int wanted = streamRemaining == C.LENGTH_UNSET ? length
                    : (int) Math.min(length, streamRemaining);
            int count = upstream.read(buffer, offset, wanted);
            if (count > 0 && streamRemaining != C.LENGTH_UNSET) streamRemaining -= count;
            return count;
        }
        return C.RESULT_END_OF_INPUT;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return filtering && filteredUri != null ? filteredUri : upstream.getUri();
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return filtering && filteredHeaders != null ? filteredHeaders : upstream.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
        filtered = null;
        filteredRemaining = 0;
        filtering = false;
        streamAfterBuffer = false;
        streamRemaining = C.LENGTH_UNSET;
        filteredUri = null;
        filteredHeaders = null;
        // Filtering mode already closed upstream inside open(); closing
        // the cache data source a second time is not part of its contract.
        final int generation;
        synchronized (this) {
            if (upstreamClosed) return;
            upstreamClosed = true;
            generation = openGeneration;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Closing the upstream OkHttp response can write an HTTP/2
            // RST frame, which throws NetworkOnMainThreadException on
            // the main thread. Loader threads close synchronously as
            // before; a main-thread close (e.g. a discarded probe
            // source) is handed to a background thread instead. The
            // generation check (held under the same lock open() bumps
            // it with) keeps that deferred close from killing a reopen
            // that raced ahead of it.
            Task.execute(() -> {
                synchronized (AdblockDataSource.this) {
                    if (generation != openGeneration) return;
                    try {
                        upstream.close();
                    } catch (IOException | RuntimeException ignored) {
                        // Cleanup must never fail playback.
                    }
                }
            });
            return;
        }
        synchronized (this) {
            if (generation == openGeneration) upstream.close();
        }
    }

    /** A path mentioning m3u8 anywhere, e.g. {@code /index.m3u8/token}. */
    static boolean isDefinitePlaylistPath(@Nullable String path) {
        return path != null && path.toLowerCase(Locale.ROOT).contains("m3u8");
    }

    /**
     * Whether a request is worth sniffing for {@code #EXTM3U}: http(s),
     * not loopback (never intercept local spider-proxy playlists:
     * reading the whole response and closing upstream disturbs the
     * proxy's rolling live session, and live playlists are not filtered
     * anyway), and either a definite playlist path or no known media
     * extension.
     */
    static boolean isSniffCandidate(@Nullable String scheme, @Nullable String host,
                                    @Nullable String path) {
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            return false;
        }
        if (isLoopbackHost(host)) return false;
        if (isDefinitePlaylistPath(path)) return true;
        return !hasKnownMediaExtension(path);
    }

    static boolean hasKnownMediaExtension(@Nullable String path) {
        if (path == null) return false;
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot <= slash || dot == path.length() - 1) return false;
        String extension = path.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (String known : KNOWN_MEDIA_EXTENSIONS) {
            if (extension.equals(known)) return true;
        }
        return false;
    }

    /**
     * Sniffs a response prefix: 1 when it starts a playlist
     * ({@code #EXTM3U} after an optional BOM/whitespace), -1 when it
     * definitely does not, 0 when more bytes are needed to decide.
     */
    static int sniffPlaylist(byte[] prefix) {
        int i = 0;
        // Optional UTF-8 BOM, possibly split across reads.
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        while (i < prefix.length && i < bom.length && prefix[i] == bom[i]) i++;
        if (i < bom.length && i == prefix.length) return 0;
        if (i < bom.length) i = 0; // not a BOM; judge from the start
        while (i < prefix.length && isAsciiWhitespace(prefix[i])) i++;
        String magic = "#EXTM3U";
        for (int j = 0; j < magic.length(); j++) {
            if (i + j >= prefix.length) return 0;
            if (prefix[i + j] != (byte) magic.charAt(j)) return -1;
        }
        return 1;
    }

    private static boolean isAsciiWhitespace(byte b) {
        return b == ' ' || b == '\t' || b == '\r' || b == '\n';
    }

    // Keep in sync with ContentTypeResolvingMediaSource.isLoopback:
    // "127." alone is not loopback ("127.example.com" is a remote host).
    static boolean isLoopbackHost(@Nullable String host) {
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
}
