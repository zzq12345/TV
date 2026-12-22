package com.fongmi.android.tv.player.mpv;

/**
 * App-owned replacement for the private MpvPlayer.VideoOutputOption,
 * which the NewTV2 mpv AAR does not contain. Values never reach the
 * AAR: runtime video-output switching is degraded (see
 * MpvPlayerEngine.setVideoOutput), the enum only identifies the
 * setting in the UI/manager layer.
 */
public enum MpvVideoOutputOption {
    GPU_NEXT,
    VULKAN
}
