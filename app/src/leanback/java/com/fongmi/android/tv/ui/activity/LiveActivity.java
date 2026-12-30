package com.fongmi.android.tv.ui.activity;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.leanback.widget.OnChildViewHolderSelectedListener;
import androidx.lifecycle.ViewModelProvider;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.ui.PlayerSeekView;
import androidx.media3.ui.PlayerView;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.bumptech.glide.request.transition.Transition;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Epg;
import com.fongmi.android.tv.bean.EpgData;
import com.fongmi.android.tv.bean.Group;
import com.fongmi.android.tv.bean.Keep;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.databinding.ActivityLiveBinding;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.impl.ConfigListener;
import com.fongmi.android.tv.impl.CustomTarget;
import com.fongmi.android.tv.impl.LiveListener;
import com.fongmi.android.tv.impl.PassListener;
import com.fongmi.android.tv.model.LiveViewModel;
import com.fongmi.android.tv.playback.PlaybackAction;
import com.fongmi.android.tv.playback.PlaybackReset;
import com.fongmi.android.tv.playback.PlaybackResult;
import com.fongmi.android.tv.playback.live.LivePlayRequest;
import com.fongmi.android.tv.playback.live.LivePlaybackController;
import com.fongmi.android.tv.playback.live.LivePlaybackHost;
import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.service.PlaybackService;
import com.fongmi.android.tv.setting.CustomSetting;
import com.fongmi.android.tv.setting.LiveSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.ui.adapter.ChannelAdapter;
import com.fongmi.android.tv.ui.custom.TranslateLanguageMenu;
import com.fongmi.android.tv.ui.adapter.EpgDataAdapter;
import com.fongmi.android.tv.ui.adapter.GroupAdapter;
import com.fongmi.android.tv.ui.custom.LiveInput;
import com.fongmi.android.tv.ui.custom.CustomLiveListView;
import com.fongmi.android.tv.ui.dialog.HistoryDialog;
import com.fongmi.android.tv.ui.dialog.LiveDialog;
import com.fongmi.android.tv.ui.dialog.PassDialog;
import com.fongmi.android.tv.ui.dialog.PlayerEngineDialog;
import com.fongmi.android.tv.ui.dialog.DecoderSettingDialog;
import com.fongmi.android.tv.ui.dialog.SpeedSettingDialog;
import com.fongmi.android.tv.ui.dialog.TrackDialog;
import com.fongmi.android.tv.utils.Clock;
import com.fongmi.android.tv.utils.EpgLayout;
import com.fongmi.android.tv.utils.ImgUtil;
import com.fongmi.android.tv.utils.KeyUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Traffic;
import com.fongmi.android.tv.utils.Util;

import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

public class LiveActivity extends PlaybackActivity implements GroupAdapter.OnClickListener, ChannelAdapter.OnClickListener, EpgDataAdapter.OnClickListener, LiveInput.Listener, CustomLiveListView.Callback, PassListener, ConfigListener, LiveListener, LivePlaybackHost {

    private ActivityLiveBinding mBinding;
    private LiveViewModel mViewModel;
    private LivePlaybackController mLive;
    private GroupAdapter mGroupAdapter;
    private ChannelAdapter mChannelAdapter;
    private EpgDataAdapter mEpgDataAdapter;
    private LiveInput mInput;
    private Clock mClock;
    private View mOldView;
    private View mFocus2;
    private Runnable mR0;
    private Runnable mR1;
    private Runnable mR2;
    private Runnable mR3;
    private Runnable mR4;
    private List<Group> mHides;
    private Group mGroup;
    private Channel mChannel;
    private String mPlaybackKey;
    private int count;
    private TextView mDisplayOverlay;
    private TextView mDisplayProgressOverlay;
    private Runnable mDisplayRunnable;
    private Runnable mWarm;
    private Channel mWarmChannel;
    private boolean mDisplayActive;

    public static void start(Context context) {
        context.startActivity(new Intent(context, LiveActivity.class).putExtra("empty", LiveConfig.isEmpty()));
    }

    private boolean isEmpty() {
        return getIntent().getBooleanExtra("empty", true);
    }

    private Group getKeep() {
        return mGroupAdapter.get(0);
    }

    private boolean hasKeep() {
        return mGroupAdapter.getItemCount() > 0 && getKeep().isKeep();
    }

    private Live getHome() {
        return LiveConfig.get().getHome();
    }

    @Override
    protected boolean customWall() {
        return false;
    }

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivityLiveBinding.inflate(getLayoutInflater());
    }

    @Override
    protected PlaybackService.NavigationCallback getNavigationCallback() {
        return mNavigationCallback;
    }

    @Override
    protected String getPlaybackKey() {
        return mPlaybackKey;
    }

    @Override
    protected PlayerView getPlayerView() {
        return mBinding.player;
    }

    @Override
    protected PlayerSeekView getSeekView() {
        return mBinding.control.seek;
    }

    @Override
    protected void onServiceConnected() {
        mLive.onPlaybackServiceReady();
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        super.initView(savedInstanceState);
        mClock = Clock.create(mBinding.widget.clock);
        mInput = LiveInput.create(this, this);
        mHides = new ArrayList<>();
        mR0 = this::setSelected;
        mR1 = this::hideControl;
        mR2 = this::setTraffic;
        mR3 = this::hideInfo;
        mR4 = this::hideUI;
        mDisplayRunnable = this::updateDisplayOverlay;
        mWarm = this::warmNeighborsNow;
        createDisplayOverlay();
        setRecyclerView();
        setVideoView();
        setViewModel();
        checkLive();
    }

    @Override
    @SuppressLint("ClickableViewAccessibility")
    protected void initEvent() {
        mBinding.group.setListener(this);
        mBinding.channel.setListener(this);
        mBinding.epgData.setListener(this);
        mBinding.control.action.text.setOnClickListener(this::onTrack);
        mBinding.control.action.translate.setOnClickListener(view -> onTranslateToggle());
        mBinding.control.action.translateLanguage.setOnClickListener(view -> TranslateLanguageMenu.show(this, player(), this::updateTranslateButton));
        mBinding.control.action.translateLanguage.setUpListener(() -> TranslateLanguageMenu.cycle(player(), -1, this::updateTranslateButton));
        mBinding.control.action.translateLanguage.setDownListener(() -> TranslateLanguageMenu.cycle(player(), 1, this::updateTranslateButton));
        mBinding.control.action.audio.setOnClickListener(this::onTrack);
        mBinding.control.action.video.setOnClickListener(this::onTrack);
        mBinding.control.action.home.setOnClickListener(view -> onHome());
        mBinding.control.action.line.setOnClickListener(view -> onLine());
        mBinding.control.action.scale.setOnClickListener(view -> onScale());
        mBinding.control.action.speed.setOnClickListener(view -> onSpeed());
        mBinding.control.action.speed.setUpListener(this::onSpeedAdd);
        mBinding.control.action.speed.setDownListener(this::onSpeedSub);
        mBinding.control.action.config.setOnClickListener(view -> onConfig());
        mBinding.control.action.playPause.setOnClickListener(view -> onAction());
        mBinding.control.action.invert.setOnClickListener(view -> onInvert());
        mBinding.control.action.across.setOnClickListener(view -> onAcross());
        mBinding.control.action.change.setOnClickListener(view -> onChange());
        mBinding.control.action.player.setOnClickListener(view -> onPlayer());
        mBinding.control.action.decoder.setOnClickListener(view -> onDecoder());
        mBinding.control.action.speed.setOnLongClickListener(view -> onSpeedLong());
        mBinding.video.setOnTouchListener((view, event) -> mInput.onTouchEvent(event));
        mBinding.group.addOnChildViewHolderSelectedListener(new OnChildViewHolderSelectedListener() {
            @Override
            public void onChildViewHolderSelected(@NonNull RecyclerView parent, @Nullable RecyclerView.ViewHolder child, int position, int subposition) {
                // position is NO_POSITION (-1) when the selection
                // is cleared by a reset/import; get(-1) crashed.
                if (position >= 0 && position < mGroupAdapter.getItemCount()) onChildSelected(child, mGroup = mGroupAdapter.get(position));
            }
        });
    }

    private void setRecyclerView() {
        mBinding.group.setItemAnimator(null);
        mBinding.channel.setItemAnimator(null);
        mBinding.epgData.setItemAnimator(null);
        mBinding.group.setAdapter(mGroupAdapter = new GroupAdapter(this));
        mBinding.channel.setAdapter(mChannelAdapter = new ChannelAdapter(this));
        mBinding.epgData.setAdapter(mEpgDataAdapter = new EpgDataAdapter(this));
    }

    private void setVideoView() {
        setScale(LiveSetting.getScale());
        setSeekNextFocusDown(R.id.config);
        setActionFocusBoundary(mBinding.control.action.getRoot());
        PlayerEngineDialog.setText(mBinding.control.action.player);
        mBinding.control.action.invert.setSelected(LiveSetting.isInvert());
        mBinding.control.action.across.setSelected(LiveSetting.isAcross());
        mBinding.control.action.change.setSelected(LiveSetting.isChange());
    }

    private void setPlaybackMode() {
        if (isWebPlaybackActive()) return;
        PlaybackAction.setPlaybackMode(player(), mBinding.control.action.player);
    }

    private void setScale(int scale) {
        LiveSetting.putScale(scale);
        mBinding.player.setResizeMode(PlayerSetting.getScaleMode(scale));
        mBinding.control.action.scale.setText(ResUtil.getStringArray(R.array.select_scale)[scale]);
    }

    private void setViewModel() {
        mViewModel = new ViewModelProvider(this).get(LiveViewModel.class);
        mLive = mViewModel.createPlaybackController(this);
        observeWhenServiceReady(mViewModel.playback(), this::onPlaybackObserved);
        observeWhenServiceReady(mViewModel.error(), this::onLoadErrorObserved);
        observeForever(mViewModel.epg(), this::onEpgLoaded);
        mViewModel.live().observe(this, this::onLiveParsed);
        mViewModel.xml().observe(this, this::onXmlParsed);
    }

    private void onLiveParsed(Live live) {
        mViewModel.parseXml(live);
        setGroup(live);
        setWidth(live);
    }

    private void onPlaybackObserved(PlaybackResult<LivePlayRequest> result) {
        mLive.onPlaybackResult(result);
    }

    private void onLoadErrorObserved(String msg) {
        if (msg == null || msg.isEmpty()) return;
        resetPlaybackForError(msg);
    }

    private void checkLive() {
        if (isEmpty()) LiveConfig.get().init().load(getCallback());
        else getLive();
    }

    private Callback getCallback() {
        return new Callback() {
            @Override
            public void success() {
                getLive();
            }

            @Override
            public void error(String msg) {
                Notify.show(msg);
            }
        };
    }

    private void getLive() {
        mBinding.control.action.home.setText(LiveConfig.isOnly() ? getString(R.string.live_refresh) : getHome().getName());
        mViewModel.parse(getHome());
        showProgress();
    }

    private void setGroup(Live live) {
        List<Group> items = new ArrayList<>();
        for (Group group : live.getGroups()) (group.isHidden() ? mHides : items).add(group);
        mGroupAdapter.addAll(items);
        setPosition(LiveConfig.get().findKeepPosition(items));
    }

    private void setWidth(Live live) {
        // Measure with this activity's (AutoSize-scaled) density, not the
        // Application's: the locale-wrapped app context can report a reset
        // density, which made both columns far too narrow and truncated
        // group/channel names.
        int padding = ResUtil.dp2px(this, 56);
        live.setWidth(0);
        for (Group item : live.getGroups()) live.setWidth(Math.max(live.getWidth(), ResUtil.getTextWidth(this, item.getName(), 16)));
        int width = live.getWidth() == 0 ? 0 : Math.max(ResUtil.dp2px(this, 150), Math.min(live.getWidth() + padding, ResUtil.getScreenWidth(this) * 3 / 10));
        setWidth(mBinding.group, width);
    }

    private Group setWidth(Group group) {
        int logo = ResUtil.dp2px(this, 48);
        int padding = ResUtil.dp2px(this, 84);
        group.setWidth(0);
        for (Channel item : group.getChannel()) group.setWidth(Math.max(group.getWidth(), (item.getLogo().isEmpty() ? 0 : logo) + ResUtil.getTextWidth(this, item.getNumber() + "  " + item.getShow(), 16)));
        int width = group.getWidth() == 0 ? 0 : Math.max(ResUtil.dp2px(this, 320), Math.min(group.getWidth() + padding, ResUtil.getScreenWidth(this) * 9 / 20));
        setWidth(mBinding.channel, width);
        return group;
    }

    private void setWidth(View view, int width) {
        view.post(() -> {
            ViewGroup.LayoutParams params = view.getLayoutParams();
            if (params.width == width) return;
            params.width = width;
            view.setLayoutParams(params);
        });
    }

    private void setPosition(int[] position) {
        if (position == null || position.length < 2 || position[0] < 0) return;
        int size = mGroupAdapter.getItemCount();
        if (size == 1 || position[0] >= size) return;
        mGroup = mGroupAdapter.get(position[0]);
        mBinding.group.setSelectedPosition(position[0]);
        // Imported playlists can contain empty groups (and the
        // default keep position points at group 1): current()
        // then did getChannel().get(0) on an empty list and
        // crashed on first entry. A stale keep index past the
        // end of a shorter re-imported group crashed the same
        // way, so clamp instead of trusting position[1].
        int channels = mGroup.getChannel().size();
        if (channels > 0) mGroup.setPosition(Math.max(0, Math.min(position[1], channels - 1)));
        mLive.selectGroup(mGroup);
        if (channels > 0) mLive.selectChannel(mGroup.current());
    }

    private void setPosition() {
        if (mChannel == null) return;
        // The channel's group back-reference can be null (paths
        // that never called group(...)) or point at a group that
        // is not in the visible adapter (hidden group, stale
        // group after re-import). Dereferencing it / feeding -1
        // to setSelectedPosition crashed when the list was
        // shown or auto-hidden (the 5s hide timer) after import.
        Group group = mChannel.getGroup() != null ? mChannel.getGroup() : mGroup;
        if (group == null) return;
        int position = mGroupAdapter.indexOf(group);
        if (position < 0) return;
        mGroup = group;
        boolean change = mBinding.group.getSelectedPosition() != position;
        if (change) mBinding.group.setSelectedPosition(position);
        if (change) mChannelAdapter.addAll(mGroup.getChannel());
        int channel = Math.max(0, Math.min(mGroup.getPosition(), Math.max(mChannelAdapter.getItemCount() - 1, 0)));
        mBinding.channel.setSelectedPosition(channel);
    }

    private void onChildSelected(@Nullable RecyclerView.ViewHolder child, Group group) {
        if (mOldView != null) mOldView.setSelected(false);
        if ((mOldView = child != null ? child.itemView : null) == null) return;
        mOldView.setSelected(true);
        onItemClick(group);
        resetPass();
    }

    private void setSelected() {
        if (mChannel != null) mChannelAdapter.setSelected(mChannel);
    }

    private void checkPlay() {
        if (isWebPlaybackPlaying() || player().isPlaying()) onPaused();
        else onPlay();
    }

    private void onTrack(View view) {
        TrackDialog.create().type(Integer.parseInt(view.getTag().toString())).show(this);
        hideControl();
    }

    private void onHome() {
        if (LiveConfig.isOnly()) setLive(getHome());
        else LiveDialog.create().show(this);
        hideControl();
    }

    private void onLine() {
        nextLine(false);
    }

    private void onScale() {
        setScale((LiveSetting.getScale() + 1) % ResUtil.getStringArray(R.array.select_scale).length);
    }

    private void onSpeed() {
        SpeedSettingDialog.create().show(this);
        hideControl();
    }

    private void onSpeedAdd() {
        PlaybackAction.adjustSpeed(player(), mBinding.widget.message, true);
    }

    private void onSpeedSub() {
        PlaybackAction.adjustSpeed(player(), mBinding.widget.message, false);
    }

    private boolean onSpeedLong() {
        PlaybackAction.toggleSpeed(player(), mBinding.widget.message);
        return true;
    }

    private void onConfig() {
        HistoryDialog.create().live().readOnly().show(this);
        hideControl();
    }

    private void onAction() {
        checkPlay();
    }

    private void onInvert() {
        LiveSetting.putInvert(!LiveSetting.isInvert());
        mBinding.control.action.invert.setSelected(LiveSetting.isInvert());
    }

    private void onAcross() {
        LiveSetting.putAcross(!LiveSetting.isAcross());
        mBinding.control.action.across.setSelected(LiveSetting.isAcross());
    }

    private void onChange() {
        LiveSetting.putChange(!LiveSetting.isChange());
        mBinding.control.action.change.setSelected(LiveSetting.isChange());
    }

    private void onPlayer() {
        PlayerEngineDialog.show(this);
        hideControl();
    }

    private void onDecoder() {
        DecoderSettingDialog.create().show(this);
        hideControl();
    }

    private void hideUI() {
        App.removeCallbacks(mR4);
        if (isGone(mBinding.recycler)) return;
        mBinding.recycler.setVisibility(View.GONE);
        setPosition();
        updateDisplayOverlay();
    }

    private void showUI() {
        if (isVisible(mBinding.recycler) || mGroupAdapter.getItemCount() == 0) return;
        mInput.cancelSeek();
        mBinding.recycler.setVisibility(View.VISIBLE);
        setPosition();
        setUITimer();
        hideEpg();
        updateDisplayOverlay();
    }

    private final PlaybackService.NavigationCallback mNavigationCallback = new PlaybackService.NavigationCallback() {

        @Override
        public boolean canSetSpeed() {
            return false;
        }

        @Override
        public Boolean isKept() {
            return mChannel == null || mGroup == null || mGroup.isHidden() ? null : Keep.exist(mChannel.getName());
        }

        @Override
        public boolean onKeep() {
            return isKept() != null && onLongClick(mChannel);
        }

        @Override
        public boolean onPush(String url) {
            if (isFinishing() || isDestroyed()) return false;
            mLive.redirectPush(url);
            return true;
        }

        @Override
        public void onPlay() {
            LiveActivity.this.onPlay();
        }

        @Override
        public void onPause() {
            LiveActivity.this.onPaused();
        }

        @Override
        public void onNext() {
            mLive.nextChannel();
        }

        @Override
        public void onPrev() {
            mLive.prevChannel();
        }

        @Override
        public void onStop() {
            mLive.reset();
            finish();
        }
    };

    @Override
    protected boolean isLivePlayback() {
        return true;
    }

    @Override
    protected void onPrepare() {
        setPlaybackMode();
    }

    @Override
    protected void onDecodeChanged() {
        setPlaybackMode();
    }

    @Override
    protected void onTracksChanged() {
        setTrackVisible();
    }

    @Override
    protected void onError(String msg) {
        mLive.playbackError(msg);
    }

    @Override
    protected boolean onRefresh() {
        return mLive.refreshAfterError();
    }

    @Override
    protected void onReclaim() {
        mLive.refresh();
    }

    @Override
    protected void onStateChanged(int state) {
        switch (state) {
            case Player.STATE_BUFFERING:
                showProgress();
                break;
            case Player.STATE_READY:
                hideProgress();
                hideError();
                player().reset();
                break;
            case Player.STATE_ENDED:
                if (isWebPlaybackActive()) onPlaybackEnded();
                updatePlayControl(false);
                break;
        }
    }

    @Override
    protected void onPlaybackEnded() {
        mLive.playbackEnded();
    }

    @Override
    protected void onPlayingChanged(boolean isPlaying) {
        if (isPlaying || isPaused() || isWebPlaybackActive()) updatePlayControl(isPlaying);
    }

    @Override
    public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
        if (!playWhenReady && isOwner()) mInput.cancelSeek();
    }

    private void updatePlayControl(boolean isPlaying) {
        mBinding.control.action.playPause.setText(isPlaying ? R.string.pause : R.string.play);
    }

    @Override
    public void showEpg(Channel item) {
        openEpg(item);
    }

    private boolean openEpg(Channel item) {
        if (mChannel == null || !mChannel.equals(item)) return false;
        if (mChannel.getGroup() != null && mGroup != null && !mChannel.getGroup().equals(mGroup)) return false;
        Epg epg = mChannel.getGuide(getZoneId());
        if (epg.getList().isEmpty()) return false;
        EpgData selected = mLive.getGuideSelection(epg.getCurrent());
        setEpg(epg, selected);
        int position = epg.getList().indexOf(selected);
        if (position >= 0) mBinding.epgData.setSelectedPosition(position);
        mBinding.epgData.setVisibility(View.VISIBLE);
        mBinding.channel.setVisibility(View.GONE);
        mBinding.group.setVisibility(View.GONE);
        mBinding.epgData.requestFocus();
        return true;
    }

    @Override
    public void hideEpg() {
        mBinding.channel.setVisibility(View.VISIBLE);
        mBinding.group.setVisibility(View.VISIBLE);
        mBinding.epgData.setVisibility(View.GONE);
        mBinding.channel.requestFocus();
    }

    @Override
    public void showProgress() {
        hideCenter();
        mBinding.progress.getRoot().setVisibility(View.VISIBLE);
        App.post(mR2, 0);
        hideError();
    }

    private void hideProgress() {
        mBinding.progress.getRoot().setVisibility(View.GONE);
        App.removeCallbacks(mR2);
        Traffic.reset();
    }

    private void showError(String text) {
        PlaybackAction.hideSpeedHint(mBinding.widget.message);
        mBinding.widget.error.setVisibility(View.VISIBLE);
        mBinding.widget.text.setText(text);
        hideProgress();
    }

    private void hideError() {
        mBinding.widget.error.setVisibility(View.GONE);
        mBinding.widget.text.setText("");
    }

    private void onTranslateToggle() {
        player().toggleLocalSpeechTranslation();
        updateTranslateButton();
        // Starting may wait for the audio track / PCM; refresh the
        // label once it has had a chance to come up.
        mBinding.control.action.translate.postDelayed(this::updateTranslateButton, 1500);
    }

    private void updateTranslateButton() {
        boolean on = player().isAudioSubtitleTranslationEnabled();
        mBinding.control.action.translate.setText(on ? R.string.local_speech_toggle_on : R.string.local_speech_toggle_off);
        mBinding.control.action.translate.setSelected(on);
        mBinding.control.action.translateLanguage.setText(TranslateLanguageMenu.label(this));
    }

    private void showControl(View view) {
        mInput.cancelSeek();
        mBinding.control.getRoot().setVisibility(View.VISIBLE);
        updateTranslateButton();
        mBinding.widget.top.setVisibility(View.VISIBLE);
        App.post(view::requestFocus, 25);
        setR1Callback();
        hideInfo();
        updateDisplayOverlay();
    }

    private void hideControl() {
        mBinding.control.getRoot().setVisibility(View.GONE);
        mBinding.widget.top.setVisibility(View.GONE);
        App.removeCallbacks(mR1);
        updateDisplayOverlay();
    }

    // ---- display overlay ("屏顯", CustomSetting display bitmask) ----
    // Same behaviour as leanback VideoActivity (VOD): clock (time) +
    // time only at the top-end corner (no network speed in live, per
    // user request; VOD keeps speed), title + playback progress at the
    // bottom-start corner, mini compacts everything onto one line at
    // the bottom-start corner. Hidden while the control bar (or the
    // channel list / channel info bar, which carry the same info)
    // is shown.

    private void createDisplayOverlay() {
        // Programmatic overlays inside the video frame: no layout
        // change, not focusable/clickable so remote focus is untouched.
        mDisplayOverlay = createDisplayTextView(Gravity.END, View.TEXT_ALIGNMENT_VIEW_END);
        FrameLayout.LayoutParams topParams = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        topParams.gravity = Gravity.TOP | Gravity.END;
        topParams.setMargins(ResUtil.dp2px(16), ResUtil.dp2px(16), ResUtil.dp2px(16), ResUtil.dp2px(16));
        mBinding.video.addView(mDisplayOverlay, topParams);
        mDisplayProgressOverlay = createDisplayTextView(Gravity.START, View.TEXT_ALIGNMENT_VIEW_START);
        FrameLayout.LayoutParams bottomParams = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        bottomParams.gravity = Gravity.BOTTOM | Gravity.START;
        bottomParams.setMargins(ResUtil.dp2px(16), ResUtil.dp2px(16), ResUtil.dp2px(16), ResUtil.dp2px(16));
        mBinding.video.addView(mDisplayProgressOverlay, bottomParams);
    }

    private TextView createDisplayTextView(int gravity, int alignment) {
        TextView view = new TextView(this);
        view.setTextColor(Color.WHITE);
        view.setShadowLayer(4f, 0f, 2f, Color.BLACK);
        view.setFocusable(false);
        view.setClickable(false);
        view.setGravity(gravity);
        view.setTextAlignment(alignment);
        view.setVisibility(View.GONE);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0x66000000);
        background.setCornerRadius(ResUtil.dp2px(8));
        view.setBackground(background);
        return view;
    }

    private void updateDisplayOverlay() {
        if (mDisplayOverlay == null || isFinishing() || isDestroyed()) return;
        int mask = CustomSetting.getDisplayMask();
        boolean show = mDisplayActive && isGone(mBinding.control.getRoot()) && isGone(mBinding.recycler) && isGone(mBinding.widget.bottom) && (mask & ~(CustomSetting.DISPLAY_MINI | CustomSetting.DISPLAY_SPEED)) != 0;
        // The upstream widget clock also sits top-end (inside
        // widget.top, shown with the control bar); hide it while the
        // display overlay is up so the clock does not appear twice.
        mBinding.widget.clock.setVisibility(show ? View.GONE : View.VISIBLE);
        if (!show) {
            mDisplayOverlay.setVisibility(View.GONE);
            mDisplayProgressOverlay.setVisibility(View.GONE);
        } else {
            boolean mini = (mask & CustomSetting.DISPLAY_MINI) != 0;
            String topText = mini ? "" : buildDisplayTopText(mask);
            String bottomText = mini ? buildDisplayText(mask, true) : buildDisplayBottomText(mask);
            applyDisplayText(mDisplayOverlay, topText, mini);
            applyDisplayText(mDisplayProgressOverlay, bottomText, mini);
        }
        if (mDisplayActive) App.post(mDisplayRunnable, 1000);
    }

    private void applyDisplayText(TextView view, String text, boolean mini) {
        if (text.isEmpty()) {
            view.setVisibility(View.GONE);
            return;
        }
        view.setTextSize(mini ? 12 : 16);
        int padding = ResUtil.dp2px(mini ? 6 : 10);
        view.setPadding(padding, padding / 2, padding, padding / 2);
        view.setSingleLine(mini);
        view.setEllipsize(mini ? TextUtils.TruncateAt.END : null);
        view.setText(text);
        view.setVisibility(View.VISIBLE);
    }

    private String buildDisplayTopText(int mask) {
        List<String> parts = new ArrayList<>();
        if ((mask & CustomSetting.DISPLAY_TIME) != 0) parts.add(new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date()));
        return String.join(" · ", parts);
    }

    private String buildDisplayBottomText(int mask) {
        String title = displayTitle(mask);
        String progress = displayProgress(mask);
        if (title.isEmpty()) return progress;
        if (progress.isEmpty()) return title;
        return title + "\n" + progress;
    }

    private String displayProgress(int mask) {
        if ((mask & CustomSetting.DISPLAY_PROGRESS) == 0) return "";
        long position = Math.max(0, getActivePlaybackPosition());
        long duration = getActivePlaybackDuration();
        if (duration > 0) return Util.timeMs(position) + " / " + Util.timeMs(duration) + " (" + position * 100 / duration + "%)";
        return Util.timeMs(position);
    }

    private String displayTitle(int mask) {
        if ((mask & CustomSetting.DISPLAY_TITLE) == 0) return "";
        String title = Objects.toString(mBinding.widget.title.getText(), "");
        if (title.isEmpty() && mChannel != null) title = mChannel.getShow();
        String subtitle = Objects.toString(mBinding.widget.subtitle.getText(), "");
        if (!subtitle.isEmpty() && !title.contains(subtitle)) title = title.isEmpty() ? subtitle : title + " " + subtitle;
        return title;
    }

    private String buildDisplayText(int mask, boolean mini) {
        List<String> parts = new ArrayList<>();
        if ((mask & CustomSetting.DISPLAY_TIME) != 0) parts.add(new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date()));
        String progress = displayProgress(mask);
        if (!progress.isEmpty()) parts.add(progress);
        String title = displayTitle(mask);
        String info = String.join(" · ", parts);
        if (title.isEmpty()) return info;
        if (info.isEmpty()) return title;
        return mini ? title + " · " + info : title + "\n" + info;
    }


    private void hideCenter() {
        mBinding.widget.statusIcon.setImageResource(R.drawable.ic_widget_play);
        mBinding.widget.center.setVisibility(View.GONE);
    }

    private void showInfo() {
        mBinding.widget.bottom.setVisibility(View.VISIBLE);
        setR3Callback();
        setInfo();
        updateDisplayOverlay();
    }

    private void hideInfo() {
        mBinding.widget.bottom.setVisibility(View.GONE);
        App.removeCallbacks(mR3);
        updateDisplayOverlay();
    }

    private void setTraffic() {
        Traffic.setSpeed(mBinding.progress.traffic);
        App.post(mR2, 1000);
    }

    private void setR1Callback() {
        App.post(mR1, Constant.INTERVAL_HIDE);
    }

    private void setR3Callback() {
        App.post(mR3, Constant.INTERVAL_HIDE);
    }

    private void onToggle() {
        if (isVisible(mBinding.control.getRoot())) hideControl();
        else if (isVisible(mBinding.recycler)) hideUI();
        else showUI();
        hideInfo();
    }

    private void resetPass() {
        this.count = 0;
    }

    private void setArtwork() {
        if (mChannel == null) return;
        ImgUtil.load(this, mChannel.getLogo(), new CustomTarget<>() {
            @Override
            public void onResourceReady(@NonNull Drawable resource, @Nullable Transition<? super Drawable> transition) {
                mBinding.player.setDefaultArtwork(resource);
            }

            @Override
            public void onLoadFailed(@Nullable Drawable errorDrawable) {
                mBinding.player.setDefaultArtwork(errorDrawable);
            }
        });
    }

    @Override
    public void onItemClick(Group item) {
        mLive.selectGroup(item);
        if (!item.isKeep() || ++count < 5 || mHides.isEmpty()) return;
        PassDialog.create().show(this);
        App.removeCallbacks(mR4);
        resetPass();
    }

    @Override
    public void onItemClick(Channel item) {
        if (item.isSelected() && openEpg(item)) return;
        if (mGroup != null) {
            mGroup.setPosition(mBinding.channel.getSelectedPosition());
            mLive.selectChannel(item.group(mGroup));
            hideUI();
        }
    }

    @Override
    public boolean onLongClick(Channel item) {
        if (item == null || mGroup == null || mGroup.isHidden()) return false;
        boolean exist = Keep.exist(item.getName());
        Notify.show(exist ? R.string.keep_del : R.string.keep_add);
        if (exist) delKeep(item);
        else addKeep(item);
        RefreshEvent.keep();
        return true;
    }

    @Override
    public void onItemClick(EpgData item) {
        mLive.selectEpg(item, player().getPosition());
    }

    private void addKeep(Channel item) {
        if (hasKeep()) getKeep().add(item);
        Keep keep = new Keep();
        keep.setKey(item.getName());
        keep.setType(1);
        keep.save();
    }

    private void delKeep(Channel item) {
        if (mGroup.isKeep()) mChannelAdapter.remove(item);
        if (mChannelAdapter.getItemCount() == 0) mBinding.group.requestFocus();
        if (hasKeep()) getKeep().getChannel().remove(item);
        Keep.delete(item.getName());
    }

    private void setInfo() {
        if (mChannel == null) return;
        mBinding.widget.play.setText("");
        mBinding.widget.name.setMaxEms(48);
        mChannel.loadLogo(mBinding.widget.logo);
        mBinding.widget.line.setText(mChannel.getLine());
        mBinding.widget.name.setText(mChannel.getShow());
        mBinding.widget.number.setText(mChannel.getNumber());
        mBinding.control.action.line.setText(mChannel.getLine());
        mBinding.widget.line.setVisibility(mChannel.getLineVisible());
        mBinding.control.action.line.setVisibility(mChannel.getLineVisible());
        mViewModel.getEpg(mChannel);
    }

    private void onEpgLoaded(Epg epg) {
        if (epg == null || mChannel == null || !mChannel.getTvgId().equals(epg.getKey())) return;
        EpgData current = epg.getCurrent();
        // Guide panel closed: skip DiffUtil + text measuring
        // on the main thread (openEpg re-runs setEpg itself).
        // EPG landing ~4-6s after import used to do this work
        // mid-startup even though nobody could see it.
        if (mBinding.epgData.getVisibility() == View.VISIBLE) setEpg(epg, mLive.getGuideSelection(current));
        mLive.onEpgChanged(current);
    }

    private void setEpg(Epg epg, EpgData selected) {
        if (epg == null || mChannel == null) return;
        ZoneId zoneId = getZoneId();
        LocalDate today = LocalDate.now(zoneId);
        long catchupStart = mChannel.getCatchupStart(today, zoneId);
        mEpgDataAdapter.setEpg(epg, today, catchupStart, selected);
        if (!epg.getList().isEmpty()) setWidth(mBinding.epgData, EpgLayout.getWidth(mBinding.epgData, epg, today, catchupStart));
    }

    private void onXmlParsed(boolean success) {
        if (mChannel != null && success) mViewModel.getEpg(mChannel);
    }

    private void stopPlayer() {
        player().clear();
        player().stop();
    }

    @Override
    public int getGroupCount() {
        return mGroupAdapter.getItemCount();
    }

    @Override
    public int getGroupPosition() {
        return mBinding.group.getSelectedPosition();
    }

    @Override
    public Group getGroup(int position) {
        if (position < 0 || position >= mGroupAdapter.getItemCount()) return mGroup;
        return mGroupAdapter.get(position);
    }

    @Override
    public boolean isPlayerLive() {
        return player().isLive();
    }

    @Override
    public boolean hasPlaybackSession() {
        return mPlaybackKey != null && hasActivePlaybackSession();
    }

    @Override
    public boolean isPlaybackServiceReady() {
        return service() != null;
    }

    @Override
    public void restorePlaybackKey(@Nullable String key) {
        if (key == null || !player().hasPlaySpec() || !key.equals(player().getKey())) return;
        updateNavigationKey(mPlaybackKey = key);
    }

    @Override
    public long getPlayerPosition() {
        return getActivePlaybackPosition();
    }

    @Override
    public ZoneId getZoneId() {
        return mViewModel.getZoneId();
    }

    @Override
    public void hideProgramGuide() {
        hideUI();
    }

    @Override
    public void preparePlaybackForRefresh(boolean retry) {
        mInput.cancelSeek();
        player().prepareForReplacement(retry);
    }

    @Override
    public void stopPlaybackForRefresh() {
        mInput.cancelSeek();
        stopWebPlayback();
        stopPlayer();
    }

    @Override
    public void startPlayback(Result result, long position, MediaMetadata metadata) {
        mInput.cancelSeek();
        mPlaybackKey = result.getRealUrl();
        if (startWebPlayback(result, metadata)) return;
        startPlayer(mPlaybackKey, result, false, getHome().getTimeout(), position, metadata);
    }

    private boolean startWebPlayback(Result result, MediaMetadata metadata) {
        if (!startWebPlayback(mBinding.video, result, metadata, mInput::onTouchEvent)) return false;
        updateNavigationKey(mPlaybackKey);
        return true;
    }

    @Override
    public void resetPlaybackForError(String msg) {
        PlaybackReset.afterError(player());
        showError(msg);
    }

    @Override
    public void renderGroupSelection(Group group) {
        if (group == null) return;
        mGroup = group;
        int position = mGroupAdapter.indexOf(group);
        if (position >= 0) mBinding.group.setSelectedPosition(position);
    }

    @Override
    public void renderGroupChannels(Group group) {
        if (group == null) return;
        mChannelAdapter.addAll(setWidth(group).getChannel());
        int channel = Math.max(0, Math.min(group.getPosition(), Math.max(mChannelAdapter.getItemCount() - 1, 0)));
        mBinding.channel.setSelectedPosition(channel);
    }

    @Override
    public void renderChannelSelection(Channel channel) {
        if (channel == null) return;
        if (mChannel != channel) {
            mViewModel.cancelEpg();
            mEpgDataAdapter.clear();
        }
        mChannel = channel;
        App.post(mR0, 100);
        setArtwork();
        showInfo();
        warmNeighbors(channel);
    }

    private void warmNeighbors(Channel channel) {
        // Coalesced through one Runnable (App.post replaces the
        // pending copy) and delayed past first picture: every zap
        // used to queue its own pair of neighbour HEAD/TLS warms
        // 1.5s out, so rapid zapping stacked stale warms that all
        // fired during the current channel's startup. Only the
        // last selection's neighbours warm now, 4s after it.
        mWarmChannel = channel;
        App.post(mWarm, 4_000);
    }

    private void warmNeighborsNow() {
        Channel channel = mWarmChannel;
        if (channel == null || channel != mChannel || mGroup == null || service() == null) return;
        java.util.List<Channel> channels = mGroup.getChannel();
        int index = channels.indexOf(channel);
        if (index < 0) return;
        if (index > 0) player().warmNeighbor(channels.get(index - 1).getCurrent());
        if (index + 1 < channels.size()) player().warmNeighbor(channels.get(index + 1).getCurrent());
    }

    @Override
    public void renderLineSelection(Channel channel, boolean show) {
        if (show) showInfo();
        else setInfo();
    }

    @Override
    public void renderEpgSelection(EpgData data) {
        mEpgDataAdapter.setSelected(data);
    }

    @Override
    public void renderPlaybackMetadata(MediaMetadata metadata) {
        if (service() != null && isOwner()) player().setMetadata(metadata);
        mBinding.widget.name.setMaxEms(TextUtils.isEmpty(metadata.subtitle) ? 48 : 12);
        mBinding.widget.play.setText(metadata.subtitle);
        mBinding.widget.title.setText(metadata.displayTitle);
        mBinding.widget.title.setSelected(true);
        mBinding.widget.subtitle.setText(metadata.subtitle);
        mBinding.widget.subtitle.setVisibility(TextUtils.isEmpty(metadata.subtitle) ? View.GONE : View.VISIBLE);
    }

    private void resetAdapter() {
        // A queued mR0/mWarm from the previous playlist must not
        // fire against the cleared adapters / null channel.
        App.removeCallbacks(mR0, mWarm);
        mWarmChannel = null;
        mViewModel.cancelEpg();
        mBinding.control.action.line.setVisibility(View.GONE);
        mBinding.widget.title.setText("");
        mBinding.widget.subtitle.setText("");
        mBinding.widget.subtitle.setVisibility(View.GONE);
        mEpgDataAdapter.clear();
        mChannelAdapter.clear();
        mGroupAdapter.clear();
        mHides.clear();
        mChannel = null;
        mGroup = null;
    }

    @Override
    public void setConfig(Config config) {
        Config current = LiveConfig.get().getConfig();
        LiveConfig.load(config, getCallback(current));
    }

    private Callback getCallback(Config config) {
        return new Callback() {
            @Override
            public void start() {
                showProgress();
            }

            @Override
            public void success() {
                setLive(getHome());
            }

            @Override
            public void error(String msg) {
                LiveConfig.load(config, new Callback());
                Notify.show(msg);
                hideProgress();
            }
        };
    }

    @Override
    public void setLive(Live item) {
        if (item.isSelected()) item.getGroups().clear();
        // Flush the pending keep into the OLD home first;
        // resetting after setHome wrote the old channel's
        // group/name/url into the new playlist's keep slot,
        // so import could auto-select an arbitrary same-name
        // (or empty/dead) channel.
        mLive.reset();
        LiveConfig.get().setHome(item);
        player().reset();
        player().clear();
        player().stop();
        resetAdapter();
        hideControl();
        getLive();
    }

    @Override
    public void setPass(String pass) {
        unlock(pass);
    }

    private void unlock(String pass) {
        boolean first = true;
        int position = mGroupAdapter.getItemCount();
        Iterator<Group> iterator = mHides.iterator();
        while (iterator.hasNext()) {
            Group item = iterator.next();
            if (pass != null && !pass.equals(item.getPass())) continue;
            mGroupAdapter.add(mGroupAdapter.getItemCount(), item);
            if (first) mBinding.group.setSelectedPosition(position);
            if (first) onItemClick(mGroup = item);
            iterator.remove();
            first = false;
        }
    }

    private void refreshKeeps() {
        if (!hasKeep()) return;
        getKeep().getChannel().clear();
        LiveConfig.get().applyKeepsToGroups(mGroupAdapter.unmodifiableList());
        if (mGroup != null && mGroup.isKeep()) mChannelAdapter.addAll(getKeep().getChannel());
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onRefreshEvent(RefreshEvent event) {
        switch (event.getType()) {
            case LIVE -> setLive(getHome());
            case KEEP -> refreshKeeps();
            case PLAYER -> mLive.refresh();
        }
    }

    @Override
    protected void onWebProgressChanged(boolean visible) {
        if (visible) showProgress();
        else hideProgress();
    }

    @Override
    protected void onWebPlaybackChanged(boolean active) {
        PlaybackAction.setWebPlaybackMode(active, mBinding.control.action.player, mBinding.control.action.decoder, mBinding.control.action.speed, mBinding.control.action.scale, mBinding.control.action.text, mBinding.control.action.audio, mBinding.control.action.video);
        if (!active) {
            setPlaybackMode();
            setTrackVisible();
        }
    }

    private void setTrackVisible() {
        if (isWebPlaybackActive()) return;
        PlaybackAction.setTracks(player(), mBinding.control.action.text, mBinding.control.action.audio, mBinding.control.action.video, mBinding.control.action.speed);
    }

    private void prevChannel() {
        mLive.prevChannel();
    }

    private void nextChannel() {
        mLive.nextChannel();
    }

    private void prevLine() {
        mLive.prevLine();
    }

    private void nextLine(boolean show) {
        mLive.nextLine(show);
    }

    private void onPaused() {
        mInput.cancelSeek();
        if (pauseWebPlayback()) return;
        controller().pause();
    }

    private void onPlay() {
        mInput.cancelSeek();
        if (resumeWebPlayback()) return;
        controller().play();
    }

    private View getFocus2() {
        return mFocus2 == null || mFocus2.getVisibility() != View.VISIBLE ? mBinding.control.action.config : mFocus2;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        KeyEvent playbackEvent = pairPlaybackKeyRelease(event);
        if (event.getKeyCode() == KeyEvent.KEYCODE_MENU && KeyUtil.isActionDown(event)) mInput.cancelSeek();
        if (isVisible(mBinding.control.getRoot())) setR1Callback();
        if (isVisible(mBinding.control.getRoot())) mFocus2 = getCurrentFocus();
        if (service() != null && mInput.onKeyEvent(playbackEvent)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void setUITimer() {
        App.post(mR4, Constant.INTERVAL_HIDE);
    }

    @Override
    public boolean canHandleKeyEvent() {
        return isGone(mBinding.recycler) && isGone(mBinding.control.getRoot());
    }

    @Override
    public boolean canSeek() {
        return player().canSeek();
    }

    @Override
    public void onShow(String number) {
        mBinding.widget.digital.setText(number);
        mBinding.widget.digital.setVisibility(View.VISIBLE);
    }

    @Override
    public void onFind(String number) {
        mBinding.widget.digital.setVisibility(View.GONE);
        setPosition(LiveConfig.get().findByChannelNumber(number, mGroupAdapter.unmodifiableList()));
    }

    @Override
    public void onSeeking(long time) {
        if (!player().canSeek()) return;
        hideProgress();
        mBinding.widget.center.setVisibility(View.VISIBLE);
        setSeekPreviewTime(mBinding.widget.duration, mBinding.widget.position, time);
        mBinding.widget.statusIcon.setImageResource(time > 0 ? R.drawable.ic_widget_forward : R.drawable.ic_widget_rewind);
    }

    @Override
    public void onKeyUp() {
        if (LiveSetting.isInvert()) nextChannel();
        else prevChannel();
    }

    @Override
    public void onKeyDown() {
        if (LiveSetting.isInvert()) prevChannel();
        else nextChannel();
    }

    @Override
    public void onSeekEnd(long time) {
        hideCenter();
        seekTo(time);
    }

    @Override
    public void onSeekCancel() {
        hideCenter();
    }

    @Override
    public void onKeyLeft() {
        prevLine();
    }

    @Override
    public void onKeyRight() {
        nextLine(true);
    }

    @Override
    public void onKeyCenter() {
        hideInfo();
        showUI();
    }

    @Override
    public void onMenu() {
        showControl(getFocus2());
    }

    @Override
    public void onSingleTap() {
        onToggle();
    }

    @Override
    public void onDoubleTap() {
        if (isVisible(mBinding.recycler)) hideUI();
        else if (isVisible(mBinding.control.getRoot())) hideControl();
        else onMenu();
    }

    @Override
    protected void onStart() {
        super.onStart();
        mClock.stop().start();
        mDisplayActive = true;
        updateDisplayOverlay();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mDisplayActive = true;
        updateDisplayOverlay();
    }

    @Override
    protected void onPause() {
        mDisplayActive = false;
        App.removeCallbacks(mDisplayRunnable);
        if (mDisplayOverlay != null) mDisplayOverlay.setVisibility(View.GONE);
        if (mDisplayProgressOverlay != null) mDisplayProgressOverlay.setVisibility(View.GONE);
        super.onPause();
    }

    @Override
    protected void onStop() {
        mInput.cancelSeek();
        mDisplayActive = false;
        App.removeCallbacks(mDisplayRunnable);
        if (mDisplayOverlay != null) mDisplayOverlay.setVisibility(View.GONE);
        if (mDisplayProgressOverlay != null) mDisplayProgressOverlay.setVisibility(View.GONE);
        super.onStop();
        if (PlayerSetting.isBackgroundOff()) mClock.stop();
    }

    @Override
    protected void onBackInvoked() {
        if (isVisible(mBinding.control.getRoot())) {
            hideControl();
        } else if (isVisible(mBinding.widget.bottom)) {
            hideInfo();
        } else if (isVisible(mBinding.recycler)) {
            hideUI();
        } else if (handleWebViewNavigation()) {
            return;
        } else {
            if (isTaskRoot()) startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            super.onBackInvoked();
        }
    }

    @Override
    protected void onDestroy() {
        mInput.cancelSeek();
        mClock.release();
        if (isBindingOwner() && isOwner()) Source.get().exit();
        App.removeCallbacks(mR0, mR1, mR2, mR3, mR4, mDisplayRunnable, mWarm);
        super.onDestroy();
    }
}
