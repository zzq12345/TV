package com.fongmi.android.tv.player.nativeplayer;

import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;

import com.fongmi.android.tv.player.media.PlaySpec;
import com.github.catvod.utils.Prefers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import java.util.Locale;

/**
 * Codec-first native route: unknown live channels start on Exo
 * (public library) immediately -- no native probe, so ordinary
 * H.264/HEVC TS/m3u8/mpd channels show a picture fast. Only when
 * the demuxer identifies AVS2/AVS3 does playback switch to the
 * system player (firmware private decode); the channel is then
 * learned (URL hash only) so the next zap goes native directly.
 * rtp/udp/rtsp cannot be demuxed by Exo to identify the codec, so
 * those keep native-first. HLS/DASH/DRM/VOD/external-subtitle paths
 * are untouched. MStar AVS2 never opens MediaCodec (the HAL
 * crashes mediaserver); that guard already lives in AvsHardware.
 *
 * DIYP-style direct entry (no demux, no probe): a channel already
 * proved native, a link that itself names AVS2/AVS3 (whitelist),
 * and raw multicast -- rtp/udp/rtsp, plus the rtp2http/udpxy
 * unicast form whose original group is restored -- go straight to
 * the system player. Unknown ordinary m3u8 still starts on Exo
 * (codec-first); only the whitelist/learned HLS form may go
 * native, never DASH/MPD/FLV/DRM. Learning is keyed by the exact
 * URL hash and by a stream fingerprint (volatile token parameters
 * stripped, rtp2http collapsed to its group), so a re-issued link
 * or a re-added playlist keeps its route. A pictured public
 * engine (Exo/mpv) outranks the whitelist guess.
 *
 * Global native mode (DIYP-style, user switch, default off):
 * every direct-eligible live channel goes straight to the system
 * player on zap -- no demux, no codec identification, and the
 * learned verified/demoted tables do not divert it. The hard
 * gates stay: DASH/MPD/DRM/SABR/VOD/external-subtitle and
 * FLV/progressive containers never enter, and the failure
 * cooldown still blocks re-entry after repeated native failures
 * (mediaserver-death protection). A channel that entered only
 * because of this mode writes no route learning, so switching
 * the mode off restores codec-first exactly as it was.
 */
public final class NativeLiveRoute {

    private NativeLiveRoute() {
    }

    public static boolean eligible(PlaySpec spec) {
        return eligible(spec, false);
    }

    /**
     * Direct-entry eligibility: as {@link #eligible} but the HLS
     * form is allowed -- a whitelisted/learned AVS2/AVS3 m3u8 goes
     * to the system player's own HLS extractor. Identified-switch
     * eligibility stays HLS-free (codec-first定案: an AVS track
     * found inside ordinary HLS segments stays on Exo), and
     * DASH/MPD/FLV/progressive containers are blocked in both.
     */
    public static boolean eligibleForDirect(PlaySpec spec) {
        return eligible(spec, true);
    }

    private static boolean eligible(PlaySpec spec, boolean allowHls) {
        if (spec == null || !spec.isLive()) return false;
        if (spec.getDrm() != null || spec.getSabr() != null) return false;
        if (spec.getSubs() != null && !spec.getSubs().isEmpty()) return false;
        String url = spec.getUrl();
        if (TextUtils.isEmpty(url)) return false;
        String format = spec.getFormat() == null ? "" : spec.getFormat().toLowerCase(Locale.ROOT);
        // PlaySpec normalises HLS to application/x-mpegURL, which
        // contains none of dash/hls/mpd/m3u8: without the mpegurl
        // check an extension-less HLS channel stayed eligible and,
        // once an AVS2 track was identified in its segments, was
        // switched to (and learned for) the system player instead of
        // staying on the Exo HLS path.
        if (format.contains("dash") || format.contains("mpd") || format.contains("flv")
                || format.contains("mp4") || format.contains("matroska")
                || format.contains("webm") || format.contains("quicktime")) return false;
        if (!allowHls && (format.contains("hls") || format.contains("m3u8")
                || format.contains("mpegurl"))) return false;
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("rtp") || scheme.equals("udp") || scheme.equals("rtsp")) return true;
        if (!scheme.equals("http") && !scheme.equals("https")) return false;
        // rtp2http/udpxy unicast of a multicast group: raw TS in
        // unicast clothing, eligible in both gates.
        if (originalMulticast(url) != null) return true;
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (path.endsWith(".mpd") || path.endsWith(".flv") || path.endsWith(".mp4")
                || path.endsWith(".mkv") || path.endsWith(".webm") || path.endsWith(".mov")
                || path.endsWith(".avi") || path.endsWith(".m4v") || path.endsWith(".3gp")
                || path.endsWith(".mp3") || path.endsWith(".aac") || path.endsWith(".ogg")
                || path.endsWith(".wav") || path.endsWith(".m4a") || path.endsWith(".m4s")) return false;
        if (!allowHls && (path.endsWith(".m3u8") || path.endsWith(".m3u"))) return false;
        if (uri.isHierarchical()) {
            // Extension-less gateways that declare their type in the
            // query (format=hls / manifest_type=dash / format=flv)
            // are not raw TS either.
            for (String parameter : new String[]{"manifest_type", "format"}) {
                String marker = uri.getQueryParameter(parameter);
                if (marker == null) continue;
                switch (marker.trim().toLowerCase(Locale.ROOT)) {
                    case "dash", "mpd", "flv" -> {
                        return false;
                    }
                    case "hls", "m3u8" -> {
                        if (!allowHls) return false;
                    }
                    default -> {
                        // not a format marker; keep looking
                    }
                }
            }
        }
        // .ts, extensionless IPTV endpoints and gateway scripts
        // (.php/.asp/... serving raw TS): unknown codec still
        // starts on Exo; eligibility only lets an identified
        // AVS2/AVS3 track switch and a learned/whitelisted
        // channel go direct. The old extensionless-only rule
        // stranded AVS2 behind dotted gateway paths on Exo black.
        return true;
    }

    /**
     * AVS2/AVS3 whitelist: the link itself names the codec -- a
     * bounded avs2/avs3 path token ({@code /avs2/},
     * {@code cctv4k-avs2.ts}, {@code live_avs3.m3u8}) or an
     * explicit codec parameter ({@code ?codec=avs2},
     * {@code ?vcodec=video/avs3}, {@code ?avs2=1}). Identification
     * that costs no network: no probe fetch (a probe can spend a
     * single-use token), no manifest, no decoder init.
     * Deliberately narrow: a hostname containing "avs2", a random
     * id that merely contains the letters ({@code xavs2y}) and a
     * token parameter's value never whitelist a channel. Returns
     * "avs2"/"avs3" or null. Pure, for tests.
     */
    public static String whitelistKind(String url) {
        if (url == null) return null;
        String lower = url.toLowerCase(Locale.ROOT);
        int fragment = lower.indexOf('#');
        if (fragment >= 0) lower = lower.substring(0, fragment);
        java.util.regex.Matcher param = java.util.regex.Pattern.compile(
                "[?&](?:codec|vcodec|video_codec|videocodec|format)=(?:video%2f|video/)?(c?avs[23])(?![a-z0-9])")
                .matcher(lower);
        if (param.find()) return param.group(1).endsWith("3") ? "avs3" : "avs2";
        if (java.util.regex.Pattern.compile("[?&]avs3(?:=|&|$)").matcher(lower).find()) return "avs3";
        if (java.util.regex.Pattern.compile("[?&]avs2(?:=|&|$)").matcher(lower).find()) return "avs2";
        // Path only: the authority (host) naming avs2 says nothing
        // about the stream.
        String path = lower;
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        path = path.replaceFirst("^[a-z][a-z0-9+.-]*://[^/]*", "");
        if (java.util.regex.Pattern.compile("(^|[^a-z0-9])c?avs3([^a-z0-9]|$)").matcher(path).find()) return "avs3";
        if (java.util.regex.Pattern.compile("(^|[^a-z0-9])c?avs2([^a-z0-9]|$)").matcher(path).find()) return "avs2";
        return null;
    }

    /**
     * The original multicast behind an rtp2http/udpxy-style
     * unicast link ({@code http://host:5140/rtp/239.77.1.16:5146}),
     * or null. The firmware player pictures the raw group on
     * TCL/MStar while the http unicast form can come up
     * audio-only, so the native route restores the group and
     * keeps the unicast as its second attempt. Pure, for tests.
     */
    public static String originalMulticast(String url) {
        if (url == null) return null;
        String lower = url.toLowerCase(Locale.ROOT);
        String scheme = lower.contains("://") ? lower.substring(0, lower.indexOf("://")) : "";
        if (!scheme.equals("http") && !scheme.equals("https")) return null;
        String rest = url.substring(url.indexOf("://") + 3);
        int cut = rest.length();
        int query = rest.indexOf('?');
        if (query >= 0) cut = Math.min(cut, query);
        int fragment = rest.indexOf('#');
        if (fragment >= 0) cut = Math.min(cut, fragment);
        String[] segments = rest.substring(0, cut).split("/");
        // host[:port], then "rtp"/"udp", then "<multicast-ip>:<port>"
        java.util.List<String> parts = new java.util.ArrayList<>();
        for (String segment : segments) if (!segment.isEmpty()) parts.add(segment);
        if (parts.size() < 3) return null;
        String proto = parts.get(1).toLowerCase(Locale.ROOT);
        if (!proto.equals("rtp") && !proto.equals("udp")) return null;
        String target = parts.get(2);
        int colon = target.lastIndexOf(':');
        if (colon <= 0) return null;
        String ip = target.substring(0, colon);
        int port;
        try {
            port = Integer.parseInt(target.substring(colon + 1));
        } catch (NumberFormatException e) {
            return null;
        }
        if (port < 1 || port > 65535) return null;
        String[] octets = ip.split("\\.");
        if (octets.length != 4) return null;
        for (int i = 0; i < 4; i++) {
            int value;
            try {
                value = Integer.parseInt(octets[i]);
            } catch (NumberFormatException e) {
                return null;
            }
            if (value < 0 || value > 255 || (i == 0 && (value < 224 || value > 239))) return null;
        }
        return proto + "://" + ip + ":" + port;
    }

    /**
     * Learned-table fingerprint: the stream's identity without
     * the playlist. Exact-URL learning dies when a token is
     * re-issued, a playlist is re-added, or the same source is
     * listed in its rtp2http and raw-group forms; the route is
     * remembered by the stream itself. Canonical form: an
     * rtp2http/udpxy unicast collapses to its original multicast
     * group, userinfo and default ports go, volatile query
     * parameters (tokens, signatures, expiries, session ids) are
     * stripped, and what remains is SHA-256 hashed -- the stored
     * table never carries a raw URL or token. Single-letter and
     * short parameters that gateways also use as channel
     * selectors (t/e/st/id) are deliberately kept. Null for a
     * link with no scheme to canonicalise. Pure, for tests.
     */
    public static String fingerprint(String url) {
        if (url == null || !url.contains("://")) return null;
        String derived = originalMulticast(url);
        String canonical;
        if (derived != null) {
            canonical = derived;
        } else {
            String scheme = url.substring(0, url.indexOf("://")).toLowerCase(Locale.ROOT);
            if (scheme.isEmpty()) return null;
            String rest = url.substring(url.indexOf("://") + 3);
            int fragment = rest.indexOf('#');
            if (fragment >= 0) rest = rest.substring(0, fragment);
            int slash = rest.indexOf('/');
            int question = rest.indexOf('?');
            int authorityEnd = slash >= 0 ? slash : (question >= 0 ? question : rest.length());
            String authority = rest.substring(0, authorityEnd);
            int at = authority.lastIndexOf('@');
            if (at >= 0) authority = authority.substring(at + 1);
            authority = authority.toLowerCase(Locale.ROOT);
            if (scheme.equals("http") && authority.endsWith(":80")) authority = authority.substring(0, authority.length() - 3);
            if (scheme.equals("https") && authority.endsWith(":443")) authority = authority.substring(0, authority.length() - 4);
            String pathAndQuery = rest.substring(authorityEnd);
            String path = pathAndQuery;
            String query = "";
            int q = pathAndQuery.indexOf('?');
            if (q >= 0) {
                path = pathAndQuery.substring(0, q);
                query = pathAndQuery.substring(q + 1);
            }
            while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            // Root path canonicalises to empty so the raw group
            // (rtp://239.x:port) and its rtp2http twin, whose
            // derived form has no path, fingerprint identically.
            if (path.equals("/")) path = "";
            java.util.Set<String> volatileKeys = java.util.Set.of(
                    "token", "play_token", "access_token", "auth", "authkey", "key", "sign", "signature",
                    "expires", "expire", "exp", "timestamp", "time", "session", "sessionid", "sid",
                    "hdnea", "hmac", "nonce", "random", "rand", "uid", "username", "account",
                    "password", "passwd", "secret");
            java.util.List<String> kept = new java.util.ArrayList<>();
            for (String pair : query.split("&")) {
                if (pair.isEmpty()) continue;
                String key = pair.contains("=") ? pair.substring(0, pair.indexOf('=')) : pair;
                if (!volatileKeys.contains(key.toLowerCase(Locale.ROOT))) kept.add(pair);
            }
            java.util.Collections.sort(kept);
            canonical = scheme + "://" + authority + path
                    + (kept.isEmpty() ? "" : "?" + String.join("&", kept));
        }
        return "fp:" + hash(canonical);
    }

    /** Table keys for a URL: exact hash first, fingerprint second. */
    private static java.util.List<String> keysFor(String url) {
        java.util.List<String> keys = new java.util.ArrayList<>();
        keys.add(hash(url));
        String fp = fingerprint(url);
        if (fp != null && !keys.contains(fp)) keys.add(fp);
        return keys;
    }

    private static boolean keyMatches(String entryKey, java.util.List<String> keys) {
        return keys.contains(entryKey);
    }

    /**
     * MediaTek/MStar TV SoC whose firmware decode line is the
     * MStar one under MTK naming (MT9653 = Pentonic 700,
     * Thunderbird Peng7 2025: Build.HARDWARE=mt9653,
     * ro.board.platform=mt5879, components c2.mtk.* / OMX.MTK.*,
     * and often no AVS2 MediaCodec component registered for
     * third-party apps at all). Decoder-name checks alone miss
     * it, so the native route also keys off the SoC fields.
     */
    public static boolean isMtkMStarSoc() {
        return isMtkMStarSoc(Build.HARDWARE, Build.DEVICE, Build.BOARD, Build.PRODUCT);
    }

    /** Pure form for tests; any field may be null. */
    public static boolean isMtkMStarSoc(String hardware, String device, String board, String product) {
        for (String field : new String[]{hardware, device, board, product}) {
            if (field == null) continue;
            String lower = field.toLowerCase(Locale.ROOT);
            for (String soc : new String[]{"mt9653", "mt9652", "mt9679", "mt5895",
                    "mt5879", "mt5876", "mt9618"}) {
                if (lower.contains(soc)) return true;
            }
        }
        return false;
    }

    /** True only for an identified AVS2/AVS3 video format. */
    public static boolean isAvs2Or3(String label, String mimeType, String codecs) {
        String name = label == null ? "" : label.trim().toUpperCase(Locale.ROOT);
        if (name.startsWith("AVS2") || name.startsWith("AVS3")) return true;
        String mime = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        if (mime.contains("avs2") || mime.contains("avs3")) return true;
        String codec = codecs == null ? "" : codecs.toLowerCase(Locale.ROOT);
        return codec.contains("avs2") || codec.contains("avs3");
    }

    // Failure-round cap + cooldown for every native entry (see
    // NativeRouteGate): the demotion below never covered the
    // rtp/udp/rtsp gate, so a failing system player was re-entered
    // on every refresh/zap, mediaserver deaths included.
    private static final NativeRouteGate NATIVE_GATE = new NativeRouteGate();

    private static String gateKey(String url) {
        String fp = fingerprint(url);
        return fp != null ? fp : hash(url);
    }

    private static boolean nativeGateAllows(PlaySpec spec) {
        return spec == null || TextUtils.isEmpty(spec.getUrl())
                || NATIVE_GATE.allows(gateKey(spec.getUrl()), System.currentTimeMillis());
    }

    /** Cooldown gate alone, for the identified-AVS switch. */
    public static boolean cooldownAllows(PlaySpec spec) {
        return nativeGateAllows(spec);
    }

    /**
     * Straight to the system player, no demux and no probe: raw
     * multicast (rtp/udp/rtsp and the rtp2http unicast form), a
     * channel already proved native, or a whitelisted link. A
     * pictured public engine (Exo/mpv) outranks the whitelist
     * guess and the multicast default alike -- what pictured is
     * stronger evidence than what the link names. Repeated
     * native failures demote direct entry (the identified switch
     * still applies once per tune) and the cooldown blocks it
     * outright. Unknown ordinary m3u8/TS never enters here.
     */
    public static boolean directNative(PlaySpec spec) {
        if (!eligibleForDirect(spec)) return false;
        if (isDemoted(spec.getUrl(), ENGINE_NATIVE)) return false;
        if (!nativeGateAllows(spec)) return false;
        String verified = verifiedEngine(spec);
        if (ENGINE_EXO.equals(verified) || ENGINE_MPV.equals(verified)) return false;
        if (ENGINE_NATIVE.equals(verified)) return true;
        if (learnedLegacy(spec)) return true;
        if (whitelistKind(spec.getUrl()) != null) return true;
        String scheme = Uri.parse(spec.getUrl()).getScheme();
        scheme = scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
        if (scheme.equals("rtp") || scheme.equals("udp") || scheme.equals("rtsp")) return true;
        return originalMulticast(spec.getUrl()) != null;
    }

    /**
     * Global native mode entry: any direct-eligible live channel
     * goes to the system player first, whatever the learned
     * tables say -- a channel verified on Exo or demoted after
     * native failures still tries native, because the fixed
     * route is the point of the mode. Only the hard eligibility
     * gate ({@link #eligibleForDirect}: no DASH/MPD/DRM/SABR/
     * VOD/external subtitles, no FLV/progressive containers) and
     * the failure cooldown still apply. The caller owns the
     * switch itself and the mpv-engine exclusion.
     */
    public static boolean globalNative(PlaySpec spec) {
        if (!eligibleForDirect(spec)) return false;
        return nativeGateAllows(spec);
    }

    /** rtp/udp/rtsp: Exo cannot identify the codec, native first. */
    public static boolean nativeFirstWithoutProbe(PlaySpec spec) {
        if (!eligible(spec)) return false;
        // Cooling down after repeated native failures: no native
        // entry this tune -- Exo / next line / error path decides.
        if (!nativeGateAllows(spec)) return false;
        String scheme = Uri.parse(spec.getUrl()).getScheme();
        scheme = scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
        return scheme.equals("rtp") || scheme.equals("udp") || scheme.equals("rtsp");
    }

    private static final String LEARNED_KEY = "native_avs23_channels";
    private static final int LEARNED_CAP = 512;

    // In-memory copy of the three learning tables. Every zap used
    // to re-read and re-split up to 512 lines per table on the main
    // thread (isLearnedAvs alone scanned all three, skipDemotedLines
    // once per line), and learnAvs rebuilt two tables synchronously
    // before the native switch could even start -- pure delay on
    // the AVS2 first-identification path. This class is the only
    // writer of these keys, so the cache is updated on every write
    // and never needs invalidation; Prefers.apply() already made
    // the in-memory SharedPreferences value visible immediately.
    private static final java.util.Map<String, String> TABLE_CACHE = new java.util.HashMap<>();

    private static synchronized String table(String key) {
        String cached = TABLE_CACHE.get(key);
        if (cached != null) return cached;
        // A stored null (or a prefs read that failed open) must
        // never reach the .split() callers as an NPE on zap.
        String value = Prefers.getString(key);
        if (value == null) value = "";
        TABLE_CACHE.put(key, value);
        return value;
    }

    private static synchronized void putTable(String key, String value) {
        if (value == null) value = "";
        TABLE_CACHE.put(key, value);
        Prefers.put(key, value);
    }

    // Verified-route table (v1): newest first, one line per URL
    // hash as hash|form|engine|rendered, e.g.
    // ab12..|http-ts|native|1 or ..|http-hls|exo|1. Only the URL
    // hash is stored, never the URL itself (tokens stay out). The
    // legacy AVS set above is still written/read for compatibility
    // with already-learned channels; a v1 entry for the same hash
    // wins over it, so a channel whose stream changed (stale AVS
    // learning, native now fails and Exo renders a non-AVS track)
    // stops paying the native-first failure on every zap, and vice
    // versa when AVS2/AVS3 is identified again.
    private static final String ROUTE_KEY = "live_route_verified_v1";
    public static final String ENGINE_NATIVE = "native";
    public static final String ENGINE_EXO = "exo";
    public static final String ENGINE_MPV = "mpv";

    /** Line form for the route table; mpd/drm are never learned. */
    public static String formOf(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return "unknown";
        Uri uri = Uri.parse(spec.getUrl());
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("rtp") || scheme.equals("udp") || scheme.equals("rtsp")) return scheme;
        String format = spec.getFormat() == null ? "" : spec.getFormat().toLowerCase(Locale.ROOT);
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (format.contains("mpegurl") || format.contains("hls") || format.contains("m3u8")
                || path.endsWith(".m3u8") || path.endsWith(".m3u")) return "http-hls";
        if (format.contains("dash") || format.contains("mpd") || path.endsWith(".mpd")) return "http-mpd";
        if (format.contains("flv") || path.endsWith(".flv")) return "http-flv";
        if (originalMulticast(spec.getUrl()) != null) return "http-rtp2http";
        if (path.endsWith(".ts")) return "http-ts";
        return scheme.equals("http") || scheme.equals("https") ? "http-other" : "unknown";
    }

    /**
     * Engine verified for this URL, or null when unlearned.
     * ENGINE_NATIVE means go native directly, ENGINE_EXO means the
     * Exo path rendered a non-AVS picture here (never native-first;
     * an AVS2/AVS3 track identified later still switches, see
     * PlayerManager.maybeSwitchToNativeForAvs).
     */
    public static String verifiedEngine(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return null;
        return verifiedEngineForUrl(spec.getUrl());
    }

    /** Verified engine for a raw line URL, or null when unlearned. */
    public static String verifiedEngineForUrl(String url) {
        if (TextUtils.isEmpty(url)) return null;
        java.util.List<String> keys = keysFor(url);
        String[] entries = table(ROUTE_KEY).split("\n");
        // Exact-URL entry wins over the fingerprint entry.
        for (String key : keys) {
            for (String entry : entries) {
                String[] parts = entry.split("\\|");
                if (parts.length == 4 && parts[0].equals(key)) return parts[2];
            }
        }
        return null;
    }

    /** Record a combination that actually showed a picture. */
    public static void learnRendered(PlaySpec spec, String engine) {
        learnRendered(spec, engine, null);
    }

    /**
     * As above, with the container form that actually rendered
     * when the caller knows it better than the URL does. An
     * extension-less gateway URL derives "http-other" from its
     * path whether it served an HLS playlist, FLV or raw TS, so
     * learning only the derived form left every later zap paying
     * the content-type probe again (a synchronous extra GET on
     * the main thread, up to its 2.5s timeout, before prepare
     * even starts -- and a second connection/token on
     * single-connection gateways). Recording the rendered form
     * lets the next tune label the item up front and skip the
     * probe entirely; if the stream later changes type at the
     * same URL, the engine's container retry recovers and the
     * next rendered frame relearns the form.
     */
    public static void learnRendered(PlaySpec spec, String engine, String renderedForm) {
        // Pictured: the channel's native failure rounds are forgotten.
        if (spec != null && !TextUtils.isEmpty(spec.getUrl())) {
            NATIVE_GATE.clear(gateKey(spec.getUrl()));
            NATIVE_GATE.clear(hash(spec.getUrl()));
        }
        clearFailure(spec, engine);
        learnRoute(spec, engine, true, renderedForm);
    }

    /**
     * Form recorded for this URL's verified route, or null when
     * unlearned. Only plain-live http forms are returned --
     * http-mpd is never learned (see learnRoute), so a learned
     * form can never relabel anything as DASH.
     */
    public static String verifiedForm(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return null;
        java.util.List<String> keys = keysFor(spec.getUrl());
        String[] entries = table(ROUTE_KEY).split("\n");
        for (String key : keys) {
            for (String entry : entries) {
                String[] parts = entry.split("\\|");
                if (parts.length != 4 || !parts[0].equals(key)) continue;
                return switch (parts[1]) {
                    case "http-hls", "http-flv", "http-ts" -> parts[1];
                    default -> null;
                };
            }
        }
        return null;
    }

    /**
     * Which native attempt pictured an rtp2http channel last
     * time -- "native-group" (restored multicast) or
     * "native-unicast" (the http form) -- or null. The pictured
     * form leads the next tune's attempt order instead of
     * re-rolling the group-vs-unicast dice that already came up
     * black once.
     */
    public static String picturedNativeForm(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return null;
        java.util.List<String> keys = keysFor(spec.getUrl());
        String[] entries = table(ROUTE_KEY).split("\n");
        for (String key : keys) {
            for (String entry : entries) {
                String[] parts = entry.split("\\|");
                if (parts.length != 4 || !parts[0].equals(key)) continue;
                return switch (parts[1]) {
                    case "native-group", "native-unicast" -> parts[1];
                    default -> null;
                };
            }
        }
        return null;
    }

    // Failure learning (the other direction): hash|engine|count|
    // lastFailureWallMs, newest first. Two failures of the same
    // engine on the same URL within 6h demote that combination --
    // a demoted native route no longer goes native-first (Exo
    // demuxes first and still switches if AVS2/AVS3 is identified,
    // so a genuinely AVS channel is delayed, not black), and a
    // demoted Exo line is skipped for the next line on channel
    // select. One success clears the count; entries expire after
    // 6h so a recovered line is not avoided forever. MPD/DRM are
    // never recorded.
    private static final String FAILURE_KEY = "live_route_failures_v1";
    private static final int FAILURE_DEMOTE_COUNT = 2;
    private static final long FAILURE_EXPIRY_MS = 6 * 60 * 60 * 1000L;

    public static void learnFailure(PlaySpec spec, String engine) {
        if (spec == null || !spec.isLive() || TextUtils.isEmpty(spec.getUrl())) return;
        if (spec.getDrm() != null || spec.getSabr() != null) return;
        if (formOf(spec).equals("http-mpd")) return;
        long now = System.currentTimeMillis();
        // Native failure rounds feed the cooldown gate (every native
        // entry, rtp/udp/rtsp included); Exo failures do not.
        if (ENGINE_NATIVE.equals(engine)) NATIVE_GATE.recordFailure(gateKey(spec.getUrl()), now);
        java.util.List<String> keys = keysFor(spec.getUrl());
        java.util.Map<String, Integer> failures = new java.util.HashMap<>();
        for (String key : keys) failures.put(key, 1);
        StringBuilder kept = new StringBuilder();
        int count = 0;
        for (String entry : table(FAILURE_KEY).split("\n")) {
            String[] parts = entry.split("\\|");
            if (parts.length != 4) continue;
            long last;
            int prior;
            try {
                prior = Integer.parseInt(parts[2]);
                last = Long.parseLong(parts[3]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (now - last > FAILURE_EXPIRY_MS) continue;
            if (keyMatches(parts[0], keys) && parts[1].equals(engine)) {
                failures.put(parts[0], prior + 1);
                continue;
            }
            if (count >= LEARNED_CAP - keys.size()) continue;
            if (kept.length() > 0) kept.append("\n");
            kept.append(entry);
            count++;
        }
        StringBuilder lines = new StringBuilder();
        for (String key : keys) {
            if (lines.length() > 0) lines.append("\n");
            lines.append(key).append("|").append(engine).append("|")
                    .append(failures.get(key)).append("|").append(now);
        }
        putTable(FAILURE_KEY, kept.length() == 0 ? lines.toString() : lines + "\n" + kept);
    }

    private static void clearFailure(PlaySpec spec, String engine) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return;
        String existing = table(FAILURE_KEY);
        if (existing.isEmpty()) return;
        java.util.List<String> keys = keysFor(spec.getUrl());
        StringBuilder kept = new StringBuilder();
        for (String entry : existing.split("\n")) {
            String[] parts = entry.split("\\|");
            if (parts.length == 4 && keyMatches(parts[0], keys) && parts[1].equals(engine)) continue;
            if (entry.isEmpty()) continue;
            if (kept.length() > 0) kept.append("\n");
            kept.append(entry);
        }
        if (!kept.toString().equals(existing)) putTable(FAILURE_KEY, kept.toString());
    }

    /**
     * Global-mode-only native success: forget the failure rounds
     * and demotion record, but write no verified route -- the
     * channel must not stay native-first once the mode is off.
     */
    public static void clearNativeFailureRounds(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return;
        NATIVE_GATE.clear(gateKey(spec.getUrl()));
        NATIVE_GATE.clear(hash(spec.getUrl()));
        clearFailure(spec, ENGINE_NATIVE);
    }

    /**
     * Global-mode-only native failure: feed the cooldown gate
     * (repeated failures still stop re-entering a dying system
     * player) but write no demotion record, for the same reason
     * as {@link #clearNativeFailureRounds}.
     */
    public static void recordNativeFailureRound(PlaySpec spec) {
        if (spec == null || !spec.isLive() || TextUtils.isEmpty(spec.getUrl())) return;
        if (spec.getDrm() != null || spec.getSabr() != null) return;
        if (formOf(spec).equals("http-mpd")) return;
        NATIVE_GATE.recordFailure(gateKey(spec.getUrl()), System.currentTimeMillis());
    }

    /** True when this URL+engine failed repeatedly and recently. */
    public static boolean isDemoted(String url, String engine) {
        if (TextUtils.isEmpty(url)) return false;
        java.util.List<String> keys = keysFor(url);
        long now = System.currentTimeMillis();
        for (String entry : table(FAILURE_KEY).split("\n")) {
            String[] parts = entry.split("\\|");
            if (parts.length != 4 || !keyMatches(parts[0], keys) || !parts[1].equals(engine)) continue;
            try {
                if (Integer.parseInt(parts[2]) >= FAILURE_DEMOTE_COUNT
                        && now - Long.parseLong(parts[3]) <= FAILURE_EXPIRY_MS) return true;
            } catch (NumberFormatException ignored) {
            }
        }
        return false;
    }

    /** True when this URL+engine has any unexpired failure record. */
    public static boolean hasFailure(String url, String engine) {
        if (TextUtils.isEmpty(url)) return false;
        java.util.List<String> keys = keysFor(url);
        long now = System.currentTimeMillis();
        for (String entry : table(FAILURE_KEY).split("\n")) {
            String[] parts = entry.split("\\|");
            if (parts.length != 4 || !keyMatches(parts[0], keys) || !parts[1].equals(engine)) continue;
            try {
                if (now - Long.parseLong(parts[3]) <= FAILURE_EXPIRY_MS) return true;
            } catch (NumberFormatException ignored) {
            }
        }
        return false;
    }

    private static void learnRoute(PlaySpec spec, String engine, boolean rendered) {
        learnRoute(spec, engine, rendered, null);
    }

    private static void learnRoute(PlaySpec spec, String engine, boolean rendered, String renderedForm) {
        if (spec == null || !spec.isLive() || TextUtils.isEmpty(spec.getUrl())) return;
        if (spec.getDrm() != null || spec.getSabr() != null) return;
        String form = renderedForm != null ? renderedForm : formOf(spec);
        // MPD/DASH path must not change at all, not even a prefs
        // write on its READY; it is never native-eligible anyway.
        if (form.equals("http-mpd")) return;
        java.util.List<String> keys = keysFor(spec.getUrl());
        String existing = table(ROUTE_KEY);
        StringBuilder kept = new StringBuilder();
        int count = 0;
        for (String key : keys) {
            if (count > 0) kept.append("\n");
            kept.append(key).append("|").append(form).append("|").append(engine)
                    .append("|").append(rendered ? "1" : "0");
            count++;
        }
        if (!existing.isEmpty()) {
            for (String entry : existing.split("\n")) {
                if (count >= LEARNED_CAP) break;
                if (entry.isEmpty()) continue;
                String entryKey = entry.contains("|") ? entry.substring(0, entry.indexOf('|')) : entry;
                if (keyMatches(entryKey, keys)) continue;
                kept.append("\n").append(entry);
                count++;
            }
        }
        if (!kept.toString().equals(existing)) putTable(ROUTE_KEY, kept.toString());
    }

    public static boolean isLearnedAvs(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return false;
        // Repeated native failures demote native-first even for a
        // learned AVS channel; Exo demuxes first and the AVS
        // identification switch still applies. rtp/udp/rtsp keep
        // native-first regardless (Exo cannot demux them), that
        // gate is nativeFirstWithoutProbe, not this one.
        if (isDemoted(spec.getUrl(), ENGINE_NATIVE)) return false;
        // Cooling down after repeated native failures: Exo demuxes
        // first; the AVS identification switch re-checks this gate
        // through startNativeLive, so it cannot bounce straight back.
        if (!nativeGateAllows(spec)) return false;
        String verified = verifiedEngine(spec);
        if (ENGINE_NATIVE.equals(verified)) return true;
        if (ENGINE_EXO.equals(verified) || ENGINE_MPV.equals(verified)) return false;
        return learnedLegacy(spec);
    }

    private static boolean learnedLegacy(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return false;
        java.util.List<String> keys = keysFor(spec.getUrl());
        for (String entry : table(LEARNED_KEY).split("\n")) {
            if (keyMatches(entry, keys)) return true;
        }
        return false;
    }

    public static void learnAvs(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return;
        // Identified AVS2/AVS3, not yet rendered on native: record
        // the route (rendered=0) so it overrides a stale exo entry,
        // and keep the legacy set updated for compatibility.
        learnRoute(spec, ENGINE_NATIVE, false);
        java.util.List<String> keys = keysFor(spec.getUrl());
        String existing = table(LEARNED_KEY);
        StringBuilder kept = new StringBuilder();
        int count = 0;
        for (String key : keys) {
            if (count > 0) kept.append("\n");
            kept.append(key);
            count++;
        }
        if (!existing.isEmpty()) {
            for (String entry : existing.split("\n")) {
                if (count >= LEARNED_CAP) break;
                if (entry.isEmpty() || keyMatches(entry, keys)) continue;
                kept.append("\n").append(entry);
                count++;
            }
        }
        if (!kept.toString().equals(existing)) putTable(LEARNED_KEY, kept.toString());
    }

    private static String hash(String url) {
        if (url == null) url = "";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(url.hashCode());
        }
    }
}
