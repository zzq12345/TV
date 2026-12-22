package androidx.media3.exoplayer.source.preload;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PriorityTaskManager;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.dash.offline.DashDownloader;
import androidx.media3.exoplayer.hls.offline.HlsDownloader;
import androidx.media3.exoplayer.offline.Downloader;
import androidx.media3.exoplayer.offline.ProgressiveDownloader;
import androidx.media3.exoplayer.smoothstreaming.offline.SsDownloader;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Compatibility shim: preloads the currently playing item into the
 * disk cache ahead of the playhead, so seeks/replays and the next
 * session hit the cache instead of the network.
 *
 * <p>Real implementation on top of the public media3 offline
 * downloaders (HLS/DASH/SmoothStreaming/progressive chosen by content
 * type), writing through a {@link CacheDataSource} into the shared
 * cache. Downloading stops once the downloaded fraction covers
 * {@link Options#durationMs} of the item (estimated from the player's
 * duration), on {@link #stop()}, or on {@link #release()}. Failures
 * are swallowed: preload must never disturb playback.
 *
 * <p>Degradation vs the private variant: the renderers factory and
 * priority task manager are accepted but not used (no renderer-based
 * extraction or priority yielding), the duration cap is a byte/segment
 * fraction estimate rather than an exact media-time window, and
 * encrypted/DRM items are skipped by the downloaders themselves.
 */
public final class DiskPreloadManager {

    private final Cache cache;
    private final DataSource.Factory upstreamDataSourceFactory;
    @Nullable private final PriorityTaskManager priorityTaskManager;
    @Nullable private Downloader downloader;
    @Nullable private ExecutorService executor;
    @Nullable private String activeUri;

    private DiskPreloadManager(Builder builder) {
        this.cache = builder.cache;
        this.upstreamDataSourceFactory = builder.upstreamDataSourceFactory;
        this.priorityTaskManager = builder.priorityTaskManager;
    }

    public synchronized void start(ExoPlayer player, MediaItem mediaItem, Options options) {
        if (mediaItem.localConfiguration == null) return;
        String uri = mediaItem.localConfiguration.uri.toString();
        String scheme = mediaItem.localConfiguration.uri.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) return;
        if (uri.equals(activeUri) && downloader != null) return;
        stopLocked();
        long playerDurationMs = player.getDuration();
        double targetFraction = playerDurationMs > 0 && options.durationMs > 0
                ? Math.min(1.0, (double) options.durationMs / playerDurationMs) : 1.0;
        ExecutorService downloadExecutor = Executors.newFixedThreadPool(
                Math.max(1, options.maxThreads));
        Downloader created = createDownloader(mediaItem, downloadExecutor);
        if (created == null) {
            downloadExecutor.shutdown();
            return;
        }
        executor = downloadExecutor;
        downloader = created;
        activeUri = uri;
        Thread thread = new Thread(() -> {
            try {
                created.download((contentLength, bytesDownloaded, percentDownloaded) -> {
                    if (percentDownloaded / 100.0 >= targetFraction) created.cancel();
                });
            } catch (Exception ignored) {
                // Preload is best-effort; playback is unaffected.
            } finally {
                downloadExecutor.shutdown();
                synchronized (DiskPreloadManager.this) {
                    if (downloader == created) {
                        downloader = null;
                        executor = null;
                        activeUri = null;
                    }
                }
            }
        }, "DiskPreloadManager");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        stopLocked();
    }

    public synchronized void release() {
        stopLocked();
    }

    private void stopLocked() {
        if (downloader != null) downloader.cancel();
        if (executor != null) executor.shutdown();
        downloader = null;
        executor = null;
        activeUri = null;
    }

    @Nullable
    private Downloader createDownloader(MediaItem mediaItem, ExecutorService downloadExecutor) {
        // Downloaders require CacheDataSource.Factory specifically;
        // declaring the field as DataSource.Factory does not convert.
        CacheDataSource.Factory cacheDataSourceFactory = new CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamDataSourceFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
        int contentType = Util.inferContentTypeForUriAndMimeType(
                mediaItem.localConfiguration.uri, mediaItem.localConfiguration.mimeType);
        try {
            return switch (contentType) {
                case C.CONTENT_TYPE_HLS -> new HlsDownloader(
                        mediaItem, cacheDataSourceFactory, downloadExecutor);
                case C.CONTENT_TYPE_DASH -> new DashDownloader(
                        mediaItem, cacheDataSourceFactory, downloadExecutor);
                case C.CONTENT_TYPE_SS -> new SsDownloader(
                        mediaItem, cacheDataSourceFactory, downloadExecutor);
                default -> new ProgressiveDownloader(mediaItem, cacheDataSourceFactory);
            };
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static final class Builder {

        private final Cache cache;
        private final DataSource.Factory upstreamDataSourceFactory;
        private final RenderersFactory renderersFactory;
        @Nullable private PriorityTaskManager priorityTaskManager;

        public Builder(Cache cache, DataSource.Factory upstreamDataSourceFactory,
                       RenderersFactory renderersFactory) {
            this.cache = cache;
            this.upstreamDataSourceFactory = upstreamDataSourceFactory;
            this.renderersFactory = renderersFactory;
        }

        public Builder setPriorityTaskManager(PriorityTaskManager priorityTaskManager) {
            this.priorityTaskManager = priorityTaskManager;
            return this;
        }

        public DiskPreloadManager build() {
            return new DiskPreloadManager(this);
        }
    }

    public static final class Options {

        public final long durationMs;
        public final int maxThreads;

        private Options(Builder builder) {
            this.durationMs = builder.durationMs;
            this.maxThreads = builder.maxThreads;
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {

            private long durationMs;
            private int maxThreads = 1;

            public Builder setDurationMs(long durationMs) {
                this.durationMs = Math.max(0, durationMs);
                return this;
            }

            public Builder setMaxThreads(int maxThreads) {
                this.maxThreads = Math.max(1, maxThreads);
                return this;
            }

            public Options build() {
                return new Options(this);
            }
        }
    }
}
