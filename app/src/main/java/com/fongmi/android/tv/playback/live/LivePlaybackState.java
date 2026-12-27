package com.fongmi.android.tv.playback.live;

import androidx.annotation.Nullable;
import androidx.media3.common.MediaMetadata;

import com.fongmi.android.tv.bean.Channel;
import com.fongmi.android.tv.bean.Group;

public class LivePlaybackState {

    private LivePlayRequest pendingRequest;
    private long pendingSinceMs;
    private LivePlayRequest playingRequest;
    private MediaMetadata playbackMetadata;
    private String playbackKey;
    private Channel channel;
    private Group group;

    public void reset() {
        clearPlayback();
        channel = null;
        group = null;
    }

    void clearPlayback() {
        pendingRequest = null;
        pendingSinceMs = 0;
        playingRequest = null;
        playbackMetadata = null;
        playbackKey = null;
    }

    Group getGroup() {
        return group;
    }

    void setGroup(Group group) {
        this.group = group;
    }

    Channel getChannel() {
        return channel;
    }

    void setChannel(Channel channel) {
        this.channel = channel;
        // Never let a channel without a back-reference wipe the known
        // group; next/previous-channel navigation depends on it.
        if (channel != null && channel.getGroup() != null) this.group = channel.getGroup();
    }

    @Nullable
    LivePlayRequest getPendingRequest() {
        return pendingRequest;
    }

    @Nullable
    LivePlayRequest getActiveRequest() {
        return pendingRequest != null ? pendingRequest : playingRequest;
    }

    @Nullable
    LivePlayRequest getPlayingRequest() {
        return playingRequest;
    }

    void setPendingRequest(LivePlayRequest pendingRequest) {
        this.pendingRequest = pendingRequest;
        this.pendingSinceMs = pendingRequest == null ? 0 : android.os.SystemClock.elapsedRealtime();
    }

    long getPendingSinceMs() {
        return pendingSinceMs;
    }

    void clearPending() {
        pendingRequest = null;
        pendingSinceMs = 0;
    }

    void setPlayingRequest(LivePlayRequest playingRequest, String playbackKey) {
        this.playingRequest = playingRequest;
        this.playbackKey = playbackKey;
        this.pendingRequest = null;
        this.pendingSinceMs = 0;
    }

    @Nullable
    String getPlaybackKey() {
        return playbackKey;
    }

    @Nullable
    MediaMetadata getPlaybackMetadata() {
        return playbackMetadata;
    }

    void setPlaybackMetadata(MediaMetadata playbackMetadata) {
        this.playbackMetadata = playbackMetadata;
    }

}
