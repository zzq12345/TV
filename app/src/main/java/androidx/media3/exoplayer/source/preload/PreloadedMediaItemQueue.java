package androidx.media3.exoplayer.source.preload;

import androidx.annotation.Nullable;
import androidx.media3.common.MediaItem;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.EndTrimMediaSource;
import androidx.media3.exoplayer.source.MediaSource;

import java.util.Objects;

/**
 * Compatibility shim: queues the preloaded next episode as the next
 * item in the player's playlist so playback transitions into it
 * without a reload, and hands its {@link EndTrimMediaSource} back to
 * the engine once the transition has happened.
 *
 * <p>Real playlist implementation on the public Player API: enqueue
 * wraps the preloaded source in an {@link EndTrimMediaSource} and
 * appends it with {@code ExoPlayer.addMediaSource}; seekToNext seeks
 * to it at the stored start position; consume returns the wrapper
 * after the player has moved onto it; clear removes it again while it
 * is not the current item.
 *
 * <p>Degradation vs the private variant: the start position is
 * applied on seekToNext but an automatic end-of-item transition
 * starts the preloaded item at its default position (the public API
 * has no per-item default position for a custom MediaSource), and
 * queue state is a single slot, matching the app's one-episode-ahead
 * preload.
 */
public final class PreloadedMediaItemQueue {

    private final ExoPlayer player;
    @Nullable private MediaItem expectedItem;
    @Nullable private MediaItem queuedItem;
    @Nullable private EndTrimMediaSource queuedSource;
    private long startPositionMs;

    public PreloadedMediaItemQueue(ExoPlayer player) {
        this.player = player;
    }

    public synchronized void expect(MediaItem mediaItem) {
        expectedItem = mediaItem;
    }

    public synchronized boolean isExpected(MediaItem mediaItem) {
        return expectedItem != null && isSameItem(expectedItem, mediaItem);
    }

    public synchronized void enqueue(MediaItem mediaItem, MediaSource mediaSource,
                                     long startPositionMs, long endTrimDurationMs) {
        removeQueuedLocked();
        expectedItem = mediaItem;
        queuedItem = mediaItem;
        queuedSource = new EndTrimMediaSource(mediaSource, endTrimDurationMs);
        this.startPositionMs = Math.max(0, startPositionMs);
        player.addMediaSource(queuedSource);
    }

    /**
     * Returns the queued source if the player has already transitioned
     * onto the preloaded item; the source stays in the playlist and
     * queue state is cleared.
     */
    @Nullable
    public synchronized EndTrimMediaSource consume(MediaItem mediaItem) {
        if (queuedSource == null || queuedItem == null || !isSameItem(queuedItem, mediaItem)) {
            return null;
        }
        int currentIndex = player.getCurrentMediaItemIndex();
        if (currentIndex < 0 || currentIndex >= player.getMediaItemCount()
                || !isSameItem(player.getMediaItemAt(currentIndex), queuedItem)) {
            return null;
        }
        EndTrimMediaSource consumed = queuedSource;
        expectedItem = null;
        queuedItem = null;
        queuedSource = null;
        return consumed;
    }

    public synchronized boolean seekToNext() {
        int queuedIndex = findQueuedIndexLocked();
        if (queuedIndex != -1 && queuedIndex != player.getCurrentMediaItemIndex()) {
            player.seekTo(queuedIndex, startPositionMs);
            player.prepare();
            player.setPlayWhenReady(true);
            return true;
        }
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem();
            return true;
        }
        return false;
    }

    /** Updates the start position used by seekToNext; false if idle. */
    public synchronized boolean setDefaultPositionMs(long positionMs) {
        if (expectedItem == null && queuedItem == null) return false;
        startPositionMs = Math.max(0, positionMs);
        return true;
    }

    public synchronized void setEndTrimDurationMs(long endTrimDurationMs) {
        if (queuedSource != null) queuedSource.setEndTrimDurationMs(endTrimDurationMs);
    }

    public synchronized void clear() {
        removeQueuedLocked();
        expectedItem = null;
    }

    private void removeQueuedLocked() {
        int queuedIndex = findQueuedIndexLocked();
        if (queuedIndex != -1 && queuedIndex != player.getCurrentMediaItemIndex()) {
            player.removeMediaItem(queuedIndex);
        }
        queuedItem = null;
        queuedSource = null;
    }

    private int findQueuedIndexLocked() {
        if (queuedItem == null) return -1;
        for (int i = 0; i < player.getMediaItemCount(); i++) {
            if (isSameItem(player.getMediaItemAt(i), queuedItem)) return i;
        }
        return -1;
    }

    private static boolean isSameItem(@Nullable MediaItem first, @Nullable MediaItem second) {
        if (first == null || second == null) return false;
        if (first.equals(second)) return true;
        if (!Objects.equals(first.mediaId, second.mediaId)) return false;
        if (first.localConfiguration == null || second.localConfiguration == null) return true;
        return Objects.equals(first.localConfiguration.uri, second.localConfiguration.uri);
    }
}
