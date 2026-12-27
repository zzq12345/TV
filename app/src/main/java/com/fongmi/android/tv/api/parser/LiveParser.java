package com.fongmi.android.tv.api.parser;

import androidx.media3.common.MimeTypes;

import com.fongmi.android.tv.api.loader.BaseLoader;
import com.fongmi.android.tv.bean.Catchup;
import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.ClearKey;
import com.fongmi.android.tv.bean.Drm;
import com.fongmi.android.tv.bean.Group;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.exception.ExtractException;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Auth;
import com.github.catvod.utils.Json;
import com.google.common.net.HttpHeaders;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Response;

public class LiveParser {

    private static final Pattern M3U = Pattern.compile("^(?!.*#genre#).*#EXTM3U.*", Pattern.MULTILINE);
    private static final Pattern HTTP_USER_AGENT = Pattern.compile(".*http-user-agent=\"(.?|.+?)\".*");
    private static final Pattern CATCHUP_REPLACE = Pattern.compile(".*catchup-replace=\"(.?|.+?)\".*");
    private static final Pattern CATCHUP_SOURCE = Pattern.compile(".*catchup-source=\"(.?|.+?)\".*");
    private static final Pattern CATCHUP_DAYS = Pattern.compile("\"[^\"]*\"|\\scatchup-days=(\"[^\"]*\"|[^\\s,\"]+)|,");
    private static final Pattern CATCHUP = Pattern.compile(".*catchup=\"(.?|.+?)\".*");
    private static final Pattern TVG_CHNO = Pattern.compile(".*tvg-chno=\"(.?|.+?)\".*");
    private static final Pattern TVG_LOGO = Pattern.compile(".*tvg-logo=\"(.?|.+?)\".*");
    private static final Pattern TVG_NAME = Pattern.compile(".*tvg-name=\"(.?|.+?)\".*");
    private static final Pattern TVG_URL = Pattern.compile(".*tvg-url=\"(.?|.+?)\".*");
    private static final Pattern TVG_ID = Pattern.compile(".*tvg-id=\"(.?|.+?)\".*");
    private static final Pattern URL_TVG = Pattern.compile(".*url-tvg=\"(.?|.+?)\".*");
    private static final Pattern GROUP = Pattern.compile(".*group-title=\"(.?|.+?)\".*");
    private static final Pattern NAME = Pattern.compile(".*,(.+?)$");

    private static String extract(String line, Pattern pattern) {
        if (line == null) return "";
        Matcher matcher = pattern.matcher(line.trim());
        if (matcher.matches() && matcher.group(1) != null) return matcher.group(1).trim();
        return "";
    }

    private static String extract(String line, String... keywords) {
        if (line == null) return "";
        for (String split : line.split(" ")) {
            for (String keyword : keywords) {
                if (!split.contains(keyword)) continue;
                // A token may contain the keyword without a value
                // (e.g. a trailing "tvg-url=" or the word inside
                // another attribute); split("=")[1] threw
                // ArrayIndexOutOfBoundsException for those.
                int index = split.indexOf('=');
                if (index >= 0) return split.substring(index + 1).replace("\"", "");
            }
        }
        return "";
    }

    private static String stripBom(String text) {
        if (text == null) return "";
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    public static void start(Live live) throws Exception {
        if (!live.getGroups().isEmpty()) return;
        String text = stripBom(getText(live));
        if (Json.isArray(text)) json(live, text);
        else text(live, text);
    }

    private static String getText(Live live) throws Exception {
        live.setAuth(null);
        if (!live.getApi().isEmpty()) return live.spider().liveContent(live.getUrl());
        BaseLoader.get().requireProxy(live.getUrl());
        String url = UrlUtil.convert(live.getUrl());
        if (!url.startsWith("http")) return "";
        Map<String, String> headers = live.getHeaders();
        try (Response response = OkHttp.newCall(url, headers, Auth.Context.NONE).execute()) {
            String text = response.body() == null ? "" : response.body().string();
            if (live.getUrl().startsWith("proxy://") && !response.isSuccessful()) throw new ExtractException(text);
            if (response.isSuccessful()) live.setAuth(Auth.capture(live.getUrl(), headers, response.request().url().toString(), response.request().header(HttpHeaders.AUTHORIZATION)));
            return text;
        }
    }

    public static void text(Live live, String text) {
        if (!live.getGroups().isEmpty()) return;
        // A spider/decoder may hand back null; M3U.matcher(null)
        // crashed the import instead of yielding an empty list.
        text = stripBom(text);
        if (M3U.matcher(text).find()) m3u(live, text);
        else txt(live, text);
        apply(live);
    }

    private static void json(Live live, String text) {
        live.getGroups().addAll(Group.arrayFrom(text));
        apply(live);
    }

    private static void apply(Live live) {
        int number = 0;
        // JSON sources can carry null groups/channels/urls; drop
        // them here so adapters and EPG binding never dereference
        // a null element later on the main thread.
        live.getGroups().removeIf(group -> group == null);
        for (Group group : live.getGroups()) {
            group.getChannel().removeIf(channel -> channel == null);
            // EXTINF entries whose only stream line is commented
            // out (#http://...) have no URL at all (df1.m3u has
            // 16). Keeping them shifted channel numbers and any
            // keep/zap landing on one fed an empty URL downstream.
            group.getChannel().removeIf(channel -> channel.getUrls().stream().allMatch(url -> url == null || url.trim().isEmpty()));
            for (Channel channel : group.trans().getChannel()) {
                channel.getUrls().removeIf(url -> url == null);
                if (channel.getNumber().isEmpty()) channel.setNumber(++number);
                // Establish the group back-reference at parse time:
                // keep-position saving and the EPG panel dereference
                // channel.getGroup() without a null check, and only
                // the click/current() paths used to set it.
                channel.group(group);
                channel.trans().live(live);
            }
        }
    }

    private static void m3u(Live live, String text) {
        Setting setting = Setting.create();
        Catchup catchup = Catchup.create();
        Channel channel = Channel.create("");
        // KODIPROP/EXTVLCOPT lines are deferred until the URL
        // they belong to arrives. In df1.m3u 334 channels write
        // props BEFORE their EXTINF (props -> EXTINF -> URL), so
        // clearing on EXTINF would break them; but props for an
        // entry that never gets a URL (commented-out stream)
        // used to leak into the next channel. Tag each pending
        // prop with the entry it targets and drop stale ones
        // when a new EXTINF starts.
        java.util.List<String> pending = new java.util.ArrayList<>();
        java.util.List<Integer> pendingTarget = new java.util.ArrayList<>();
        int entry = 0;
        text = text.replace("\r\n", "\n").replace("\r", "");
        for (String raw : text.split("\n")) {
            if (Thread.interrupted()) break;
            // Tolerate leading whitespace/BOM per line; otherwise
            // an indented #EXTINF fell into the URL branch and its
            // stream was attached to the previous channel.
            String line = stripBom(raw.trim());
            if (setting.find(line)) {
                pending.add(line);
                pendingTarget.add(channel.getUrls().isEmpty() && entry > 0 ? entry : entry + 1);
            } else if (line.startsWith("#EXTM3U")) {
                catchup = getCatchup(line);
                if (live.getEpg().isEmpty()) live.setEpg(extract(line, TVG_URL).replace("\"", ""));
                if (live.getEpg().isEmpty()) live.setEpg(extract(line, URL_TVG).replace("\"", ""));
                if (live.getEpg().isEmpty()) live.setEpg(extract(line, "tvg-url=", "url-tvg="));
            } else if (line.startsWith("#EXTINF:")) {
                entry++;
                for (int i = pending.size() - 1; i >= 0; i--) {
                    if (pendingTarget.get(i) < entry) {
                        pending.remove(i);
                        pendingTarget.remove(i);
                    }
                }
                Group group = live.find(Group.create(extract(line, GROUP), live.isPass()));
                channel = group.find(Channel.create(extract(line, NAME)));
                // A repeated EXTINF for the same channel (extra
                // lines) must not wipe metadata with empty values.
                String ua = extract(line, HTTP_USER_AGENT);
                String tvgName = extract(line, TVG_NAME);
                String number = extract(line, TVG_CHNO);
                String logo = extract(line, TVG_LOGO);
                String tvgId = extract(line, TVG_ID);
                if (!ua.isEmpty()) channel.setUa(ua);
                if (!tvgName.isEmpty()) channel.setTvgName(tvgName);
                if (!number.isEmpty()) channel.setNumber(number);
                if (!logo.isEmpty()) channel.setLogo(logo);
                if (!tvgId.isEmpty()) channel.setTvgId(tvgId);
                Catchup decided = Catchup.decide(getCatchup(line), catchup);
                if (decided != null) channel.setCatchup(decided);
            } else if (!line.startsWith("#") && line.contains("://")) {
                for (String prop : pending) setting.check(prop);
                pending.clear();
                pendingTarget.clear();
                String[] parts = line.split("\\|", 2);
                if (parts.length > 1) setting.headers(parts[1]);
                setting.copy(channel, parts[0].trim()).clear();
            }
        }
    }

    private static Catchup getCatchup(String line) {
        Catchup item = Catchup.create();
        item.setType(extract(line, CATCHUP));
        item.setDays(getCatchupDays(line));
        item.setSource(extract(line, CATCHUP_SOURCE));
        item.setReplace(extract(line, CATCHUP_REPLACE));
        return item;
    }

    private static String getCatchupDays(String line) {
        boolean channel = line.startsWith("#EXTINF:");
        Matcher matcher = CATCHUP_DAYS.matcher(line);
        while (matcher.find()) {
            String days = matcher.group(1);
            if (days != null) return days.replace("\"", "").trim();
            if (channel && matcher.group().equals(",")) break;
        }
        return "";
    }

    private static void txt(Live live, String text) {
        Setting setting = Setting.create();
        text = text.replace("\r\n", "\n").replace("\r", "");
        for (String line : text.split("\n")) {
            if (Thread.interrupted()) break;
            String[] split = line.split(",", 2);
            if (setting.find(line)) setting.check(line);
            if (line.contains("#genre#")) setting.clear();
            if (line.contains("#genre#")) live.getGroups().add(Group.create(split[0], live.isPass()));
            if (split.length > 1 && live.getGroups().isEmpty()) live.getGroups().add(Group.create());
            if (split.length > 1 && split[1].contains("://")) {
                Group group = live.getGroups().get(live.getGroups().size() - 1);
                Channel channel = group.find(Channel.create(split[0]));
                for (String url : split[1].split("#")) {
                    String[] parts = url.split("\\|", 2);
                    if (parts.length > 1) setting.headers(parts[1]);
                    setting.copy(channel, parts[0].trim());
                }
            }
        }
    }

    private static class Setting {

        private String ua;
        private String key;
        private String type;
        private String click;
        private String format;
        private String origin;
        private String referer;
        private Integer parse;
        private boolean forceKey;
        private Map<String, String> header;
        private Map<String, String> drmHeader;

        private static Setting create() {
            return new Setting();
        }

        public Setting() {
            header = new HashMap<>();
            drmHeader = new HashMap<>();
        }

        private boolean find(String line) {
            return line.startsWith("ua") || line.startsWith("parse") || line.startsWith("click") || line.startsWith("header") || line.startsWith("format") || line.startsWith("origin") || line.startsWith("referer") || line.startsWith("forceKey") || line.startsWith("#EXTHTTP:") || line.startsWith("#EXTVLCOPT:") || line.startsWith("#KODIPROP:");
        }

        private void check(String line) {
            if (line.startsWith("ua")) ua(line);
            else if (line.startsWith("parse")) parse(line);
            else if (line.startsWith("click")) click(line);
            else if (line.startsWith("header")) header(line);
            else if (line.startsWith("format")) format(line);
            else if (line.startsWith("origin")) origin(line);
            else if (line.startsWith("referer")) referer(line);
            else if (line.startsWith("#EXTHTTP:")) header(line);
            else if (line.startsWith("forceKey")) forceKey(line);
            else if (line.startsWith("#EXTVLCOPT:http-cookie")) cookie(line);
            else if (line.startsWith("#EXTVLCOPT:http-origin")) origin(line);
            else if (line.startsWith("#EXTVLCOPT:http-user-agent")) ua(line);
            else if (line.startsWith("#EXTVLCOPT:http-referrer")) referrer(line);
            else if (line.startsWith("#KODIPROP:inputstream.adaptive.license_key")) key(line);
            else if (line.startsWith("#KODIPROP:inputstream.adaptive.license_type")) type(line);
            else if (line.startsWith("#KODIPROP:inputstream.adaptive.drm_legacy")) drmLegacy(line);
            else if (line.startsWith("#KODIPROP:inputstream.adaptive.manifest_type")) format(line);
            else if (line.startsWith("#KODIPROP:inputstream.adaptive.stream_headers")) headers(line);
            else if (line.startsWith("#KODIPROP:inputstream.adaptive.manifest_headers")) headers(line);
            else if (line.startsWith("#KODIPROP:inputstream.adaptive.common_headers")) headers(line);
        }

        private Setting copy(Channel channel, String url) {
            if (ua != null) channel.setUa(ua);
            if (parse != null) channel.setParse(parse);
            if (click != null) channel.setClick(click);
            if (format != null) channel.setFormat(format);
            if (origin != null) channel.setOrigin(origin);
            if (referer != null) channel.setReferer(referer);
            if (!header.isEmpty()) channel.setHeader(header);
            // Unknown schemes (com.apple.fps in df1.m3u) resolve
            // to C.UUID_NIL in Drm.getUUID(); building a DRM
            // config around a nil UUID is a known crash shape.
            // Play the line without DRM instead.
            Drm drm = null;
            if (key != null && type != null && isKnownDrmType(type)) drm = Drm.create(key, type, drmHeader, forceKey);
            if (drm != null) channel.setDrm(drm);
            channel.addUrl(url, format, drm);
            return this;
        }

        private static boolean isKnownDrmType(String type) {
            String value = type.toLowerCase(java.util.Locale.ROOT);
            return value.contains("widevine") || value.contains("playready") || value.contains("clearkey");
        }

        private void ua(String line) {
            try {
                if (line.contains("user-agent=")) ua = line.split("(?i)user-agent=")[1].trim().replace("\"", "");
                if (line.contains("ua=")) ua = line.split("ua=")[1].trim().replace("\"", "");
            } catch (Exception e) {
                e.printStackTrace();
                ua = null;
            }
        }

        private void referer(String line) {
            try {
                referer = line.split("(?i)referer=")[1].trim().replace("\"", "");
            } catch (Exception e) {
                e.printStackTrace();
                referer = null;
            }
        }

        private void referrer(String line) {
            try {
                referer = line.split("(?i)referrer=")[1].trim().replace("\"", "");
            } catch (Exception e) {
                e.printStackTrace();
                referer = null;
            }
        }

        private void parse(String line) {
            try {
                parse = Integer.parseInt(line.split("parse=")[1].trim());
            } catch (Exception e) {
                e.printStackTrace();
                parse = null;
            }
        }

        private void click(String line) {
            try {
                click = line.split("click=")[1].trim();
            } catch (Exception e) {
                e.printStackTrace();
                click = null;
            }
        }

        private void format(String line) {
            try {
                if (line.startsWith("format=")) format = line.split("format=")[1].trim();
                if (line.contains("manifest_type=")) format = line.split("manifest_type=")[1].trim();
                if ("mpd".equals(format) || "dash".equals(format)) format = MimeTypes.APPLICATION_MPD;
                if ("hls".equals(format)) format = MimeTypes.APPLICATION_M3U8;
            } catch (Exception e) {
                e.printStackTrace();
                format = null;
            }
        }

        private void cookie(String line) {
            try {
                header.put("Cookie", line.split("(?i)cookie=")[1].trim().replace("\"", ""));
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        private void origin(String line) {
            try {
                origin = line.split("(?i)origin=")[1].trim();
            } catch (Exception e) {
                e.printStackTrace();
                origin = null;
            }
        }

        private void key(String line) {
            try {
                key = line.contains("license_key=") ? line.split("license_key=")[1].trim() : line;
                if (key.startsWith("http")) httpKey();
                else localKey();
            } catch (Exception e) {
                e.printStackTrace();
                key = null;
            }
        }

        private void type(String line) {
            try {
                type = line.contains("license_type=") ? line.split("license_type=")[1].trim() : line;
            } catch (Exception e) {
                e.printStackTrace();
                type = null;
            }
        }

        private void drmLegacy(String line) {
            try {
                line = line.split("drm_legacy=")[1].trim();
                String[] split = line.split("\\|", 2);
                type(split[0].trim());
                key(split[1].trim());
            } catch (Exception e) {
                e.printStackTrace();
                type = null;
                key = null;
            }
        }

        private void header(String line) {
            try {
                if (line.contains("#EXTHTTP:")) header.putAll(Json.toMap(Json.parse(line.split("#EXTHTTP:")[1].trim())));
                if (line.contains("header=")) header.putAll(Json.toMap(Json.parse(line.split("header=")[1].trim())));
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        private void headers(String line) {
            try {
                if (line.contains("headers=")) headers(header, line.split("headers=")[1].trim().split("&"));
                else if (line.contains("|")) for (String text : line.split("\\|")) headers(text);
                else headers(header, line.trim().split("&"));
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        private void drmHeaders(String line) {
            try {
                if (line.contains("|")) for (String text : line.split("\\|")) drmHeaders(text);
                else headers(drmHeader, line.trim().split("&"));
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        private void headers(Map<String, String> map, String[] params) {
            for (String param : params) {
                if (!param.contains("=")) continue;
                String[] a = param.split("=", 2);
                String k = a[0].trim().replace("\"", "");
                String v = a[1].trim().replace("\"", "");
                if ("drmScheme".equals(k)) type(v);
                else if ("drmLicense".equals(k)) key(v);
                else map.put(k, v);
            }
        }

        private void forceKey(String line) {
            try {
                forceKey = Boolean.parseBoolean(line.split("forceKey=")[1].trim());
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        private void httpKey() {
            String[] parts = key.split("\\|", 2);
            if (parts.length > 1) drmHeaders(parts[1]);
            key = parts[0].trim();
        }

        private void localKey() {
            try {
                ClearKey.objectFrom(key);
            } catch (Exception e) {
                key = ClearKey.get(key.replace("\"", "").replace("{", "").replace("}", "")).toString();
            }
        }

        private void clear() {
            ua = null;
            key = null;
            type = null;
            parse = null;
            click = null;
            format = null;
            origin = null;
            referer = null;
            forceKey = false;
            header = new HashMap<>();
            drmHeader = new HashMap<>();
        }
    }
}
