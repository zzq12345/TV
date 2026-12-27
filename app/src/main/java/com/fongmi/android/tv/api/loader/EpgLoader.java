package com.fongmi.android.tv.api.loader;

import static com.fongmi.android.tv.bean.Channel.EPG_DATE;

import android.util.Log;

import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.Epg;
import com.fongmi.android.tv.utils.Formatters;
import com.github.catvod.net.OkHttp;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Response;

public final class EpgLoader {

    private static final String TAG = EpgLoader.class.getSimpleName();
    private static final long REQUEST_BUDGET = TimeUnit.MILLISECONDS.toNanos(Constant.TIMEOUT_EPG - 500);
    // Failure cooldown, keyed by EPG source (in memory only, never
    // logged): getEpg runs on every zap, and a dead EPG host (or a
    // shared XML that contains no entry for the channel) was
    // re-downloaded and re-parsed in full on every channel select,
    // competing with the zap it was supposed to decorate. One
    // failed load now suppresses retries of the same source for a
    // minute; a success clears it, and a load cancelled by zapping
    // away never records a failure.
    static final long FAILURE_COOLDOWN_MS = 60_000;
    private static final Map<String, Long> FAILED_AT = new ConcurrentHashMap<>();
    // Success stamp per channel+source: a shared (non-{date}) EPG
    // response is saved whole (every day it contains), so if today
    // is present but yesterday/tomorrow were not in the response,
    // re-downloading the same URL on every zap cannot add them --
    // yet that is what the old three-day check did, full download
    // + full XMLTV/JSON parse alongside every channel start, and
    // because it "succeeded" the failure cooldown never applied.
    // A success now suppresses shared refetches for this channel
    // while today is present (6h, matching the XMLTV file cache
    // freshness in EpgParser); a missing today always refetches.
    private static final long SUCCESS_TTL_MS = TimeUnit.HOURS.toMillis(6);
    private static final Map<String, Long> SUCCESS_AT = new ConcurrentHashMap<>();
    // Async (zap/info-bar) loads yield the first moments to the
    // manifest/segment fetch: the cached guide is already on
    // screen, so the network refresh waits briefly instead of
    // competing with first picture for bandwidth. Non-today days
    // (yesterday/tomorrow/history) wait longer still; only the
    // synchronous caller (onUpdate == null) never waits.
    private static final long ASYNC_DELAY_MS = 1_500;
    private static final long EXTRA_DAYS_DELAY_MS = 3_000;

    static boolean coolingDown(long failedAtMs, long nowMs) {
        return failedAtMs > 0 && nowMs - failedAtMs < FAILURE_COOLDOWN_MS;
    }

    private final Channel channel;
    private final ZoneId zoneId;
    private final LocalDate today;
    private final String source;
    private final int line;
    private volatile boolean cancelled;
    private volatile boolean async;
    private boolean delayed;
    private Call call;

    public EpgLoader(Channel channel, ZoneId zoneId) {
        this.channel = channel;
        this.zoneId = zoneId;
        this.today = LocalDate.now(zoneId);
        this.source = channel.getEpg();
        this.line = channel.getIndex();
    }

    public boolean matches(Channel item, ZoneId zoneId) {
        return channel == item && line == item.getIndex() && source.equals(item.getEpg()) && this.zoneId.equals(zoneId) && today.equals(LocalDate.now(zoneId));
    }

    public synchronized void cancel() {
        cancelled = true;
        if (call != null) call.cancel();
    }

    public Epg load() {
        load(null);
        return getGuide().selected();
    }

    public Epg getGuide() {
        return channel.getGuide(zoneId);
    }

    public void load(Runnable onUpdate) {
        async = onUpdate != null;
        if (!canLoad() || !source.startsWith("http")) return;
        Long failedAt = FAILED_AT.get(source);
        if (failedAt != null && coolingDown(failedAt, android.os.SystemClock.elapsedRealtime())) return;
        // EPG fetch/parse runs alongside channel startup (the info
        // bar requests it on every zap) and a full XMLTV parse is
        // heavy CPU on a low-end box. Run the whole load at
        // background priority so demux/decode/startup threads win
        // the CPU; the guide still loads and publishes exactly as
        // before, just without competing with first picture.
        int priority = android.os.Process.getThreadPriority(android.os.Process.myTid());
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        try {
            boolean loaded = source.contains(EPG_DATE) ? loadDated(onUpdate) : loadShared(onUpdate);
            if (loaded) {
                FAILED_AT.remove(source);
                if (SUCCESS_AT.size() > 512) SUCCESS_AT.clear();
                SUCCESS_AT.put(successKey(), android.os.SystemClock.elapsedRealtime());
            }
            else if (canLoad()) {
                if (FAILED_AT.size() > 128) FAILED_AT.clear();
                FAILED_AT.put(source, android.os.SystemClock.elapsedRealtime());
            }
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "Invalid EPG URL", e);
            if (canLoad()) FAILED_AT.put(source, android.os.SystemClock.elapsedRealtime());
        } finally {
            android.os.Process.setThreadPriority(priority);
        }
    }

    private boolean loadDated(Runnable onUpdate) {
        long deadline = onUpdate == null ? System.nanoTime() + REQUEST_BUDGET : Long.MAX_VALUE;
        int historyDays = channel.getEpgHistoryDays();
        boolean matchDate = historyDays > 0;
        // Loaded only when every attempted day landed: a missing
        // tomorrow/history day otherwise re-downloads on every zap
        // even though today is cached. Cooling down for a minute
        // only delays that missing day; today's guide is already
        // present and keeps showing. Days never attempted (budget
        // spent / cancelled) do not count either way.
        Boolean todayResult = loadDay(today, deadline, matchDate, onUpdate);
        // Yesterday/tomorrow/history are guide decoration, not
        // needed for the info bar: on the async path let the
        // channel settle before spending more bandwidth on them.
        if (async && (needsDay(today.minusDays(1)) || needsDay(today.plusDays(1)) || historyDays >= 2)) pause(EXTRA_DAYS_DELAY_MS);
        Boolean[] results = {
                todayResult,
                loadDay(today.minusDays(1), deadline, matchDate, onUpdate),
                loadDay(today.plusDays(1), deadline, matchDate, onUpdate)};
        boolean loaded = true;
        boolean attempted = false;
        for (Boolean result : results) {
            if (result == null) continue;
            attempted = true;
            loaded &= result;
        }
        for (long offset = 2; offset <= historyDays && canLoadUntil(deadline); offset++) {
            Boolean result = loadDay(today.minusDays(offset), deadline, matchDate, onUpdate);
            if (result != null) {
                attempted = true;
                loaded &= result;
            }
        }
        return attempted && loaded;
    }

    /** True: cached/saved. False: attempted and failed. Null: not attempted. */
    private Boolean loadDay(LocalDate day, long deadline, boolean matchDate, Runnable onUpdate) {
        if (!canLoadUntil(deadline)) return null;
        String date = day.format(Formatters.DATE);
        if (hasDay(date)) return true;
        String response = read(source.replace(EPG_DATE, date), Math.min(deadline, System.nanoTime() + REQUEST_BUDGET));
        if (!canLoad()) return null;
        if (response.isEmpty()) return false;
        List<Epg> days = Epg.parseDays(response, channel.getTvgId(), date, zoneId);
        boolean saved = saveDay(days, date, matchDate);
        if (saved) publish(onUpdate);
        return saved;
    }

    private synchronized boolean saveDay(List<Epg> days, String date, boolean matchDate) {
        if (!canLoad()) return false;
        for (Epg epg : days) {
            if (!matchesDay(epg, date, matchDate)) continue;
            channel.setData(epg);
            return true;
        }
        return false;
    }

    private boolean matchesDay(Epg epg, String date, boolean matchDate) {
        if (epg.getDate().isEmpty()) return false;
        if (matchDate || epg.isXml()) return epg.equal(date);
        return true;
    }

    private boolean loadShared(Runnable onUpdate) {
        if (hasDay(today.minusDays(1).toString()) && hasDay(today.toString()) && hasDay(today.plusDays(1).toString())) return true;
        // See SUCCESS_AT: today already landed from this source
        // recently; the missing neighbour days were not in that
        // response and a refetch now would only repeat it.
        Long successAt = SUCCESS_AT.get(successKey());
        if (hasDay(today.toString()) && successAt != null && android.os.SystemClock.elapsedRealtime() - successAt < SUCCESS_TTL_MS) return true;
        // Same request budget on both paths: the synchronous caller
        // used to fetch with no deadline, so a slow EPG host held
        // the caller (and a Task pool thread) for the full 30s HTTP
        // timeouts instead of TIMEOUT_EPG.
        String response = read(source, System.nanoTime() + REQUEST_BUDGET);
        if (!canLoad() || response.isEmpty()) return false;
        boolean saved = saveShared(Epg.parseDays(response, channel.getTvgId(), zoneId));
        if (saved) publish(onUpdate);
        return saved;
    }

    private synchronized boolean saveShared(List<Epg> days) {
        if (days.isEmpty() || !canLoad()) return false;
        if (days.get(0).isXml()) channel.setXmlData(days, false);
        else channel.setData(days.get(0));
        return true;
    }

    private void publish(Runnable onUpdate) {
        if (onUpdate != null && canLoad()) onUpdate.run();
    }

    private boolean hasDay(String date) {
        return channel.getDataList().stream().anyMatch(epg -> epg.equal(date));
    }

    private boolean needsDay(LocalDate day) {
        return !hasDay(day.format(Formatters.DATE));
    }

    private String successKey() {
        return source + '\n' + channel.getTvgId() + '\n' + channel.getName();
    }

    /** Interruptible yield; false when cancelled/interrupted. */
    private boolean pause(long ms) {
        if (!canLoad()) return false;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return canLoad();
    }

    private boolean canLoad() {
        return !cancelled && !Thread.currentThread().isInterrupted();
    }

    private boolean canLoadUntil(long deadline) {
        return canLoad() && (deadline == Long.MAX_VALUE || deadline - System.nanoTime() > 0);
    }

    private String read(String url, long deadline) {
        // First network fetch of an async load yields to channel
        // startup (see ASYNC_DELAY_MS); cached days never reach
        // here, so a fully cached guide is not delayed.
        if (async && !delayed) {
            delayed = true;
            if (!pause(ASYNC_DELAY_MS)) return "";
            // The yield must not eat the request budget.
            if (deadline != Long.MAX_VALUE) deadline += TimeUnit.MILLISECONDS.toNanos(ASYNC_DELAY_MS);
        }
        Call request = OkHttp.newCall(url);
        request.timeout().deadlineNanoTime(deadline);
        synchronized (this) {
            if (!canLoad()) return "";
            call = request;
        }
        try (Response response = request.execute()) {
            if (response.isSuccessful()) return response.body().string();
            Log.w(TAG, "EPG request returned HTTP " + response.code());
            return "";
        } catch (IOException e) {
            if (canLoad()) Log.w(TAG, "EPG request failed", e);
            return "";
        } finally {
            synchronized (this) {
                call = null;
            }
        }
    }
}
