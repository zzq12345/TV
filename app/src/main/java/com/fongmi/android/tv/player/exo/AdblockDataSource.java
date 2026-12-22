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

    private final DataSource upstream;
    private byte[] filtered;
    private int filteredPosition;
    private long filteredRemaining;
    private boolean filtering;
    // Captured before the internal upstream close in filtering mode:
    // after close, upstream.getUri()/getResponseHeaders() are null/empty,
    // but HLS playlist loading resolves relative segment URIs against
    // getUri() after open() returns. Returning null there breaks every
    // playlist (IO unspecified), so the values are snapshotted here.
    private Uri filteredUri;
    private Map<String, List<String>> filteredHeaders;
    private boolean upstreamClosed;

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
        filtering = isPlaylist(dataSpec);
        upstreamClosed = false;
        filteredUri = null;
        filteredHeaders = null;
        if (!filtering) return upstream.open(dataSpec);
        // Playlists are small; read the whole response, filter, then serve
        // from memory honouring the requested position/length window.
        long length = upstream.open(dataSpec.buildUpon().setPosition(0).setLength(C.LENGTH_UNSET).build());
        filteredUri = upstream.getUri() != null ? upstream.getUri() : dataSpec.uri;
        filteredHeaders = upstream.getResponseHeaders();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = upstream.read(chunk, 0, chunk.length)) != C.RESULT_END_OF_INPUT) {
            buffer.write(chunk, 0, read);
        }
        upstream.close();
        upstreamClosed = true;
        String playlist = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        String result = HlsAdFilter.filter(playlist, filteredUri.toString());
        filtered = result.getBytes(StandardCharsets.UTF_8);
        filteredPosition = (int) Math.min(dataSpec.position, filtered.length);
        long available = filtered.length - filteredPosition;
        if (dataSpec.length != C.LENGTH_UNSET) available = Math.min(available, dataSpec.length);
        filteredRemaining = available;
        return available;
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
        if (!filtering) return upstream.read(buffer, offset, length);
        if (filtered == null || filteredRemaining <= 0 || filteredPosition >= filtered.length) return C.RESULT_END_OF_INPUT;
        int count = (int) Math.min(Math.min(length, filteredRemaining), filtered.length - filteredPosition);
        System.arraycopy(filtered, filteredPosition, buffer, offset, count);
        filteredPosition += count;
        filteredRemaining -= count;
        return count;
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
        filtering = false;
        filteredUri = null;
        filteredHeaders = null;
        // Filtering mode already closed upstream inside open(); closing
        // the cache data source a second time is not part of its contract.
        if (upstreamClosed) return;
        upstreamClosed = true;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Closing the upstream OkHttp response can write an HTTP/2
            // RST frame, which throws NetworkOnMainThreadException on
            // the main thread. Loader threads close synchronously as
            // before; a main-thread close (e.g. a discarded probe
            // source) is handed to a background thread instead. The
            // instance is not reused after a main-thread close.
            DataSource toClose = upstream;
            Task.execute(() -> {
                try {
                    toClose.close();
                } catch (IOException | RuntimeException ignored) {
                    // Cleanup must never fail playback.
                }
            });
            return;
        }
        upstream.close();
    }

    private static boolean isPlaylist(DataSpec dataSpec) {
        // Never intercept local spider-proxy playlists: reading the whole
        // response and closing upstream disturbs the proxy's rolling live
        // session (and live playlists are not filtered anyway).
        String host = dataSpec.uri.getHost();
        if (host != null && (host.equals("127.0.0.1") || host.equalsIgnoreCase("localhost")
                || host.equals("::1") || host.equals("[::1]") || host.startsWith("127."))) {
            return false;
        }
        String path = dataSpec.uri.getPath();
        return path != null && path.toLowerCase().endsWith(".m3u8");
    }
}
