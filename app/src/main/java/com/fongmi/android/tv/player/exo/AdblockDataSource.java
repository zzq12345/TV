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
import java.util.Map;

/**
 * Exo-path ad filtering: wraps the data source and rewrites HLS media
 * playlists through {@link HlsAdFilter}. Everything that is not an
 * {@code .m3u8} response is passed through untouched, and when the adblock
 * preference (also driven by the custom-settings "AI去廣告" toggle, which
 * syncs into {@link Setting#isAdblock()}) is off the wrapper is not
 * installed at all, so playback is bit-identical to before.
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

    private final DataSource upstream;
    private byte[] filtered;
    private int filteredPosition;
    private long filteredRemaining;
    private boolean filtering;
    // Oversized playlist: after the buffered prefix, keep streaming
    // from upstream, capped at the requested window.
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
        filtering = isPlaylist(dataSpec);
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
            // Playlists are small; read the whole response, filter, then serve
            // from memory honouring the requested position/length window.
            long length = upstream.open(dataSpec.buildUpon().setPosition(0).setLength(C.LENGTH_UNSET).build());
            filteredUri = upstream.getUri() != null ? upstream.getUri() : dataSpec.uri;
            filteredHeaders = upstream.getResponseHeaders();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            boolean oversized = false;
            while ((read = upstream.read(chunk, 0, chunk.length)) != C.RESULT_END_OF_INPUT) {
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
                // Serve the buffered prefix (windowed) then stream the
                // rest unfiltered; upstream stays open.
                long skip = Math.min(dataSpec.position, original.length);
                // A window starting past the buffered prefix discards
                // the difference from the stream before serving.
                long discard = dataSpec.position - skip;
                while (discard > 0) {
                    int skipped = upstream.read(chunk, 0, (int) Math.min(chunk.length, discard));
                    if (skipped == C.RESULT_END_OF_INPUT) break;
                    if (skipped == 0) throw new IOException("Upstream returned 0 bytes");
                    discard -= skipped;
                }
                filtered = original;
                filteredPosition = (int) skip;
                long bufferedAvailable = original.length - skip;
                long totalAvailable = length == C.LENGTH_UNSET ? C.LENGTH_UNSET
                        : Math.max(0, length - dataSpec.position);
                if (dataSpec.length != C.LENGTH_UNSET) {
                    totalAvailable = totalAvailable == C.LENGTH_UNSET ? dataSpec.length
                            : Math.min(totalAvailable, dataSpec.length);
                }
                filteredRemaining = totalAvailable == C.LENGTH_UNSET ? bufferedAvailable
                        : Math.min(bufferedAvailable, totalAvailable);
                streamAfterBuffer = true;
                streamRemaining = totalAvailable == C.LENGTH_UNSET ? C.LENGTH_UNSET
                        : totalAvailable - filteredRemaining;
                return totalAvailable;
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

    private static boolean isPlaylist(DataSpec dataSpec) {
        // Never intercept local spider-proxy playlists: reading the whole
        // response and closing upstream disturbs the proxy's rolling live
        // session (and live playlists are not filtered anyway).
        if (isLoopbackHost(dataSpec.uri.getHost())) return false;
        String path = dataSpec.uri.getPath();
        return path != null && path.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8");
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
