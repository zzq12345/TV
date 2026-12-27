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

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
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
            // Response headers do not change during an open, so the
            // media-label verdict is taken once, not re-parsed from the
            // header map after every peek read. A media-labelled
            // response is a segment whatever its first bytes contain
            // (see isMediaLabel), so its peek ends at the first read:
            // waiting to accumulate 512 bytes before open() returns
            // only stalls the segment's first read on a trickling
            // live-edge response whose classification is already final.
            boolean mediaLabel = isMediaLabel(upstream.getResponseHeaders());
            int peekSize = length == C.LENGTH_UNSET ? PEEK_BYTES
                    : (int) Math.min(PEEK_BYTES, length);
            byte[] prefix = new byte[Math.max(peekSize, 1)];
            int prefixLength = 0;
            boolean mpd = false;
            int evaluatedLength = -1;
            while (prefixLength < peekSize) {
                int read = upstream.read(prefix, prefixLength, peekSize - prefixLength);
                if (read == C.RESULT_END_OF_INPUT) break;
                if (read == 0) throw new IOException("Upstream returned 0 bytes");
                prefixLength += read;
                if (mediaLabel) break;
                // Stop peeking as soon as the answer is known: a
                // manifest is read whole below anyway, and a binary
                // segment must not stall open() until 32 KB trickle in.
                mpd = looksLikeMpd(prefix, prefixLength);
                evaluatedLength = prefixLength;
                if (mpd || !couldBeMpd(prefix, prefixLength)) break;
            }
            // Reuse the loop's verdict when it covered the final prefix
            // instead of rescanning it; only an EOF/empty peek (never
            // evaluated, or evaluated before the last bytes) rescans.
            if (!mediaLabel && evaluatedLength != prefixLength) {
                mpd = looksLikeMpd(prefix, prefixLength);
            }
            if (mediaLabel || !mpd) {
                // A segment: serve the peeked prefix, then stream the rest.
                buffered = prefix;
                bufferedRemaining = prefixLength;
                return length;
            }
            // Read the manifest whole, directly into the array that
            // will be served from: no chunk buffer copied into a
            // ByteArrayOutputStream and copied out again at the end.
            // A known length within the cap is allocated exactly; an
            // unknown length reuses the peek array and doubles it, so
            // growth copies stay amortised. One byte past the cap is
            // enough to prove the manifest is oversized.
            byte[] whole;
            int filled = prefixLength;
            if (length != C.LENGTH_UNSET && length <= MAX_MANIFEST_BYTES && length > prefix.length) {
                whole = new byte[(int) length];
                System.arraycopy(prefix, 0, whole, 0, prefixLength);
            } else {
                whole = prefix;
            }
            while (true) {
                if (filled > MAX_MANIFEST_BYTES) {
                    // Pathological manifest: stop buffering, serve what
                    // was read plus the rest of the stream unrepaired
                    // rather than holding it all in memory.
                    buffered = whole;
                    bufferedRemaining = filled;
                    return length;
                }
                if (filled == whole.length) {
                    // Exactly full: probe for one more chunk before
                    // growing, so a manifest that ends exactly at the
                    // capacity (the known-length case) is not copied
                    // into a doubled array just to read EOF. An
                    // upstream serving more than its stated length is
                    // still read whole, as before.
                    byte[] probe = new byte[8192];
                    int read = upstream.read(probe, 0,
                            (int) Math.min(probe.length, MAX_MANIFEST_BYTES + 1L - filled));
                    if (read == C.RESULT_END_OF_INPUT) break;
                    if (read == 0) throw new IOException("Upstream returned 0 bytes");
                    int capacity = (int) Math.min(MAX_MANIFEST_BYTES + 1L,
                            Math.max(whole.length * 2L, (long) filled + read));
                    whole = Arrays.copyOf(whole, capacity);
                    System.arraycopy(probe, 0, whole, filled, read);
                    filled += read;
                    continue;
                }
                int toRead = (int) Math.min(whole.length - filled,
                        MAX_MANIFEST_BYTES + 1L - filled);
                int read = upstream.read(whole, filled, toRead);
                if (read == C.RESULT_END_OF_INPUT) break;
                if (read == 0) throw new IOException("Upstream returned 0 bytes");
                filled += read;
            }
            bufferedUri = upstream.getUri() != null ? upstream.getUri() : dataSpec.uri;
            bufferedHeaders = upstream.getResponseHeaders();
            upstream.close();
            synchronized (this) {
                upstreamClosed = true;
            }
            byte[] repaired = DashManifestRepair.repair(whole, filled);
            // A repaired result without any Period/AdaptationSet is not
            // a manifest that was misdetected (e.g. a text segment
            // quoting "<MPD"): serve the original bytes untouched
            // rather than the repairer's interpretation of them. An
            // unrepaired (well-formed) manifest is served as read,
            // from the same array, with no copy.
            long available;
            if (repaired != null && isPlausibleMpd(repaired, repaired.length)) {
                buffered = repaired;
                available = repaired.length;
            } else {
                buffered = whole;
                available = filled;
            }
            bufferedOnly = true;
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

    /**
     * A response the server labels as media is a segment even if its
     * first bytes happen to contain "{@code <MPD}".
     * {@code video/vnd.mpeg.dash.mpd} is a manifest label some CDNs
     * use, not a media segment: excluding it here skipped the repair
     * and the raw-&amp; MPD died as Manifest Malformed / unterminated
     * entity ref, the exact fault this class exists to fix.
     */
    private static boolean isMediaLabel(Map<String, List<String>> headers) {
        String contentType = firstHeader(headers, "Content-Type");
        if (contentType == null) return false;
        String type = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return !type.equals("video/vnd.mpeg.dash.mpd")
                && (type.startsWith("video/") || type.startsWith("audio/")
                || type.startsWith("image/"));
    }

    /**
     * Whether the peeked prefix is an MPD root element, optionally
     * namespace-prefixed, with a name boundary. Byte-for-byte the
     * decision the previous ISO-8859-1 string + regex version made
     * (the media-label half now lives in {@link #isMediaLabel}), but
     * without allocating a string copy of the prefix and running a
     * regex over it after every peek read, on every segment open.
     */
    private static boolean looksLikeMpd(byte[] buffer, int length) {
        // UTF-16 manifests interleave NUL bytes between the ASCII.
        if (containsUtf16Mpd(buffer, length)) return true;
        int root = rootStart(buffer, length);
        if (root < 0) return false;
        // Binary data before the root means this is a segment that
        // merely contains the bytes "<MPD", not a manifest with junk
        // printed before it (junk is text).
        for (int i = 0; i < root; i++) {
            int b = buffer[i] & 0xFF;
            if (b < 0x20 && b != '\t' && b != '\r' && b != '\n') return false;
        }
        // A root far into the response (long junk/comment prolog) must
        // carry the DASH namespace to be believed; a root near the
        // start is accepted even from sloppy generators without one.
        if (root > 2048) {
            int tagEnd = indexOf(buffer, root, length, (byte) '>');
            int tagLimit = tagEnd < 0 ? length : tagEnd;
            if (!containsAscii(buffer, root, tagLimit, "urn:mpeg:dash")) return false;
        }
        return true;
    }

    /** Start of the first {@code <(?:prefix:)?MPD(?=[\s/>])}, or -1. */
    private static int rootStart(byte[] buffer, int length) {
        for (int i = 0; i < length; i++) {
            if (buffer[i] == '<' && matchesElement(buffer, i + 1, length, "MPD")) return i;
        }
        return -1;
    }

    /**
     * Whether an element name at {@code pos} is {@code name} or
     * {@code prefix:name} (prefix {@code [A-Za-z_][\w.-]*}), followed
     * by a name boundary {@code [\s/>]}. The regex alternation this
     * replaces could match either way at the same position (e.g.
     * {@code <MPD:MPD>}); both are tried here too.
     */
    private static boolean matchesElement(byte[] buffer, int pos, int length, String name) {
        if (matchesName(buffer, pos, length, name)) return true;
        if (pos < length && isNameStart(buffer[pos])) {
            int j = pos + 1;
            while (j < length && isNameChar(buffer[j])) j++;
            if (j < length && buffer[j] == ':') {
                return matchesName(buffer, j + 1, length, name);
            }
        }
        return false;
    }

    private static boolean matchesName(byte[] buffer, int pos, int length, String name) {
        int end = pos + name.length();
        if (end >= length) return false; // the boundary byte must be present
        for (int i = 0; i < name.length(); i++) {
            if (buffer[pos + i] != (byte) name.charAt(i)) return false;
        }
        byte boundary = buffer[end];
        return boundary == ' ' || boundary == '\t' || boundary == '\n'
                || boundary == '\u000B' || boundary == '\f' || boundary == '\r'
                || boundary == '/' || boundary == '>';
    }

    private static boolean isNameStart(byte b) {
        return b >= 'A' && b <= 'Z' || b >= 'a' && b <= 'z' || b == '_';
    }

    /** {@code [\w.-]} with the default (ASCII) {@code \w}. */
    private static boolean isNameChar(byte b) {
        return isNameStart(b) || b >= '0' && b <= '9' || b == '.' || b == '-';
    }

    /** {@code <\0M\0P\0D\0} or {@code \0<\0M\0P\0D}, the UTF-16 spellings of the root. */
    private static boolean containsUtf16Mpd(byte[] buffer, int length) {
        for (int i = 0; i + 8 <= length; i++) {
            if (buffer[i] == '<' && buffer[i + 1] == 0 && buffer[i + 2] == 'M' && buffer[i + 3] == 0
                    && buffer[i + 4] == 'P' && buffer[i + 5] == 0 && buffer[i + 6] == 'D' && buffer[i + 7] == 0) {
                return true;
            }
            if (buffer[i] == 0 && buffer[i + 1] == '<' && buffer[i + 2] == 0 && buffer[i + 3] == 'M'
                    && buffer[i + 4] == 0 && buffer[i + 5] == 'P' && buffer[i + 6] == 0 && buffer[i + 7] == 'D') {
                return true;
            }
        }
        return false;
    }

    private static int indexOf(byte[] buffer, int from, int length, byte target) {
        for (int i = from; i < length; i++) {
            if (buffer[i] == target) return i;
        }
        return -1;
    }

    private static boolean containsAscii(byte[] buffer, int from, int to, String ascii) {
        int limit = to - ascii.length();
        for (int i = from; i <= limit; i++) {
            int j = 0;
            while (j < ascii.length() && buffer[i + j] == (byte) ascii.charAt(j)) j++;
            if (j == ascii.length()) return true;
        }
        return false;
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
        return !(buffer[0] == '#' && buffer[1] == 'E' && buffer[2] == 'X' && buffer[3] == 'T');
    }

    /**
     * Whether the bytes contain a {@code Period}/{@code AdaptationSet}
     * element. Scanned in place: the previous version first copied the
     * whole manifest into an ISO-8859-1 string to regex-search it, on
     * every refresh of a repaired manifest. The scan stops at the
     * first match, normally near the start.
     */
    private static boolean isPlausibleMpd(byte[] bytes, int length) {
        if (containsPeriod(bytes, length)) return true;
        // UTF-16: strip the interleaved NULs and look again. Only this
        // rare path allocates, and only when NULs are present at all.
        boolean hasNul = false;
        for (int i = 0; i < length; i++) {
            if (bytes[i] == 0) {
                hasNul = true;
                break;
            }
        }
        if (!hasNul) return false;
        byte[] stripped = new byte[length];
        int strippedLength = 0;
        for (int i = 0; i < length; i++) {
            if (bytes[i] != 0) stripped[strippedLength++] = bytes[i];
        }
        return containsPeriod(stripped, strippedLength);
    }

    private static boolean containsPeriod(byte[] buffer, int length) {
        for (int i = 0; i < length; i++) {
            if (buffer[i] != '<') continue;
            if (matchesElement(buffer, i + 1, length, "Period")
                    || matchesElement(buffer, i + 1, length, "AdaptationSet")) {
                return true;
            }
        }
        return false;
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
