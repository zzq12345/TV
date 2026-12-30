package com.fongmi.android.tv.player.exo;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * HLS media-playlist ad filter (app-layer replacement for the private
 * MediaItem adblock flag, which public media3 does not have).
 *
 * <p>Design rule: rather miss an ad than delete content. Only VOD media
 * playlists are touched; master and live playlists are returned untouched
 * (removing live segments would shift {@code #EXT-X-MEDIA-SEQUENCE}
 * numbering and implicit IVs). Within a VOD playlist, segments are grouped
 * into consecutive runs (same directory prefix, same explicit/ad-marked
 * state, split at {@code #EXT-X-DISCONTINUITY}) and a run is removed only
 * on one of these signals, always subject to the safety caps below:
 * <ul>
 *   <li><b>Explicit markers</b>: segments inside
 *       {@code #EXT-X-CUE-OUT}..{@code #EXT-X-CUE-IN}, SCTE-35 out/in
 *       markers, or whose {@code #EXTINF} title carries an ad keyword.
 *       A contiguous explicit break is removed up to
 *       {@link #MAX_EXPLICIT_BREAK_SECONDS}.</li>
 *   <li><b>Ad features</b>: every segment in the run matches a known ad
 *       host, an {@code ad.}/{@code ads.}/{@code adserver.} subdomain, or
 *       a boundary-matched ad path component ({@code /ad/}, {@code /ads/},
 *       {@code /preroll/}, {@code /gg/}, ...), the run is at most
 *       {@link #MAX_AD_GROUP_SECONDS}, and it is discontinuity-separated,
 *       at the head/tail, or on a different prefix than the main content.
 *       Boundary matching means {@code adventure.ts} is not an ad.</li>
 *   <li><b>Prefix clustering</b>: the run's directory prefix differs from
 *       the duration-majority (main) prefix, the run is at most
 *       {@link #MAX_AD_GROUP_SECONDS}, its prefix does not recur all over
 *       the playlist (that is CDN rotation, i.e. content), and at least
 *       one extra signal holds: foreign host, an ad path feature, a
 *       segment-duration distribution clearly unlike the main content
 *       (e.g. uniform short segments), or head/tail position. This is
 *       what catches same-host Chinese VOD pre-/mid-rolls served from a
 *       different path prefix. Same host <em>and</em> same prefix is
 *       never removed on clustering alone.</li>
 *   <li><b>量子 (lziapi) signature</b>: on a {@code vip.lz}/{@code hd.lz}/
 *       {@code v.cdnlz} host, a discontinuity-separated run of at most
 *       {@link #MAX_AD_GROUP_SECONDS} whose first segment duration is
 *       6.433333s, 6.666667s or 15.x s is removed even when it shares
 *       host and prefix with the content (the stitched 澳门 ad breaks
 *       those CDNs insert). A lone run (whole playlist) is never
 *       removed this way.</li>
 *   <li><b>Auto-detected discontinuity break</b>: in a programme of at
 *       least {@link #MIN_PROGRAMME_SECONDS}, a run of at most
 *       {@link #MAX_AUTO_BREAK_SECONDS} that is discontinuity-separated
 *       on every side it has (head: discontinuity after it; tail:
 *       before it; mid: both) and whose neighbouring run(s) are each
 *       at least {@link #MIN_NEIGHBOUR_SECONDS} and many times longer
 *       is a stitched ad break, whatever the host, prefix or segment
 *       durations. A single such break is only auto-removed when it is
 *       at most {@link #MAX_SINGLE_AUTO_BREAK_SECONDS} (the usual
 *       15-30s 澳门 spot); a longer one needs at least one more
 *       candidate break in the same playlist (repeated short breaks
 *       amid long content are ads, a lone 45s chunk may be a scene).</li>
 * </ul>
 *
 * <p>Safety caps, applied after the signals: a contiguous removed region
 * longer than the applicable cap is kept whole; total removal must stay
 * below half the programme duration; a removed run carrying
 * {@code #EXT-X-KEY}/{@code #EXT-X-MAP} state is kept when the following
 * kept segment has none of its own and earlier kept state differs
 * (ambiguous which key/init the content needs), otherwise the key/map is
 * inherited by the next kept segment when it has none and no earlier kept
 * state exists (the common "key declared once on the first, ad, segment"
 * case). Encrypted playlists with implicit IVs only lose head/tail runs
 * (head removal bumps {@code #EXT-X-MEDIA-SEQUENCE} to preserve IVs);
 * mid-playlist removal there would shift IVs, so those runs are kept.
 * Anything ambiguous returns the original playlist unchanged.
 *
 * <p>Known limits: server-side ad insertion stitched into the main
 * prefix with no markers and no discontinuity separation (SSAI) is
 * indistinguishable from content and is kept; live and DASH/MPD
 * playlists are not filtered here. Conversely, a genuinely short
 * content chunk (recap/intermission) discontinuity-separated inside a
 * long programme can be auto-removed as a break.
 */
final class HlsAdFilter {

    /** Cap for a prefix-cluster / ad-feature run (and contiguous region). */
    static final double MAX_AD_GROUP_SECONDS = 120.0;
    /** Cap for a contiguous explicitly marked (CUE/SCTE/title) break. */
    static final double MAX_EXPLICIT_BREAK_SECONDS = 180.0;
    /** A prefix recurring in at least this many runs is content rotation. */
    private static final int MAX_PREFIX_RUNS = 8;
    /** Auto-detection only applies to programmes at least this long. */
    static final double MIN_PROGRAMME_SECONDS = 600.0;
    /** Cap for an auto-detected discontinuity break. */
    static final double MAX_AUTO_BREAK_SECONDS = 60.0;
    /** A lone auto-detected break is only removed up to this length. */
    static final double MAX_SINGLE_AUTO_BREAK_SECONDS = 35.0;
    /** Neighbouring content run must be at least this long. */
    private static final double MIN_NEIGHBOUR_SECONDS = 180.0;
    /** ...and at least this many times the candidate break. */
    private static final double MIN_NEIGHBOUR_RATIO = 6.0;
    /** An auto-detected break has at most this many segments. */
    private static final int MAX_AUTO_BREAK_SEGMENTS = 15;

    /** Hosts that only serve advertising; a segment from one is an ad. */
    private static final String[] AD_HOSTS = {
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "adservice.google.com", "amazon-adsystem.com", "adsrvr.org",
            "adnxs.com", "rubiconproject.com", "pubmatic.com", "openx.net",
            "smartadserver.com", "criteo.com", "taboola.com", "outbrain.com",
    };

    /** Subdomain labels that mark an ad host when they lead the host. */
    private static final String[] AD_HOST_PREFIXES = {
            "ad.", "ads.", "adserver.", "adservice.", "advert.",
    };

    /**
     * Path components that mark an ad segment. Matched on component
     * boundaries only: the component equals the marker, or starts with
     * the marker followed by {@code -}, {@code _} or {@code .} (long
     * markers also allow a following digit, e.g. {@code preroll1.ts}).
     * {@code gg} is the common pinyin abbreviation for 广告 in Chinese
     * VOD paths.
     */
    private static final String[] AD_PATH_COMPONENTS = {
            "ad", "ads", "adv", "advert", "advertisement", "adserver",
            "ad-server", "preroll", "pre-roll", "midroll", "mid-roll",
            "postroll", "post-roll", "commercial", "commercials", "sponsor",
            "sponsored", "gg", "vast", "vpaid",
    };

    /** Host fragments of the 量子 (lziapi) CDNs that stitch ad breaks. */
    private static final String[] LIANGZI_HOST_MARKERS = {
            "vip.lz", "hd.lz", "v.cdnlz",
    };

    /** EXTINF title keywords; {@code ad} only as a whole word. */
    private static final Pattern AD_TITLE = Pattern.compile(
            "广告|廣告|(?i)(?<![a-z])(ad|ads|advertisement|commercial|preroll|pre-roll|midroll|mid-roll|sponsored)(?![a-z])");

    private HlsAdFilter() {
    }

    private static final class Segment {
        final List<String> tags = new ArrayList<>();
        String uri;
        double duration;
        String host;
        String prefix;
        boolean adMarked;
        boolean explicit;
        boolean discontinuityBefore;
        int index;
    }

    private static final class Run {
        final List<Segment> segments = new ArrayList<>();
        double duration;
        boolean removed;

        Segment first() {
            return segments.get(0);
        }

        boolean explicit() {
            return first().explicit;
        }

        boolean allAdMarked() {
            for (Segment s : segments) if (!s.adMarked) return false;
            return true;
        }

        boolean anyAdMarked() {
            for (Segment s : segments) if (s.adMarked) return true;
            return false;
        }
    }

    /**
     * Returns the filtered playlist, or {@code playlist} unchanged when no
     * run qualifies (the common case).
     */
    static String filter(String playlist, String playlistUrl) {
        if (playlist == null || !playlist.contains("#EXTINF")) return playlist;
        if (playlist.contains("#EXT-X-STREAM-INF")) return playlist; // master
        if (!playlist.contains("#EXT-X-ENDLIST")) return playlist; // live

        String[] lines = playlist.split("\\r?\\n", -1);
        List<String> header = new ArrayList<>();
        List<Segment> segments = new ArrayList<>();
        List<String> trailer = new ArrayList<>();
        Segment pending = new Segment();
        boolean seenSegment = false;
        boolean inTrailer = false;
        boolean inCue = false;
        boolean pendingExplicit = false;
        boolean pendingTitleAd = false;
        boolean pendingDiscontinuity = false;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (inTrailer) {
                trailer.add(line);
                continue;
            }
            if (line.equals("#EXT-X-ENDLIST")) {
                // Tags after the last segment (e.g. a trailing CUE-IN)
                // belong before ENDLIST; keep them instead of dropping.
                trailer.addAll(pending.tags);
                pending = new Segment();
                inTrailer = true;
                trailer.add(line);
                continue;
            }
            if (line.equals("#EXT-X-DISCONTINUITY")) {
                pendingDiscontinuity = true;
                continue;
            }
            if (line.startsWith("#")) {
                if (isCueOutTag(line)) inCue = true;
                else if (isCueInTag(line)) inCue = false;
                else if (isBareScteTag(line)) pendingExplicit = true;
                if (!seenSegment && pending.tags.isEmpty() && isHeaderTag(line)) {
                    header.add(line);
                } else {
                    pending.tags.add(line);
                    if (line.startsWith("#EXTINF")) {
                        pending.duration = parseDuration(line);
                        pendingTitleAd = hasAdTitle(line);
                    }
                }
                continue;
            }
            // Segment URI.
            pending.uri = line;
            String resolved = resolve(playlistUrl, line);
            pending.host = hostOf(resolved);
            pending.prefix = prefixOf(resolved, line);
            pending.adMarked = isAdMarked(pending.host, resolved, line);
            pending.explicit = inCue || pendingExplicit || pendingTitleAd;
            pending.discontinuityBefore = pendingDiscontinuity;
            pending.index = segments.size();
            segments.add(pending);
            seenSegment = true;
            pending = new Segment();
            pendingExplicit = false;
            pendingTitleAd = false;
            pendingDiscontinuity = false;
        }
        if (!seenSegment) return playlist;

        List<Run> runs = buildRuns(segments);
        double total = 0;
        for (Segment s : segments) total += s.duration;
        if (total <= 0) return playlist;

        String mainPrefix = majorityPrefix(segments, total);
        String mainHost = majorityHost(segments, total);
        Map<String, Integer> prefixRunCounts = new HashMap<>();
        for (Run run : runs) prefixRunCounts.merge(run.first().prefix, 1, Integer::sum);
        double mainAvg = mainPrefix == null ? 0 : averageDuration(segments, mainPrefix);

        boolean liangzi = isLiangziHost(hostOf(playlistUrl)) || isLiangziHost(mainHost);
        int autoCandidates = 0;
        for (int i = 0; i < runs.size(); i++) {
            if (isAutoBreakCandidate(runs.get(i), i, runs, total)) autoCandidates++;
        }
        for (int i = 0; i < runs.size(); i++) {
            Run run = runs.get(i);
            run.removed = isAdRun(run, i, runs, mainPrefix, mainHost, mainAvg,
                    prefixRunCounts, liangzi, total, autoCandidates);
        }
        applyRegionCap(runs);
        applyKeyMapAndIvGuards(runs, segments, header);

        double removed = 0;
        int keptSegments = 0;
        for (Run run : runs) {
            if (run.removed) removed += run.duration;
            else keptSegments += run.segments.size();
        }
        // Safety net: never remove half or more of the programme.
        if (removed <= 0 || keptSegments == 0 || removed >= total / 2) return playlist;

        return render(header, runs, segments, trailer);
    }

    private static List<Run> buildRuns(List<Segment> segments) {
        List<Run> runs = new ArrayList<>();
        Run run = null;
        for (Segment segment : segments) {
            Segment prev = run == null ? null : run.segments.get(run.segments.size() - 1);
            boolean split = prev == null
                    || segment.discontinuityBefore
                    || !segment.prefix.equals(prev.prefix)
                    || segment.explicit != prev.explicit
                    || segment.adMarked != prev.adMarked;
            if (split) {
                run = new Run();
                runs.add(run);
            }
            run.segments.add(segment);
            run.duration += segment.duration;
        }
        return runs;
    }

    private static boolean isAdRun(Run run, int index, List<Run> runs, String mainPrefix,
                                   String mainHost, double mainAvg,
                                   Map<String, Integer> prefixRunCounts, boolean liangzi,
                                   double total, int autoCandidates) {
        if (run.duration <= 0) return false;
        if (run.explicit()) return true; // region cap enforces the 180s limit

        boolean head = index == 0;
        boolean tail = index == runs.size() - 1;
        boolean prefixDiff = mainPrefix != null && !run.first().prefix.equals(mainPrefix);
        boolean discontinuitySeparated = run.first().discontinuityBefore
                || (!tail && runs.get(index + 1).first().discontinuityBefore);

        if (run.allAdMarked() && run.duration <= MAX_AD_GROUP_SECONDS
                && (discontinuitySeparated || head || tail || prefixDiff)) {
            return true;
        }
        // 量子 stitched break: same host/prefix as content, so only the
        // host + discontinuity separation + first-segment duration
        // signature identifies it. Never a lone run (whole playlist).
        if (liangzi && runs.size() > 1 && discontinuitySeparated
                && run.duration <= MAX_AD_GROUP_SECONDS
                && isLiangziAdDuration(run.first().duration)) {
            return true;
        }
        // Auto-detected stitched break: short discontinuity-separated
        // run amid much longer content, any host/prefix/durations.
        if (isAutoBreakCandidate(run, index, runs, total)
                && (run.duration <= MAX_SINGLE_AUTO_BREAK_SECONDS || autoCandidates >= 2)) {
            return true;
        }
        if (!prefixDiff || run.duration > MAX_AD_GROUP_SECONDS) return false;
        // A prefix that keeps coming back is CDN rotation, not an ad break.
        if (prefixRunCounts.getOrDefault(run.first().prefix, 0) >= MAX_PREFIX_RUNS) return false;
        boolean foreignHost = run.first().host != null && mainHost != null
                && !run.first().host.equals(mainHost);
        return foreignHost || run.anyAdMarked() || head || tail
                || durationDistributionDiffers(run, mainAvg);
    }

    private static boolean isLiangziHost(String host) {
        if (host == null) return false;
        for (String marker : LIANGZI_HOST_MARKERS) if (host.contains(marker)) return true;
        return false;
    }

    /** First-segment durations of 量子 ad breaks: 6.433333, 6.666667, 15.x. */
    private static boolean isLiangziAdDuration(double duration) {
        return Math.abs(duration - 6.433333) <= 0.01
                || Math.abs(duration - 6.666667) <= 0.01
                || (duration >= 15.0 && duration < 16.0);
    }

    /**
     * A short run discontinuity-separated on every side it has, with
     * much longer neighbouring content, inside a long programme: the
     * shape of a stitched ad break regardless of host or durations.
     * Head/tail breaks have only one neighbour, which must be longer
     * still (a short head chunk is also how some content starts).
     */
    private static boolean isAutoBreakCandidate(Run run, int index, List<Run> runs, double total) {
        if (runs.size() < 2 || total < MIN_PROGRAMME_SECONDS) return false;
        if (run.duration <= 0 || run.duration > MAX_AUTO_BREAK_SECONDS) return false;
        if (run.duration > total * 0.08) return false;
        if (run.segments.size() > MAX_AUTO_BREAK_SEGMENTS) return false;
        boolean head = index == 0;
        boolean tail = index == runs.size() - 1;
        boolean discontinuityBefore = run.first().discontinuityBefore;
        boolean discontinuityAfter = !tail && runs.get(index + 1).first().discontinuityBefore;
        if (!head && !discontinuityBefore) return false;
        if (!tail && !discontinuityAfter) return false;
        double neighbourFloor = Math.max(MIN_NEIGHBOUR_SECONDS, run.duration * MIN_NEIGHBOUR_RATIO);
        if (head || tail) neighbourFloor = Math.max(neighbourFloor, run.duration * 10);
        if (!head && runs.get(index - 1).duration < neighbourFloor) return false;
        if (!tail && runs.get(index + 1).duration < neighbourFloor) return false;
        return true;
    }

    /**
     * Uniform segments whose length is clearly unlike the main content
     * (e.g.整齐 2s ad segments against 8s content segments). Needs at
     * least two segments: a single segment is trivially "uniform".
     */
    private static boolean durationDistributionDiffers(Run run, double mainAvg) {
        if (run.segments.size() < 2 || mainAvg <= 0) return false;
        double min = Double.MAX_VALUE;
        double max = 0;
        for (Segment s : run.segments) {
            min = Math.min(min, s.duration);
            max = Math.max(max, s.duration);
        }
        double avg = run.duration / run.segments.size();
        boolean uniform = max - min <= Math.max(1.0, avg * 0.1);
        return uniform && (avg <= mainAvg * 0.7 || avg >= mainAvg * 1.8);
    }

    /** A contiguous removed region over its cap is kept whole. */
    private static void applyRegionCap(List<Run> runs) {
        int i = 0;
        while (i < runs.size()) {
            if (!runs.get(i).removed) {
                i++;
                continue;
            }
            int j = i;
            double duration = 0;
            boolean explicit = false;
            while (j < runs.size() && runs.get(j).removed) {
                duration += runs.get(j).duration;
                explicit |= runs.get(j).explicit();
                j++;
            }
            double cap = explicit ? MAX_EXPLICIT_BREAK_SECONDS : MAX_AD_GROUP_SECONDS;
            if (duration > cap) {
                for (int k = i; k < j; k++) runs.get(k).removed = false;
            }
            i = j;
        }
    }

    /**
     * KEY/MAP ambiguity and implicit-IV guards. A removed run is kept
     * when the next kept segment has no KEY/MAP of its own and earlier
     * kept state differs from the run's (which one the content needs is
     * unknowable); when no earlier kept state exists the run's KEY/MAP
     * is inherited instead (see {@link #render}). Mid-playlist removal
     * in an implicit-IV encrypted playlist would shift IVs, so only
     * head/tail runs may go there.
     */
    private static void applyKeyMapAndIvGuards(List<Run> runs, List<Segment> segments,
                                               List<String> header) {
        boolean implicitIv = hasImplicitIvKey(segments);
        boolean sequenceParseable = mediaSequence(header) != null || !hasMediaSequence(header);
        String keptKey = null;
        String keptMap = null;
        boolean keptBefore = false;
        for (int i = 0; i < runs.size(); i++) {
            Run run = runs.get(i);
            if (run.removed) {
                Segment nextKept = nextKeptSegment(runs, i);
                if (nextKept != null) {
                    String runKey = lastTag(run, "#EXT-X-KEY");
                    String runMap = lastTag(run, "#EXT-X-MAP");
                    boolean ambiguousKey = runKey != null && tagOf(nextKept, "#EXT-X-KEY") == null
                            && keptKey != null && !keptKey.equals(runKey);
                    boolean ambiguousMap = runMap != null && tagOf(nextKept, "#EXT-X-MAP") == null
                            && keptMap != null && !keptMap.equals(runMap);
                    boolean ivShift = implicitIv && keptBefore;
                    boolean headIvUnfixable = implicitIv && !keptBefore && !sequenceParseable;
                    if (ambiguousKey || ambiguousMap || ivShift || headIvUnfixable) {
                        run.removed = false;
                    }
                }
            }
            if (!run.removed) {
                keptBefore = true;
                String key = lastTag(run, "#EXT-X-KEY");
                if (key != null) keptKey = key;
                String map = lastTag(run, "#EXT-X-MAP");
                if (map != null) keptMap = map;
            }
        }
    }

    private static String render(List<String> header, List<Run> runs,
                                 List<Segment> segments, List<String> trailer) {
        // KEY/MAP inheritance: last removed run before a kept segment
        // that has none of its own and no earlier kept state. The guard
        // pass already kept ambiguous runs, so what remains here is the
        // "declared once, on a removed segment" case.
        Map<Integer, List<String>> inherited = new HashMap<>();
        String keptKey = null;
        String keptMap = null;
        String pendingKey = null;
        String pendingMap = null;
        for (int i = 0; i < runs.size(); i++) {
            Run run = runs.get(i);
            if (run.removed) {
                String key = lastTag(run, "#EXT-X-KEY");
                if (key != null && keptKey == null) pendingKey = key;
                String map = lastTag(run, "#EXT-X-MAP");
                if (map != null && keptMap == null) pendingMap = map;
                continue;
            }
            Segment first = run.first();
            List<String> tags = new ArrayList<>();
            if (pendingKey != null && tagOf(first, "#EXT-X-KEY") == null) tags.add(pendingKey);
            if (pendingMap != null && tagOf(first, "#EXT-X-MAP") == null) tags.add(pendingMap);
            if (!tags.isEmpty()) inherited.put(first.index, tags);
            pendingKey = null;
            pendingMap = null;
            String key = lastTag(run, "#EXT-X-KEY");
            if (key != null) keptKey = key;
            String map = lastTag(run, "#EXT-X-MAP");
            if (map != null) keptMap = map;
        }

        int headRemoved = 0;
        for (Run run : runs) {
            if (!run.removed) break;
            headRemoved += run.segments.size();
        }
        boolean bumpSequence = headRemoved > 0 && hasImplicitIvKey(segments);

        StringBuilder out = new StringBuilder();
        boolean sequenceWritten = false;
        for (String line : header) {
            if (bumpSequence && line.startsWith("#EXT-X-MEDIA-SEQUENCE")) {
                Long sequence = mediaSequence(header);
                out.append("#EXT-X-MEDIA-SEQUENCE:")
                        .append((sequence == null ? 0 : sequence) + headRemoved).append('\n');
                sequenceWritten = true;
            } else {
                out.append(line).append('\n');
                if (bumpSequence && !sequenceWritten && line.startsWith("#EXTM3U")) {
                    out.append("#EXT-X-MEDIA-SEQUENCE:").append(headRemoved).append('\n');
                    sequenceWritten = true;
                }
            }
        }
        if (bumpSequence && !sequenceWritten) {
            out.append("#EXT-X-MEDIA-SEQUENCE:").append(headRemoved).append('\n');
        }

        Segment previousKept = null;
        for (Run run : runs) {
            if (run.removed) continue;
            for (Segment segment : run.segments) {
                boolean gap = previousKept != null && previousKept.index != segment.index - 1;
                if (previousKept != null && (segment.discontinuityBefore || gap)) {
                    out.append("#EXT-X-DISCONTINUITY\n");
                }
                List<String> tags = inherited.get(segment.index);
                if (tags != null) for (String tag : tags) out.append(tag).append('\n');
                for (String tag : segment.tags) {
                    // An orphan CUE-IN whose break was just removed.
                    if (gap && isCueInTag(tag)) continue;
                    out.append(tag).append('\n');
                }
                out.append(segment.uri).append('\n');
                previousKept = segment;
            }
        }
        for (String line : trailer) out.append(line).append('\n');
        return out.toString();
    }

    private static Segment nextKeptSegment(List<Run> runs, int fromRun) {
        for (int i = fromRun + 1; i < runs.size(); i++) {
            if (!runs.get(i).removed) return runs.get(i).first();
        }
        return null;
    }

    private static String lastTag(Run run, String prefix) {
        String found = null;
        for (Segment s : run.segments) {
            String tag = tagOf(s, prefix);
            if (tag != null) found = tag;
        }
        return found;
    }

    private static String tagOf(Segment segment, String prefix) {
        String found = null;
        for (String tag : segment.tags) if (tag.startsWith(prefix)) found = tag;
        return found;
    }

    private static boolean hasImplicitIvKey(List<Segment> segments) {
        for (Segment s : segments) {
            for (String tag : s.tags) {
                if (!tag.startsWith("#EXT-X-KEY")) continue;
                String upper = tag.toUpperCase(Locale.ROOT);
                if (upper.contains("METHOD=NONE")) continue;
                if (!upper.contains("IV=")) return true;
            }
        }
        return false;
    }

    private static boolean hasMediaSequence(List<String> header) {
        for (String line : header) if (line.startsWith("#EXT-X-MEDIA-SEQUENCE")) return true;
        return false;
    }

    private static Long mediaSequence(List<String> header) {
        for (String line : header) {
            if (!line.startsWith("#EXT-X-MEDIA-SEQUENCE")) continue;
            int colon = line.indexOf(':');
            if (colon < 0) return null;
            try {
                return Long.parseLong(line.substring(colon + 1).trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static boolean isCueOutTag(String line) {
        String upper = line.toUpperCase(Locale.ROOT);
        return upper.startsWith("#EXT-X-CUE-OUT")
                || upper.startsWith("#EXT-X-SCTE35-OUT")
                || (upper.startsWith("#EXT-X-DATERANGE") && upper.contains("SCTE35-OUT"))
                || (upper.startsWith("#EXT-OATCLS-SCTE35") && upper.contains("OUT"));
    }

    private static boolean isCueInTag(String line) {
        String upper = line.toUpperCase(Locale.ROOT);
        return upper.startsWith("#EXT-X-CUE-IN")
                || upper.startsWith("#EXT-X-SCTE35-IN")
                || (upper.startsWith("#EXT-X-DATERANGE") && upper.contains("SCTE35-IN"))
                || (upper.startsWith("#EXT-OATCLS-SCTE35") && upper.contains("IN"));
    }

    /** A bare SCTE-35 tag marks only the following segment. */
    private static boolean isBareScteTag(String line) {
        String upper = line.toUpperCase(Locale.ROOT);
        return upper.startsWith("#EXT-X-SCTE35:") || upper.equals("#EXT-X-SCTE35")
                || (upper.startsWith("#EXT-OATCLS-SCTE35") && !upper.contains("OUT")
                && !upper.contains("IN"));
    }

    private static boolean hasAdTitle(String extinf) {
        int comma = extinf.indexOf(',');
        if (comma < 0 || comma == extinf.length() - 1) return false;
        return AD_TITLE.matcher(extinf.substring(comma + 1).trim()).find();
    }

    private static boolean isHeaderTag(String line) {
        return line.startsWith("#EXTM3U")
                || line.startsWith("#EXT-X-VERSION")
                || line.startsWith("#EXT-X-TARGETDURATION")
                || line.startsWith("#EXT-X-MEDIA-SEQUENCE")
                || line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE")
                || line.startsWith("#EXT-X-PLAYLIST-TYPE")
                || line.startsWith("#EXT-X-INDEPENDENT-SEGMENTS")
                || line.startsWith("#EXT-X-DEFINE")
                || line.startsWith("#EXT-X-START");
    }

    private static double parseDuration(String extinf) {
        int colon = extinf.indexOf(':');
        int comma = extinf.indexOf(',', colon);
        try {
            return Double.parseDouble(extinf.substring(colon + 1, comma < 0 ? extinf.length() : comma).trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static boolean isAdMarked(String host, String resolved, String uri) {
        if (host != null) {
            for (String adHost : AD_HOSTS) {
                if (host.equals(adHost) || host.endsWith("." + adHost)) return true;
            }
            for (String prefix : AD_HOST_PREFIXES) {
                if (host.startsWith(prefix)) return true;
            }
        }
        String path = pathOf(resolved);
        if (path == null) path = uri.split("[?#]", 2)[0];
        for (String component : path.toLowerCase(Locale.ROOT).split("/")) {
            if (component.isEmpty()) continue;
            for (String marker : AD_PATH_COMPONENTS) {
                if (component.equals(marker)) return true;
                if (component.startsWith(marker) && component.length() > marker.length()) {
                    char next = component.charAt(marker.length());
                    if (next == '-' || next == '_' || next == '.') return true;
                    if (marker.length() >= 6 && Character.isDigit(next)) return true;
                }
            }
        }
        return false;
    }

    /** Duration-weighted majority prefix; null when there is none. */
    private static String majorityPrefix(List<Segment> segments, double total) {
        Map<String, Double> weights = new HashMap<>();
        for (Segment s : segments) weights.merge(s.prefix, s.duration, Double::sum);
        return majority(weights, total);
    }

    private static String majorityHost(List<Segment> segments, double total) {
        Map<String, Double> weights = new HashMap<>();
        double hosted = 0;
        for (Segment s : segments) {
            if (s.host == null) continue;
            weights.merge(s.host, s.duration, Double::sum);
            hosted += s.duration;
        }
        return hosted > 0 ? majority(weights, hosted) : null;
    }

    private static String majority(Map<String, Double> weights, double total) {
        String best = null;
        double bestWeight = 0;
        for (Map.Entry<String, Double> entry : weights.entrySet()) {
            if (entry.getValue() > bestWeight) {
                best = entry.getKey();
                bestWeight = entry.getValue();
            }
        }
        return bestWeight * 2 > total ? best : null;
    }

    private static double averageDuration(List<Segment> segments, String prefix) {
        double duration = 0;
        int count = 0;
        for (Segment s : segments) {
            if (s.prefix.equals(prefix)) {
                duration += s.duration;
                count++;
            }
        }
        return count == 0 ? 0 : duration / count;
    }

    private static String resolve(String base, String uri) {
        try {
            return URI.create(base).resolve(uri).toString();
        } catch (RuntimeException e) {
            return uri;
        }
    }

    private static String hostOf(String url) {
        if (url == null) return null;
        try {
            String host = URI.create(url).getHost();
            return host == null ? null : host.toLowerCase(Locale.ROOT);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String pathOf(String url) {
        if (url == null) return null;
        try {
            return URI.create(url).getPath();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Scheme + host + directory of the segment URL. */
    private static String prefixOf(String resolved, String uri) {
        try {
            URI parsed = URI.create(resolved);
            String path = parsed.getPath();
            if (path != null && parsed.getHost() != null) {
                int slash = path.lastIndexOf('/');
                String dir = slash < 0 ? "/" : path.substring(0, slash + 1);
                StringBuilder prefix = new StringBuilder();
                if (parsed.getScheme() != null) prefix.append(parsed.getScheme().toLowerCase(Locale.ROOT)).append("://");
                prefix.append(parsed.getHost().toLowerCase(Locale.ROOT));
                if (parsed.getPort() >= 0) prefix.append(':').append(parsed.getPort());
                return prefix.append(dir).toString();
            }
        } catch (RuntimeException ignored) {
            // Fall through to the raw URI directory.
        }
        String path = uri.split("[?#]", 2)[0];
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash + 1);
    }
}
