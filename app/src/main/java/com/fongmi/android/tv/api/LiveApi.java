package com.fongmi.android.tv.api;

import androidx.annotation.NonNull;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.loader.BaseLoader;
import com.fongmi.android.tv.api.loader.EpgLoader;
import com.fongmi.android.tv.api.parser.EpgParser;
import com.fongmi.android.tv.api.parser.LiveParser;
import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.Epg;
import com.fongmi.android.tv.bean.EpgData;
import com.fongmi.android.tv.bean.Group;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.player.extractor.Source;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

public class LiveApi {

    public static void parse(@NonNull Live item) throws Exception {
        LiveParser.start(item.recent());
        item.getGroups().removeIf(Group::isEmpty);
        if (item.getGroups().isEmpty() || item.getGroups().get(0).isKeep()) return;
        item.getGroups().add(0, Group.create(R.string.keep));
        LiveConfig.get().applyKeepsToGroups(item.getGroups());
    }

    public static boolean parseXml(@NonNull Live item) {
        // Background priority, same as EpgLoader: XMLTV download +
        // parse is heavy CPU/IO alongside channel startup and must
        // yield to demux/decode/first picture on a low-end box.
        int priority = android.os.Process.getThreadPriority(android.os.Process.myTid());
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        try {
            boolean parsed = false;
            for (String url : item.getEpgXml()) parsed |= startXml(item, url);
            return parsed;
        } finally {
            android.os.Process.setThreadPriority(priority);
        }
    }

    @NonNull
    public static Epg getEpg(@NonNull Channel item, @NonNull ZoneId zoneId) {
        return new EpgLoader(item, zoneId).load();
    }

    @NonNull
    public static Result getUrl(@NonNull Channel item) throws Exception {
        Result result = resolveUrl(item);
        item.applyAuth(result);
        return result;
    }

    @NonNull
    public static Result getUrl(@NonNull Channel item, @NonNull EpgData data) throws Exception {
        Result result = resolveUrl(item);
        if (Source.isPush(result.getUrl().v())) return result;
        result.setTimeshift(null);
        result.setUrl(item.getCatchup().format(result.getRealUrl(), data));
        BaseLoader.get().requireProxy(result.getRealUrl());
        if (item.isRtsp()) result.setRtspRange(formatClockRange(data.getStartTime(), data.getEndTime()));
        item.applyAuth(result);
        return result;
    }

    // Degraded: public RtspMediaSource has no formatClockRange;
    // RFC 2326 clock range, formatted app-side. The range is not
    // carried into the media item in this build (see
    // MediaItemFactory), so RTSP catchup depends on the URL.
    private static String formatClockRange(long startMs, long endMs) {
        DateTimeFormatter formatter = DateTimeFormatter
                .ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
        return "clock=" + formatter.format(Instant.ofEpochMilli(startMs))
                + "-" + formatter.format(Instant.ofEpochMilli(endMs));
    }

    private static Result resolveUrl(Channel item) throws Exception {
        Source.get().stop();
        Result result = item.result();
        result.setUrl(Source.get().fetch(result));
        return result;
    }

    private static boolean startXml(Live item, String url) {
        try {
            EpgParser.start(item, url);
            return true;
        } catch (Throwable e) {
            // OOM from a huge XMLTV must degrade to "no guide",
            // not take the import down with it.
            e.printStackTrace();
            return false;
        }
    }
}
