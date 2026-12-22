package androidx.media3.exoplayer.source.preload;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.Consumer;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.EndTrimMediaSource;
import androidx.media3.exoplayer.source.MediaSource;

import com.google.common.base.Supplier;

import java.io.IOException;
import java.util.Objects;

/**
 * Compatibility shim (added for the 5.9.8 port): next-episode preload
 * coordinator, new in upstream 5.9.8. The private variant implements
 * it inside media3; this version composes the public
 * {@link DefaultPreloadManager} with the existing
 * {@link PreloadedMediaItemQueue} / {@link EndTrimMediaSource} shims,
 * which is exactly the flow the 5.9.3 custom build ran on device:
 * register the item with the preload manager, enqueue the completed
 * source as the next playlist item, and hand its end-trim wrapper
 * back on transition.
 *
 * <p>Degradations inherited from those shims: an automatic
 * end-of-item transition starts the preloaded item at its default
 * position (seekToNext applies the stored start position), and the
 * current source's end trim is a timeline wrapper rather than a
 * player-internal trim. {@code canStart} is checked once, up front,
 * instead of being re-polled by the preload manager.
 */
public final class NextMediaItemPreload {

    private final ExoPlayer player;
    private final DefaultPreloadManager preloadManager;
    private final Consumer<MediaItem> onStarted;
    private final Runnable onRemoved;
    private final PreloadedMediaItemQueue queue;

    @Nullable private MediaItem registeredItem;
    @Nullable private Consumer<PreloadException> onError;
    @Nullable private EndTrimMediaSource currentEndingSource;
    private long startPositionMs;
    private long endingMs;

    public NextMediaItemPreload(ExoPlayer player, DefaultPreloadManager preloadManager,
                                Consumer<MediaItem> onStarted, Runnable onRemoved) {
        this.player = player;
        this.preloadManager = preloadManager;
        this.onStarted = onStarted;
        this.onRemoved = onRemoved;
        this.queue = new PreloadedMediaItemQueue(player);
        preloadManager.addListener(new PreloadManagerListener() {
            @Override
            public void onCompleted(MediaItem mediaItem) {
                onPreloadCompleted(mediaItem);
            }

            @Override
            public void onError(PreloadException exception) {
                onPreloadError(exception);
            }
        });
    }

    /**
     * Sets the source for the current playback, wrapping it in an
     * end-trim source when enabled, and drops any registered preload
     * (a fresh playback invalidates the previous next-episode queue;
     * a source taken from {@link #getMediaSourceForPlayback} has
     * already detached its registration).
     */
    public synchronized void setPlaybackSource(MediaSource source, long startPositionMs,
                                               long endingMs, boolean endTrimEnabled) {
        clearLocked();
        currentEndingSource = endTrimEnabled ? new EndTrimMediaSource(source, endingMs) : null;
        player.setMediaSource(currentEndingSource != null ? currentEndingSource : source, startPositionMs);
    }

    public synchronized void preload(MediaItem mediaItem, long startPositionMs, long endingMs,
                                     Supplier<Boolean> canStart, Consumer<PreloadException> onError) {
        clearLocked();
        if (canStart != null && !Boolean.TRUE.equals(canStart.get())) {
            onError.accept(new PreloadException(mediaItem, "Preload cannot start", new IOException("Preload cannot start")));
            return;
        }
        registeredItem = mediaItem;
        this.onError = onError;
        this.startPositionMs = Math.max(0, startPositionMs);
        this.endingMs = endingMs;
        queue.expect(mediaItem);
        onStarted.accept(mediaItem);
        preloadManager.add(mediaItem, 0);
        preloadManager.invalidate();
    }

    @Nullable
    public synchronized MediaItem getRegisteredMediaItem() {
        return registeredItem;
    }

    public synchronized long getStartPositionMs() {
        return registeredItem == null ? 0 : startPositionMs;
    }

    /**
     * Returns the preloaded source if {@code mediaItem} is the
     * registered preload (manual start of the next episode), detaching
     * the registration; otherwise clears any preload and returns null
     * so the caller builds a fresh source.
     */
    @Nullable
    public synchronized MediaSource getMediaSourceForPlayback(MediaItem mediaItem) {
        if (registeredItem != null && isSameItem(registeredItem, mediaItem)) {
            MediaSource preloaded = preloadManager.getMediaSource(registeredItem);
            if (preloaded != null) {
                detachLocked();
                return preloaded;
            }
        }
        clearLocked();
        return null;
    }

    public synchronized boolean seekToNext() {
        return queue.seekToNext();
    }

    public synchronized boolean setDefaultPositionMs(long positionMs) {
        if (registeredItem == null) return false;
        startPositionMs = Math.max(0, positionMs);
        queue.setDefaultPositionMs(positionMs);
        return true;
    }

    /** Updates the end trim of the preloaded (next) item. */
    public synchronized void setEndTrimDurationMs(long endingMs) {
        this.endingMs = endingMs;
        queue.setEndTrimDurationMs(endingMs);
    }

    /** Updates the end trim of the currently playing item. */
    public synchronized void setCurrentEndTrimDurationMs(long endingMs) {
        if (currentEndingSource != null) currentEndingSource.setEndTrimDurationMs(endingMs);
    }

    public synchronized boolean isCurrentEndTrimActive() {
        return currentEndingSource != null && currentEndingSource.isEndTrimActive();
    }

    public synchronized long getCurrentOriginalDurationMs() {
        return currentEndingSource == null ? C.TIME_UNSET : currentEndingSource.getOriginalDurationMs();
    }

    /**
     * If playback has transitioned onto the registered preload item,
     * adopts its end-trim source as the current source and returns
     * the transition details; otherwise returns null.
     */
    @Nullable
    public synchronized Transition consume(Player.PositionInfo previousPosition, Player.PositionInfo position) {
        if (registeredItem == null) return null;
        if (position.mediaItem != null && !isSameItem(registeredItem, position.mediaItem)) return null;
        EndTrimMediaSource consumed = queue.consume(registeredItem);
        if (consumed == null) return null;
        MediaItem item = registeredItem;
        currentEndingSource = consumed;
        long previousDurationMs = previousDurationMs(previousPosition);
        detachLocked();
        return new Transition(consumed, item, previousPosition.positionMs, previousDurationMs);
    }

    public synchronized void clear() {
        clearLocked();
    }

    public synchronized void release() {
        clearLocked();
        currentEndingSource = null;
    }

    private void onPreloadCompleted(MediaItem mediaItem) {
        synchronized (this) {
            if (registeredItem == null || !isSameItem(registeredItem, mediaItem)) return;
            MediaSource source = preloadManager.getMediaSource(registeredItem);
            if (source != null && queue.isExpected(registeredItem)) {
                queue.enqueue(registeredItem, source, startPositionMs, endingMs);
            }
        }
    }

    private void onPreloadError(PreloadException exception) {
        Consumer<PreloadException> error;
        synchronized (this) {
            if (registeredItem == null || !isSameItem(registeredItem, exception.mediaItem)) return;
            error = onError;
            clearLocked();
        }
        if (error != null) error.accept(exception);
    }

    /** Detaches the registration without touching the queued source. */
    private void detachLocked() {
        if (registeredItem != null) preloadManager.remove(registeredItem);
        registeredItem = null;
        onError = null;
        onRemoved.run();
    }

    private void clearLocked() {
        queue.clear();
        if (registeredItem != null) detachLocked();
    }

    private long previousDurationMs(Player.PositionInfo previousPosition) {
        Timeline timeline = player.getCurrentTimeline();
        int windowIndex = previousPosition.windowIndex;
        if (timeline.isEmpty() || windowIndex < 0 || windowIndex >= timeline.getWindowCount()) {
            return C.TIME_UNSET;
        }
        return timeline.getWindow(windowIndex, new Timeline.Window()).getDurationMs();
    }

    private static boolean isSameItem(@Nullable MediaItem first, @Nullable MediaItem second) {
        if (first == null || second == null) return false;
        if (first.equals(second)) return true;
        if (!Objects.equals(first.mediaId, second.mediaId)) return false;
        if (first.localConfiguration == null || second.localConfiguration == null) return true;
        return Objects.equals(first.localConfiguration.uri, second.localConfiguration.uri);
    }

    /** A completed transition onto the preloaded item. */
    public final class Transition {

        public final EndTrimMediaSource source;
        public final MediaItem mediaItem;
        public final long previousPositionMs;
        public final long previousDurationMs;

        private Transition(EndTrimMediaSource source, MediaItem mediaItem,
                           long previousPositionMs, long previousDurationMs) {
            this.source = source;
            this.mediaItem = mediaItem;
            this.previousPositionMs = previousPositionMs;
            this.previousDurationMs = previousDurationMs;
        }

        /** Removes the previous item(s) ahead of the current one. */
        public void removePreviousMediaItem() {
            int index = player.getCurrentMediaItemIndex();
            if (index > 0) player.removeMediaItems(0, index);
        }
    }
}
