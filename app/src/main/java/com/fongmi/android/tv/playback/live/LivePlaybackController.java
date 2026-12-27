package com.fongmi.android.tv.playback.live;

import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaMetadata;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.Epg;
import com.fongmi.android.tv.bean.EpgData;
import com.fongmi.android.tv.bean.Group;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.playback.PlaybackResult;
import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.nativeplayer.NativeLiveRoute;
import com.fongmi.android.tv.setting.LiveSetting;
import com.fongmi.android.tv.utils.ResUtil;

public class LivePlaybackController {

    private final LivePlaybackHost host;
    private final LiveDataSource dataSource;
    private final LivePlaybackState state;
    // Auto line-switch budget: on error the controller silently
    // tries the next line, and a channel with many dead lines
    // used to walk every one of them at a full startup timeout
    // each -- the ten-plus spinner rounds. Cap consecutive auto
    // switches in one burst; after that the error stays on
    // screen and the user can zap or switch line manually. A
    // manual channel select resets the burst, and so does a
    // quiet period (a channel that played fine for a while and
    // then errors gets its auto switches back).
    private static final int MAX_AUTO_LINE_SWITCHES = 3;
    private static final long AUTO_SWITCH_BURST_WINDOW_MS = 60_000;
    // A pending URL resolve is bounded by the task timeout (10s);
    // past this the pending request is stale (its result was lost
    // or dropped) and must not block error handling / refresh
    // forever -- clear it and proceed instead of卡死 on spinner.
    private static final long PENDING_STALE_MS = 11_000;

    private boolean clearStalePending() {
        if (state.getPendingRequest() == null) return false;
        if (android.os.SystemClock.elapsedRealtime() - state.getPendingSinceMs() <= PENDING_STALE_MS) return false;
        dataSource.cancelUrl();
        state.clearPending();
        return true;
    }

    // A fresh pending resolve legitimately deduplicates error
    // handling (its result will start playback or fail into the
    // fallback), so refreshAfterError/playbackError return early
    // instead of issuing a duplicate resolve that would cancel and
    // restart the in-flight one. But if that result is ever lost
    // (task cancelled without a callback, result dropped), the
    // early return used to swallow the error with nothing left to
    // re-drive it -- spinner until the user zapped. Arm a one-shot
    // recheck at the stale deadline: if the same request is still
    // pending then, clear it and run the deferred action.
    private LivePlayRequest pendingRecheckRequest;
    private String pendingRecheckError;

    private void armPendingRecheck(@Nullable String errorMsg) {
        LivePlayRequest pending = state.getPendingRequest();
        if (pending == null) return;
        if (errorMsg != null) pendingRecheckError = errorMsg;
        if (pendingRecheckRequest == pending) return;
        pendingRecheckRequest = pending;
        long delay = PENDING_STALE_MS + 100 - (android.os.SystemClock.elapsedRealtime() - state.getPendingSinceMs());
        App.post(() -> {
            if (pendingRecheckRequest != pending) return;
            pendingRecheckRequest = null;
            if (state.getPendingRequest() != pending) return;
            if (!clearStalePending()) return;
            android.util.Log.w("TV-Playback", "event=pendingStaleRecheck");
            String msg = pendingRecheckError;
            pendingRecheckError = null;
            if (msg != null) playbackError(msg);
            else refresh(true);
        }, Math.max(100, delay));
    }
    private int autoLineSwitches;
    private long lastAutoLineSwitchMs;

    public LivePlaybackController(LivePlaybackHost host, LiveDataSource dataSource, LivePlaybackState state) {
        this.host = host;
        this.dataSource = dataSource;
        this.state = state;
    }

    // Deferred keep-position save: setKeep writes Room on the
    // calling (main) thread, and it sat in front of every zap's
    // URL resolve. Coalesce through one Runnable (App.post
    // replaces the pending copy, so rapid zapping saves only the
    // final channel) and run it after first picture; reset()
    // flushes so leaving live never loses the position.
    private Channel pendingKeepChannel;
    private final Runnable saveKeep = () -> {
        Channel channel = pendingKeepChannel;
        pendingKeepChannel = null;
        // Imported channels can reach selection without a group
        // back-reference; setKeep dereferences getGroup(), so a
        // group-less channel crashed ~2s after first selection.
        if (channel != null && channel.getGroup() != null) LiveConfig.get().setKeep(channel);
    };

    private void scheduleKeep(Channel channel) {
        pendingKeepChannel = channel;
        App.post(saveKeep, 2_000);
    }

    private void flushKeep() {
        App.removeCallbacks(saveKeep);
        saveKeep.run();
    }

    public void reset() {
        flushKeep();
        dataSource.cancelUrl();
        pendingRecheckRequest = null;
        pendingRecheckError = null;
        state.reset();
    }

    public void selectGroup(Group group) {
        state.setGroup(group);
        host.renderGroupSelection(group);
        host.renderGroupChannels(group);
    }

    public void selectChannel(Channel channel) {
        if (channel == null) return;
        autoLineSwitches = 0;
        LivePlayRequest activeRequest = state.getActiveRequest();
        boolean restore = activeRequest != null && activeRequest.matches(channel);
        state.setChannel(channel);
        skipDemotedLines(channel);
        // Submit the URL resolve before rendering the selection:
        // render does EPG lookup, artwork and adapter work on the
        // main thread, and every millisecond of it used to delay
        // the resolve submission behind it. Both still complete in
        // this same main-thread call, so the UI is updated before
        // the next frame and before any async result can land.
        if (restore) {
            host.renderChannelSelection(channel);
            restorePlaybackIfNeeded();
        } else {
            requestLive(false);
            host.renderChannelSelection(channel);
        }
    }

    /**
     * Failure learning, line level: a line that timed out on Exo
     * repeatedly (NativeLiveRoute demotion) is skipped on channel
     * select in favour of the next candidate, and a failed
     * unproved line yields to a line that already pictured.
     * Manual line switches
     * do not skip -- the user explicitly picked that line. If every
     * line is demoted the original line is kept (candidates are
     * still tried; demotion only reorders priority).
     */
    private void skipDemotedLines(Channel channel) {
        int size = channel.getUrls().size();
        // A remembered line index can outlive the playlist it came
        // from (re-imported m3u with fewer lines); getCurrent()
        // would index past the end on first selection.
        if (size > 0 && channel.getIndex() >= size) channel.setIndex(size - 1);
        if (size <= 1 || channel.getDrm() != null) return;
        for (int i = 0; i < size - 1; i++) {
            if (!NativeLiveRoute.isDemoted(channel.getCurrent(), NativeLiveRoute.ENGINE_EXO)) break;
            channel.switchLine(true);
        }
        // Line learning, the positive direction: the current line
        // is unproved and has failed before, while another line of
        // this channel already pictured (any engine) -- start on
        // the proved line instead of re-rolling the failed one.
        // A proved current line, or an unproved one with no
        // failure record, keeps the viewer's line order.
        if (NativeLiveRoute.verifiedEngineForUrl(channel.getCurrent()) != null) return;
        boolean currentFailed = NativeLiveRoute.hasFailure(channel.getCurrent(), NativeLiveRoute.ENGINE_EXO)
                || NativeLiveRoute.hasFailure(channel.getCurrent(), NativeLiveRoute.ENGINE_NATIVE);
        if (!currentFailed) return;
        for (int i = 0; i < size; i++) {
            if (i == channel.getIndex()) continue;
            String line = channel.getUrls().get(i);
            String url = line == null ? "" : line.split("\\$")[0];
            if (NativeLiveRoute.verifiedEngineForUrl(url) != null) {
                channel.setIndex(i);
                return;
            }
        }
    }

    public boolean selectEpg(EpgData data) {
        return selectEpg(data, C.TIME_UNSET);
    }

    public boolean selectEpg(EpgData data, long startPositionMs) {
        Channel channel = state.getChannel();
        if (channel == null || data == null || !data.isValidRange()) return false;
        LivePlayRequest active = state.getActiveRequest();
        if (shouldResumeLive(channel, data, active)) {
            if (active.isCatchup() && !requestLive(false)) return false;
            host.renderEpgSelection(data);
            host.hideProgramGuide();
            return true;
        }
        if (!data.isSelected()) {
            if (!channel.hasCatchup() && !channel.isRtsp()) return false;
            host.renderEpgSelection(data);
            startPositionMs = C.TIME_UNSET;
        }
        return requestPlayback(LivePlayRequest.catchup(channel, data, startPositionMs), false, false);
    }

    private boolean shouldResumeLive(Channel channel, EpgData data, @Nullable LivePlayRequest active) {
        return data.isInRange() && active != null && active.matches(channel) && (active.isCatchup() || active == state.getPendingRequest());
    }

    public void onPlaybackResult(PlaybackResult<LivePlayRequest> playback) {
        if (playback == null || cannotApply(playback)) return;
        applyPlaybackResult(playback.result(), playback.request());
    }

    private void applyPlaybackResult(Result result, LivePlayRequest request) {
        String realUrl = result.getRealUrl();
        if (result.hasMsg() || TextUtils.isEmpty(realUrl)) failPlayback(result.getMsg());
        else if (Source.isPush(result.getUrl().v())) redirectPush(result.getUrl().v());
        else startResolvedPlayback(result, request, realUrl);
    }

    public void redirectPush(String url) {
        String target = url == null ? "" : url.substring("push://".length());
        dataSource.cancelUrl();
        state.clearPlayback();
        host.stopPlaybackForRefresh();
        if (target.isEmpty()) playbackError(ResUtil.getString(R.string.error_play_url));
        else host.openPush(target);
    }

    private void startResolvedPlayback(Result result, LivePlayRequest request, String realUrl) {
        long position = result.hasPosition() ? result.getPosition() : request.getPosition();
        state.setPlayingRequest(request, realUrl);
        // Build the metadata for the start call, but publish it
        // after: publishing first ran the EPG sort and a
        // setMetadata/replaceMediaItem against the OLD item, all
        // serially in front of engine start, for an item the start
        // immediately replaced. After start the same metadata is
        // already on the item, so publish is UI text only.
        MediaMetadata metadata = buildAndStorePlaybackMetadata(getEpgData(request));
        host.startPlayback(result, position, metadata);
        host.renderPlaybackMetadata(metadata);
    }

    private void failPlayback(String msg) {
        state.clearPlayback();
        host.stopPlaybackForRefresh();
        playbackError(msg);
    }

    public void playbackError(String msg) {
        clearStalePending();
        if (state.getPendingRequest() != null) {
            armPendingRecheck(msg);
            return;
        }
        pendingRecheckError = null;
        host.resetPlaybackForError(msg);
        fallbackAfterError();
    }

    public void playbackEnded() {
        clearStalePending();
        if (state.getPendingRequest() != null) return;
        if (host.isPlayerLive()) playNextProgram();
        else nextChannel();
    }

    public void onEpgChanged(@Nullable EpgData data) {
        if (state.getChannel() != null && state.getPendingRequest() == null) publishPlaybackMetadata(data);
    }

    @Nullable
    public EpgData getGuideSelection(@Nullable EpgData current) {
        LivePlayRequest request = state.getActiveRequest();
        return request != null && request.isCatchup() && request.matches(state.getChannel()) ? request.getCatchupData() : current;
    }

    public void refresh() {
        refresh(false);
    }

    public boolean refreshAfterError() {
        clearStalePending();
        if (state.getPendingRequest() != null) {
            // Not a blind "true": the in-flight resolve owns this
            // recovery, and the recheck guarantees it is re-driven
            // if its result never arrives.
            armPendingRecheck(null);
            return true;
        }
        return refresh(true);
    }

    private boolean refresh(boolean retry) {
        Channel channel = state.getChannel();
        if (channel == null) return false;
        LivePlayRequest request = state.getActiveRequest();
        if (request != null && request.isCatchup() && request.getCatchupData().isValidRange() && request.matches(channel)) {
            long position = host.getPlayerPosition();
            long startPositionMs = host.hasPlaybackSession() && position != C.TIME_UNSET ? position : request.getPosition();
            return requestPlayback(LivePlayRequest.catchup(channel, request.getCatchupData(), startPositionMs), true, retry);
        }
        return requestLive(retry);
    }

    public void onPlaybackServiceReady() {
        host.restorePlaybackKey(state.getPlaybackKey());
        syncPlaybackMetadata();
        if (restorePlaybackIfNeeded()) return;
        LivePlayRequest request = state.getActiveRequest();
        if (state.getChannel() != null && (request == null || !request.matches(state.getChannel()))) requestLive(false);
    }

    private void syncPlaybackMetadata() {
        MediaMetadata metadata = state.getPlaybackMetadata();
        if (metadata != null) host.renderPlaybackMetadata(metadata);
    }

    private boolean restorePlaybackIfNeeded() {
        clearStalePending();
        if (state.getPendingRequest() != null) return false;
        LivePlayRequest request = state.getPlayingRequest();
        if (request == null || !request.matches(state.getChannel()) || host.hasPlaybackSession()) return false;
        refresh();
        return true;
    }

    public void prevChannel() {
        moveChannel(-1);
    }

    public void nextChannel() {
        moveChannel(1);
    }

    public void prevLine() {
        autoLineSwitches = 0;
        switchLine(false, true);
    }

    public void nextLine(boolean show) {
        // Manual line switch (remote / line button), same as
        // prevLine: the user took over, so the auto-switch burst
        // budget starts fresh. Auto fallback calls switchLine
        // directly and keeps counting against the burst.
        autoLineSwitches = 0;
        switchLine(true, show);
    }

    private void switchLine(boolean next, boolean show) {
        Channel channel = state.getChannel();
        if (channel == null || channel.isOnly()) return;
        channel.switchLine(next);
        // Resolve first, render second (see selectChannel).
        requestLive(false);
        host.renderLineSelection(channel, show);
    }

    private void moveChannel(int delta) {
        Group group = state.getGroup();
        if (group == null || group.isEmpty()) return;
        int size = group.getChannel().size();
        int position = group.getPosition() + delta;
        boolean limit = position < 0 || position >= size;
        if (LiveSetting.isAcross() && limit) moveGroup(delta);
        else group.setPosition(limit ? wrap(position, size) : position);
        group = state.getGroup();
        if (group != null && !group.isEmpty()) selectChannel(group.current());
    }

    private void moveGroup(int delta) {
        int count = host.getGroupCount();
        if (count <= 1) return;
        Group current = state.getGroup();
        int position = host.getGroupPosition();
        for (int i = 0; i < count; i++) {
            position = wrap(position + delta, count);
            Group target = host.getGroup(position);
            if (target == null) continue;
            if (target.equals(current)) return;
            if (target.skip() || target.isEmpty()) continue;
            state.setGroup(target);
            host.renderGroupSelection(target);
            host.renderGroupChannels(target);
            target.setPosition(delta > 0 ? 0 : target.getChannel().size() - 1);
            return;
        }
    }

    private int wrap(int position, int size) {
        return ((position % size) + size) % size;
    }

    private void fallbackAfterError() {
        Channel channel = state.getChannel();
        if (!LiveSetting.isChange() || channel == null || channel.getUrls().isEmpty()) return;
        // MPD/DRM keep the exact old fallback (no wrap, no silent
        // reconnect): the N1 MPD path must not change.
        String current = channel.getCurrent();
        if (current == null) current = "";
        int query = current.indexOf('?');
        String path = (query >= 0 ? current.substring(0, query) : current).toLowerCase(java.util.Locale.ROOT);
        if ((channel.getDrm() != null || path.endsWith(".mpd")) && channel.isLast()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastAutoLineSwitchMs >= AUTO_SWITCH_BURST_WINDOW_MS) autoLineSwitches = 0;
        if (autoLineSwitches >= MAX_AUTO_LINE_SWITCHES) return;
        if (channel.isOnly()) {
            // Single line: no candidate to switch to, so one silent
            // reconnect (re-resolve + restart) before the error card
            // stays. Startup timeouts reach here without the refresh
            // attempt that REFRESH-class errors already get. Once
            // per burst window only -- a dead single line must not
            // loop; the quiet-period reset above re-arms it for a
            // channel that played fine and later dropped.
            if (autoLineSwitches >= 1) return;
            autoLineSwitches++;
            lastAutoLineSwitchMs = now;
            refresh();
            return;
        }
        autoLineSwitches++;
        lastAutoLineSwitchMs = now;
        // No isLast stop: starting from the last line (manual pick
        // or remembered line) used to show the error card with the
        // earlier lines untried. switchLine wraps, and the burst
        // cap above is what bounds the walk -- candidates are
        // tried first, error card only after the burst is spent.
        switchLine(true, true);
    }

    private void playNextProgram() {
        Channel channel = state.getChannel();
        if (channel == null) return;
        EpgData data = getNextEpgData(channel);
        if (data != null && selectEpg(data)) return;
        data = getCurrentEpgData(channel);
        if (data != null) host.renderEpgSelection(data);
        refresh();
    }

    private boolean requestLive(boolean retry) {
        Channel channel = state.getChannel();
        if (channel == null) return false;
        scheduleKeep(channel);
        return requestPlayback(LivePlayRequest.live(channel, C.TIME_UNSET), true, retry);
    }

    private boolean requestPlayback(LivePlayRequest request, boolean showProgress, boolean retry) {
        if (!host.isPlaybackServiceReady()) return false;
        state.setPendingRequest(request);
        // A new resolve supersedes any error deferred behind the
        // previous pending request; keeping it would make this
        // request's stale recheck replay the old error (reset +
        // next line) instead of re-driving the resolve.
        pendingRecheckError = null;
        host.preparePlaybackForRefresh(retry);
        if (request.isCatchup()) host.hideProgramGuide();
        if (showProgress) host.showProgress();
        try {
            dataSource.getUrl(request);
        } catch (Exception e) {
            // Never leave a pending request with no task behind it.
            state.clearPending();
            return false;
        }
        // Arm the stale recheck at creation, not only when an
        // error/refresh happens to arrive while pending: a lost
        // result otherwise left playbackEnded / service-ready /
        // a plain zap with a pending request nothing re-drove --
        // spinner until the user zapped again. A result that
        // arrives normally clears/changes the pending request and
        // the recheck no-ops.
        armPendingRecheck(null);
        return true;
    }

    private EpgData getEpgData(LivePlayRequest request) {
        return request.isCatchup() ? request.getCatchupData() : getCurrentEpgData(request.getChannel());
    }

    @Nullable
    private EpgData getNextEpgData(Channel channel) {
        LivePlayRequest request = state.getPlayingRequest();
        if (request == null || !request.isCatchup() || !request.matches(channel)) return null;
        Epg epg = channel.getGuide(host.getZoneId());
        int position = epg.getList().indexOf(request.getCatchupData()) + 1;
        return position > 0 && position <= epg.getInRange() ? epg.getList().get(position) : null;
    }

    @Nullable
    private EpgData getCurrentEpgData(Channel channel) {
        return channel == null ? null : channel.getData(host.getZoneId()).getCurrent();
    }

    private MediaMetadata publishPlaybackMetadata(@Nullable EpgData liveData) {
        MediaMetadata metadata = buildAndStorePlaybackMetadata(liveData);
        host.renderPlaybackMetadata(metadata);
        return metadata;
    }

    private MediaMetadata buildAndStorePlaybackMetadata(@Nullable EpgData liveData) {
        LivePlayRequest request = state.getActiveRequest();
        boolean catchup = request != null && request.isCatchup();
        Channel channel = request == null ? state.getChannel() : request.getChannel();
        EpgData data = catchup ? request.getCatchupData() : liveData;
        int mediaType = catchup ? MediaMetadata.MEDIA_TYPE_VIDEO : MediaMetadata.MEDIA_TYPE_TV_CHANNEL;
        MediaMetadata metadata = buildPlaybackMetadata(channel, data).buildUpon().setMediaType(mediaType).build();
        state.setPlaybackMetadata(metadata);
        return metadata;
    }

    private MediaMetadata buildPlaybackMetadata(Channel channel, EpgData data) {
        String title = channel == null ? "" : channel.getShow();
        String logo = channel == null ? "" : channel.getLogo();
        return MediaItemFactory.buildLiveMetadata(title, data, logo);
    }

    private boolean cannotApply(PlaybackResult<LivePlayRequest> playback) {
        LivePlayRequest pending = state.getPendingRequest();
        LivePlayRequest request = playback.request();
        return pending == null || request == null || playback.result() == null
                || pending != request || !request.matches(state.getChannel());
    }
}
