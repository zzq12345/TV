package com.fongmi.android.tv.player;

import com.google.common.util.concurrent.ListenableFuture;

/**
 * App-owned replacement for the private
 * MpvPlayer.AudioPassthroughChange, which the NewTV2 mpv AAR does
 * not contain. PlayerManager currently always reports no pending
 * change (degraded), so instances are not produced yet; the type
 * keeps the panel contract intact if pending tracking returns.
 */
public final class AudioPassthroughChange {

    public final boolean enabled;
    public final ListenableFuture<Void> result;

    public AudioPassthroughChange(boolean enabled, ListenableFuture<Void> result) {
        this.enabled = enabled;
        this.result = result;
    }
}
