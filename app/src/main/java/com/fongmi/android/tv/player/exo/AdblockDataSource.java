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
    private boolean filtering;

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
        if (!filtering) return upstream.open(dataSpec);
        // Playlists are small; read the whole response, filter, then serve
        // from memory honouring the requested position/length window.
        long length = upstream.open(dataSpec.buildUpon().setPosition(0).setLength(C.LENGTH_UNSET).build());
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = upstream.read(chunk, 0, chunk.length)) != C.RESULT_END_OF_INPUT) {
            buffer.write(chunk, 0, read);
        }
        upstream.close();
        String playlist = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        Uri uri = getUri() != null ? getUri() : dataSpec.uri;
        String result = HlsAdFilter.filter(playlist, uri.toString());
        filtered = result.getBytes(StandardCharsets.UTF_8);
        filteredPosition = (int) Math.min(dataSpec.position, filtered.length);
        long available = filtered.length - filteredPosition;
        if (dataSpec.length != C.LENGTH_UNSET) available = Math.min(available, dataSpec.length);
        return available;
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
        if (!filtering) return upstream.read(buffer, offset, length);
        if (filteredPosition >= filtered.length) return C.RESULT_END_OF_INPUT;
        int count = Math.min(length, filtered.length - filteredPosition);
        System.arraycopy(filtered, filteredPosition, buffer, offset, count);
        filteredPosition += count;
        return count;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return upstream.getUri();
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return upstream.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
        filtered = null;
        filtering = false;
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
        String path = dataSpec.uri.getPath();
        return path != null && path.toLowerCase().endsWith(".m3u8");
    }
}
