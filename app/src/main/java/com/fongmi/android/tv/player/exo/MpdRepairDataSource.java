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
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    // Root element with a name boundary, optionally namespace-prefixed.
    private static final Pattern ROOT = Pattern.compile("<(?:[A-Za-z_][\\w.-]*:)?MPD(?=[\\s/>])");
    private static final Pattern PERIOD = Pattern.compile("<(?:[A-Za-z_][\\w.-]*:)?(?:Period|AdaptationSet)(?=[\\s/>])");

    private final DataSource upstream;
    private byte[] buffered;
    private int bufferedPosition;
    private long bufferedRemaining;
    // Chunk already read past the manifest size cap, served after the
    // buffered prefix without copying the whole prefix to append it.
    private byte[] pending;
    private int pendingPosition;
    private boolean bufferedOnly;
    private boolean upstreamClosed;
    // Total bytes this open may serve (the DataSpec length), so a
    // non-length-enforcing upstream cannot make a ranged read overrun.
    private long remainingTotal = C.LENGTH_UNSET;
    // Bumped on every open so a main-thread close handed to a
    // background thread cannot close a later reopen (retry/refresh
    // reuses this instance, e.g. DashManifestLoader).
    private int openGeneration;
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
        synchronized (this) {
            openGeneration++;
            upstreamClosed = false;
        }
        buffered = null;
        bufferedPosition = 0;
        bufferedRemaining = 0;
        pending = null;
        pendingPosition = 0;
        bufferedOnly = false;
        bufferedUri = null;
        bufferedHeaders = null;
        remainingTotal = dataSpec.length;
        // Generated data: manifests (YouTube) are well-formed by
        // construction, and ranged reads are segment/index fetches,
        // never the manifest itself (the parser loads from 0).
        if ("data".equalsIgnoreCase(dataSpec.uri.getScheme()) || dataSpec.position != 0
                || (dataSpec.length != C.LENGTH_UNSET && dataSpec.length > MAX_MANIFEST_BYTES)) {
            try {
                return upstream.open(dataSpec);
            } catch (IOException | RuntimeException e) {
                closeUpstreamAfterFailedOpen();
                throw e;
            }
        }
        try {
            long length = upstream.open(dataSpec);
            int peekSize = length == C.LENGTH_UNSET ? PEEK_BYTES
                    : (int) Math.min(PEEK_BYTES, length);
            byte[] prefix = new byte[Math.max(peekSize, 1)];
            int prefixLength = 0;
            while (prefixLength < peekSize) {
                int read = upstream.read(prefix, prefixLength, peekSize - prefixLength);
                if (read == C.RESULT_END_OF_INPUT) break;
                if (read == 0) throw new IOException("Upstream returned 0 bytes");
                prefixLength += read;
                // Stop peeking as soon as the answer is known: a
                // manifest is read whole below anyway, and a binary
                // segment must not stall open() until 32 KB trickle in.
                if (looksLikeMpd(prefix, prefixLength) || !couldBeMpd(prefix, prefixLength)) break;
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
            while ((read = upstream.read(chunk, 0, chunk.length)) != C.RESULT_END_OF_INPUT) {
                if (read == 0) throw new IOException("Upstream returned 0 bytes");
                if (whole.size() + read > MAX_MANIFEST_BYTES) {
                    // Pathological manifest: stop buffering, serve what
                    // was read plus the rest of the stream unrepaired
                    // rather than holding it all in memory.
                    buffered = whole.toByteArray();
                    bufferedRemaining = buffered.length;
                    pending = new byte[read];
                    System.arraycopy(chunk, 0, pending, 0, read);
                    pendingPosition = 0;
                    return length;
                }
                whole.write(chunk, 0, read);
            }
            bufferedUri = upstream.getUri() != null ? upstream.getUri() : dataSpec.uri;
            bufferedHeaders = upstream.getResponseHeaders();
            upstream.close();
            synchronized (this) {
                upstreamClosed = true;
            }
            byte[] manifest = whole.toByteArray();
            byte[] repaired = DashManifestRepair.repair(manifest);
            // A repaired result without any Period/AdaptationSet is not
            // a manifest that was misdetected (e.g. a text segment
            // quoting "<MPD"): serve the original bytes untouched
            // rather than the repairer's interpretation of them.
            buffered = repaired == null || !isPlausibleMpd(repaired) ? manifest : repaired;
            bufferedOnly = true;
            long available = buffered.length;
            if (dataSpec.length != C.LENGTH_UNSET) available = Math.min(available, dataSpec.length);
            bufferedRemaining = available;
            return available;
        } catch (IOException | RuntimeException e) {
            // Callers do not reliably close() after a failed open();
            // do not leak the upstream connection on a peek/read error.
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

    private boolean looksLikeMpd(byte[] buffer, int length) {
        // A response the server labels as media is a segment even if
        // its first bytes happen to contain "<MPD".
        String contentType = firstHeader(upstream.getResponseHeaders(), "Content-Type");
        if (contentType != null) {
            String type = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (type.startsWith("video/") || type.startsWith("audio/") || type.startsWith("image/")) {
                return false;
            }
        }
        String head = new String(buffer, 0, length, java.nio.charset.StandardCharsets.ISO_8859_1);
        // UTF-16 manifests interleave NUL bytes between the ASCII.
        if (head.contains("<\u0000M\u0000P\u0000D\u0000") || head.contains("\u0000<\u0000M\u0000P\u0000D")) {
            return true;
        }
        Matcher root = ROOT.matcher(head);
        if (!root.find()) return false;
        // Binary data before the root means this is a segment that
        // merely contains the bytes "<MPD", not a manifest with junk
        // printed before it (junk is text).
        for (int i = 0; i < root.start(); i++) {
            char c = head.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\r' && c != '\n') return false;
        }
        // A root far into the response (long junk/comment prolog) must
        // carry the DASH namespace to be believed; a root near the
        // start is accepted even from sloppy generators without one.
        if (root.start() > 2048) {
            int tagEnd = head.indexOf('>', root.start());
            String tag = head.substring(root.start(), tagEnd < 0 ? head.length() : tagEnd);
            if (!tag.contains("urn:mpeg:dash")) return false;
        }
        return true;
    }

    /** Whether more peek bytes could still turn this into an MPD. */
    private static boolean couldBeMpd(byte[] buffer, int length) {
        if (length < 512) return true;
        // UTF-16 text: NULs on every other byte.
        boolean utf16 = true;
        for (int i = 1; i < Math.min(length, 64); i += 2) {
            if (buffer[i] != 0 && buffer[i - 1] != 0) {
                utf16 = false;
                break;
            }
        }
        if (utf16) return true;
        for (int i = 0; i < length; i++) {
            int b = buffer[i] & 0xFF;
            if (b < 0x20 && b != '\t' && b != '\r' && b != '\n') return false;
        }
        String head = new String(buffer, 0, Math.min(length, 16), java.nio.charset.StandardCharsets.ISO_8859_1);
        return !head.startsWith("#EXT");
    }

    private static boolean isPlausibleMpd(byte[] bytes) {
        String text = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        if (PERIOD.matcher(text).find()) return true;
        // UTF-16: strip the interleaved NULs and look again.
        return text.indexOf('\u0000') >= 0 && PERIOD.matcher(text.replace("\u0000", "")).find();
    }

    @Nullable
    private static String firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)
                    && entry.getValue() != null && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    @Override
    public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (remainingTotal == 0) return C.RESULT_END_OF_INPUT;
        int wanted = remainingTotal == C.LENGTH_UNSET ? length
                : (int) Math.min(length, remainingTotal);
        int count;
        if (buffered != null && bufferedRemaining > 0 && bufferedPosition < buffered.length) {
            count = (int) Math.min(Math.min(wanted, bufferedRemaining), buffered.length - bufferedPosition);
            System.arraycopy(buffered, bufferedPosition, buffer, offset, count);
            bufferedPosition += count;
            bufferedRemaining -= count;
        } else if (pending != null && pendingPosition < pending.length) {
            count = Math.min(wanted, pending.length - pendingPosition);
            System.arraycopy(pending, pendingPosition, buffer, offset, count);
            pendingPosition += count;
        } else if (bufferedOnly) {
            return C.RESULT_END_OF_INPUT;
        } else {
            count = upstream.read(buffer, offset, wanted);
        }
        if (count > 0 && remainingTotal != C.LENGTH_UNSET) remainingTotal -= count;
        return count;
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
        pending = null;
        bufferedOnly = false;
        bufferedUri = null;
        bufferedHeaders = null;
        remainingTotal = C.LENGTH_UNSET;
        final int generation;
        synchronized (this) {
            if (upstreamClosed) return;
            upstreamClosed = true;
            generation = openGeneration;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Same reasoning as AdblockDataSource: closing an OkHttp
            // response can write an HTTP/2 RST frame, which throws on
            // the main thread; hand it to a background thread instead.
            // The generation check (held under the same lock open()
            // bumps it with) keeps that deferred close from killing a
            // reopen that raced ahead of it.
            Task.execute(() -> {
                synchronized (MpdRepairDataSource.this) {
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
}
