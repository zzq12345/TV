package com.fongmi.android.tv.model;

import android.util.Log;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import androidx.media3.common.C;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.api.LiveApi;
import com.fongmi.android.tv.api.loader.EpgLoader;
import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.Epg;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.playback.PlaybackResult;
import com.fongmi.android.tv.playback.live.LiveDataSource;
import com.fongmi.android.tv.playback.live.LivePlayRequest;
import com.fongmi.android.tv.playback.live.LivePlaybackController;
import com.fongmi.android.tv.playback.live.LivePlaybackHost;
import com.fongmi.android.tv.playback.live.LivePlaybackState;
import com.fongmi.android.tv.utils.Notify;

import java.time.ZoneId;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

public class LiveViewModel extends ViewModel implements LiveDataSource {

    private static final String TAG = LiveViewModel.class.getSimpleName();

    private final MutableLiveData<PlaybackResult<LivePlayRequest>> playback;
    private final MutableLiveData<String> error;
    private final MutableLiveData<Boolean> xml;
    private final MutableLiveData<Live> live;
    private final MutableLiveData<Epg> epg;

    private final ViewModelTaskRunner<TaskType> tasks;
    private final LivePlaybackState playbackState;
    private EpgLoader epgLoader;
    private volatile ZoneId zoneId;

    public LiveViewModel() {
        this.epg = new MutableLiveData<>();
        this.xml = new MutableLiveData<>();
        this.live = new MutableLiveData<>();
        this.error = new MutableLiveData<>();
        this.playback = new MutableLiveData<>();
        this.playbackState = new LivePlaybackState();
        this.tasks = new ViewModelTaskRunner<>(TaskType.class);
        this.zoneId = ZoneId.systemDefault();
    }

    public LiveData<PlaybackResult<LivePlayRequest>> playback() {
        return playback;
    }

    public LiveData<String> error() {
        return error;
    }

    public LiveData<Boolean> xml() {
        return xml;
    }

    public LiveData<Epg> epg() {
        return epg;
    }

    public LiveData<Live> live() {
        return live;
    }

    public ZoneId getZoneId() {
        return zoneId;
    }

    public LivePlaybackController createPlaybackController(LivePlaybackHost host) {
        return new LivePlaybackController(host, this, playbackState);
    }

    public void parse(Live item) {
        cancelEpg();
        error.setValue(null);
        execute(TaskType.LIVE, () -> {
            LiveApi.parse(item);
            return item;
        }, result -> {
            setTimeZone(result);
            live.postValue(result);
        }, this::handleParseError);
    }

    public void parseXml(Live item) {
        // Large pool, like per-channel EPG: a full XMLTV download
        // + parse is background guide work and must not occupy a
        // shared-pool slot the zap URL resolve queues on.
        // It also starts a few seconds late: parseXml fires from
        // onLiveParsed at the same moment the first channel is
        // auto-selected, so the (often multi-MB) guide download
        // and parse competed with first picture for bandwidth and
        // CPU. The guide simply lands a little later; a re-parse
        // cancels the pending one via the task runner, and the
        // timeout grows by the delay so the budget is unchanged.
        long delayMs = 4_000;
        tasks.executeLarge(TaskType.XML, TaskType.XML.timeout + delayMs,
                () -> {
                    Thread.sleep(delayMs);
                    return LiveApi.parseXml(item);
                }, xml::postValue, error -> xml.postValue(false));
    }

    public void getEpg(Channel item) {
        ZoneId zone = zoneId;
        if (epgLoader != null && epgLoader.matches(item, zone)) {
            epg.setValue(epgLoader.getGuide());
            return;
        }
        cancelEpg();
        EpgLoader loader = new EpgLoader(item, zone);
        epgLoader = loader;
        Epg cached = loader.getGuide();
        loadEpg(loader);
        epg.setValue(cached);
    }

    private void loadEpg(EpgLoader loader) {
        Runnable publish = () -> publishEpg(loader);
        // Large pool, not the shared one: EPG loads on every zap
        // and must not queue the zap's own URL resolve behind a
        // slow guide fetch/parse. EpgLoader itself also drops to
        // background thread priority while it runs.
        tasks.executeLarge(TaskType.EPG, TaskType.EPG.timeout, () -> {
            loader.load(() -> App.post(publish, 0));
            return loader;
        }, result -> App.post(() -> finishEpg(result)), error -> onEpgError(loader, error));
    }

    private void onEpgError(EpgLoader loader, Throwable error) {
        Log.w(TAG, "EPG loading failed", error);
        App.post(() -> finishEpg(loader));
    }

    public void cancelEpg() {
        if (epgLoader == null) return;
        epgLoader.cancel();
        epgLoader = null;
        tasks.cancel(TaskType.EPG);
    }

    private void publishEpg(EpgLoader loader) {
        if (epgLoader == loader) epg.setValue(loader.getGuide());
    }

    private void finishEpg(EpgLoader loader) {
        if (epgLoader == loader) epgLoader = null;
    }

    @Override
    public void getUrl(LivePlayRequest request) {
        execute(TaskType.URL, () -> getUrlResult(request), result -> postUrl(request, result), error -> handleUrlError(request, error));
    }

    @Override
    public void cancelUrl() {
        tasks.cancel(TaskType.URL);
    }

    private Result getUrlResult(LivePlayRequest request) throws Exception {
        return request.isCatchup() ? LiveApi.getUrl(request.getChannel(), request.getCatchupData()) : LiveApi.getUrl(request.getChannel());
    }

    private void postUrl(LivePlayRequest request, Result result) {
        if (request.getPosition() != C.TIME_UNSET) result.setPosition(request.getPosition());
        playback.postValue(new PlaybackResult<>(request, result));
    }

    private void handleParseError(Throwable t) {
        String message = Notify.getError(t);
        if (message != null) error.postValue(message);
        else live.postValue(new Live());
    }

    private void handleUrlError(LivePlayRequest request, Throwable t) {
        String message = Notify.getError(t);
        if (message != null) postUrl(request, Result.error(message));
        else postUrl(request, new Result());
    }

    private void setTimeZone(Live live) {
        this.zoneId = live.getZoneId();
    }

    private <T> void execute(TaskType type, Callable<T> callable, Consumer<T> onSuccess, Consumer<Throwable> onError) {
        tasks.execute(type, type.timeout, callable, onSuccess, onError);
    }

    @Override
    protected void onCleared() {
        cancelEpg();
        tasks.cancelAll();
        playbackState.reset();
    }

    private enum TaskType {

        LIVE(Constant.TIMEOUT_LIVE),
        EPG(0),
        XML(Constant.TIMEOUT_XML),
        URL(Constant.TIMEOUT_PARSE_LIVE);

        final long timeout;

        TaskType(long timeout) {
            this.timeout = timeout;
        }
    }
}
