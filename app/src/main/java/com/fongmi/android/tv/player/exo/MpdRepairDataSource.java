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

import com.github.catvod.utils.Task;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * DASH manifest tolerance (Exo path): some providers ship an MPD that is
 * not valid XML -- raw {@code &} in segment URLs instead of
 * {@code &amp;} -- and Media3's strict parser fails the whole channel
 * with "Manifest Malformed / XmlPullParserException: unterminated
 * entity ref". This wrapper sits in the data-source layer (instead of
 * swapping in a DashMediaSource with a custom manifest parser) so
 * sideloaded subtitles, DRM and the load policy keep going through
 * DefaultMediaSourceFactory exactly as before.
 *
 * <p>Only installed for items already resolved as DASH. Each response
 * is peeked at: anything that is not an MPD (media segments, including
 * a segment served from the manifest URI itself) streams through with
 * only the peeked prefix buffered; an MPD is read whole, repaired by
 * {@link DashManifestRepair} and served from memory. A well-formed
 * manifest is served byte-identical. mpv fetches URLs itself and has
 * no manifest-rewrite hook, so this is Exo-only, like the ad filter.
 */
@UnstableApi
final class MpdRepairDataSource implements DataSource {

    private static final int PEEK_BYTES = 32768;
    private static final int MAX_MANIFEST_BYTES = 16 * 1024 * 1024;

    private final DataSource upstream;
    private byte[] buffered;
    private int bufferedPosition;
    private long bufferedRemaining;
    private boolean bufferedOnly;
    private boolean upstreamClosed;
    // Snapshotted before the internal upstream close in buffered mode,
    // mirroring AdblockDataSource: relative segment URIs resolve
    // against getUri() after open() returns.
    private Uri bufferedUri;
    private Map<String, List<String>> bufferedHeaders;

    private MpdRepairDataSource(DataSource upstream) {
        this.upstream = upstream;
    }

    static DataSource.Factory wrap(DataSource.Factory factory) {
        return () -> new MpdRepairDataSource(factory.createDataSource());
    }

    @Override
    public void addTransferListener(@NonNull TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(@NonNull DataSpec dataSpec) throws IOException {
        buffered = null;
        bufferedPosition = 0;
        bufferedRemaining = 0;
        bufferedOnly = false;
        upstreamClosed = false;
        bufferedUri = null;
        bufferedHeaders = null;
        // Generated data: manifests (YouTube) are well-formed by
        // construction, and ranged reads are segment/index fetches,
        // never the manifest itself (the parser loads from 0).
        if ("data".equalsIgnoreCase(dataSpec.uri.getScheme()) || dataSpec.position != 0
                || (dataSpec.length != C.LENGTH_UNSET && dataSpec.length > MAX_MANIFEST_BYTES)) {
            return upstream.open(dataSpec);
        }
        long length = upstream.open(dataSpec);
        byte[] prefix = new byte[PEEK_BYTES];
        int prefixLength = 0;
        while (prefixLength < prefix.length) {
            int read = upstream.read(prefix, prefixLength, prefix.length - prefixLength);
            if (read == C.RESULT_END_OF_INPUT) break;
            prefixLength += read;
        }
        if (!looksLikeMpd(prefix, prefixLength)) {
            // A segment: serve the peeked prefix, then stream the rest.
            buffered = prefix;
            bufferedRemaining = prefixLength;
            return length;
        }
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        whole.write(prefix, 0, prefixLength);
        byte[] chunk = new byte[8192];
        int read;
        boolean oversized = false;
        while ((read = upstream.read(chunk, 0, chunk.length)) != C.RESULT_END_OF_INPUT) {
            if (whole.size() + read > MAX_MANIFEST_BYTES) {
                // Pathological manifest: stop buffering, serve what was
                // read plus the rest of the stream unrepaired rather
                // than holding it all in memory.
                oversized = true;
                buffered = whole.toByteArray();
                bufferedRemaining = buffered.length;
                // The chunk just read still has to be served: prepend
                // it by keeping it after the buffered prefix.
                byte[] rest = new byte[read];
                System.arraycopy(chunk, 0, rest, 0, read);
                buffered = concat(buffered, rest);
                bufferedRemaining = buffered.length;
                break;
            }
            whole.write(chunk, 0, read);
        }
        if (oversized) return length;
        bufferedUri = upstream.getUri() != null ? upstream.getUri() : dataSpec.uri;
        bufferedHeaders = upstream.getResponseHeaders();
        upstream.close();
        upstreamClosed = true;
        byte[] manifest = whole.toByteArray();
        byte[] repaired = DashManifestRepair.repair(manifest);
        buffered = repaired == null ? manifest : repaired;
        bufferedOnly = true;
        long available = buffered.length;
        if (dataSpec.length != C.LENGTH_UNSET) available = Math.min(available, dataSpec.length);
        bufferedRemaining = available;
        return available;
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = new byte[first.length + second.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static boolean looksLikeMpd(byte[] buffer, int length) {
        // The MPD root (or an XML declaration followed by it) within the
        // peeked head; junk printed before the manifest is tolerated by
        // the repair, so search rather than anchor.
        String head = new String(buffer, 0, length, java.nio.charset.StandardCharsets.ISO_8859_1);
        if (head.contains("<MPD")) return true;
        // UTF-16 manifests interleave NUL bytes between the ASCII.
        return head.contains("<\u0000M\u0000P\u0000D") || head.contains("\u0000<\u0000M\u0000P\u0000D");
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
        if (buffered != null && bufferedRemaining > 0 && bufferedPosition < buffered.length) {
            int count = (int) Math.min(Math.min(length, bufferedRemaining), buffered.length - bufferedPosition);
            System.arraycopy(buffered, bufferedPosition, buffer, offset, count);
            bufferedPosition += count;
            bufferedRemaining -= count;
            return count;
        }
        if (bufferedOnly) return C.RESULT_END_OF_INPUT;
        return upstream.read(buffer, offset, length);
    }

    @Nullable
    @Override
    public Uri getUri() {
        return bufferedOnly && bufferedUri != null ? bufferedUri : upstream.getUri();
    }

    @NonNull
    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return bufferedOnly && bufferedHeaders != null ? bufferedHeaders : upstream.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
        buffered = null;
        bufferedOnly = false;
        bufferedUri = null;
        bufferedHeaders = null;
        if (upstreamClosed) return;
        upstreamClosed = true;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Same reasoning as AdblockDataSource: closing an OkHttp
            // response can write an HTTP/2 RST frame, which throws on
            // the main thread; hand it to a background thread instead.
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
}
