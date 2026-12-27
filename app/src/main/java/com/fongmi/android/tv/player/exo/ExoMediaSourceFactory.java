package com.fongmi.android.tv.player.exo;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaSegment;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.LocalClearKeyLicense;
import androidx.media3.common.util.PlaybackRequestHeaders;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.ProgressiveIsoCache;
import androidx.media3.datasource.ResolvingDataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheKeyFactory;
import androidx.media3.datasource.cache.CacheEvictor;
import androidx.media3.datasource.cache.CacheSpan;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider;
import androidx.media3.exoplayer.drm.DrmSessionManager;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.drm.FrameworkMediaDrm;
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.libass.LibassPlaybackSession;
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2;
import androidx.media3.exoplayer.source.ContentTypeResolvingMediaSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.preload.MediaSourceFactorySupplier;
import androidx.media3.exoplayer.text.SubtitleTranscript;
import androidx.media3.exoplayer.text.SubtitleTranscriptParserFactory;
import androidx.media3.exoplayer.text.SubtitleTranscriptSession;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.text.SubtitleParser;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.player.extractor.SabrSource;
import com.fongmi.android.tv.player.media.ConcatenatingUrl;
import com.fongmi.android.tv.player.media.MediaItemFactory;
import com.fongmi.android.tv.player.media.PlaybackCacheKey;
import com.fongmi.android.tv.player.sabr.SabrLoader;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Auth;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Task;
import com.github.catvod.utils.UriUtil;

import java.io.File;
import java.util.List;
import java.util.TreeSet;
import java.util.Map;
import java.util.function.UnaryOperator;

import okhttp3.Call;

public class ExoMediaSourceFactory implements MediaSource.Factory {

    private static final int CACHE_SPACE_PERCENT = 80;

    static final DefaultLoadErrorHandlingPolicy SABR_LOAD_POLICY = new DefaultLoadErrorHandlingPolicy() {
        @Override
        public long getRetryDelayMsFor(@NonNull LoadErrorInfo info) {
            if (SabrSource.verificationError(info.exception) != null) return C.TIME_UNSET;
            return super.getRetryDelayMsFor(info);
        }
    };

    private static StandaloneDatabaseProvider databaseProvider;
    private static Cache cache;
    private static MutableLruCacheEvictor evictor;
    private static long cacheLimit;

    private final DefaultMediaSourceFactory defaultMediaSourceFactory;
    private final LibassPlaybackSession libassPlaybackSession;
    private final SubtitleTranscriptSession subtitleTranscriptSession;
    @Nullable private final Cache sourceCache;
    @Nullable private final DataSource.Factory upstreamFactory;
    @Nullable private DrmSessionManagerProvider drmProvider;
    private LoadErrorHandlingPolicy loadErrorHandlingPolicy;

    private ExoMediaSourceFactory(LibassPlaybackSession libassPlaybackSession, SubtitleTranscriptSession subtitleTranscriptSession, LoadErrorHandlingPolicy loadErrorHandlingPolicy, @Nullable Cache sourceCache, @Nullable DataSource.Factory upstreamFactory) {
        this.sourceCache = sourceCache;
        this.upstreamFactory = upstreamFactory;
        this.libassPlaybackSession = libassPlaybackSession;
        this.subtitleTranscriptSession = subtitleTranscriptSession;
        this.loadErrorHandlingPolicy = loadErrorHandlingPolicy;
        this.defaultMediaSourceFactory = new DefaultMediaSourceFactory(App.get(), createDefaultExtractorsFactory())
                .setDrmSessionManagerProvider(new ClearKeyAwareDrmSessionManagerProvider(null));
    }

    static MediaSourceFactorySupplier supplier(LibassPlaybackSession libassPlaybackSession, SubtitleTranscriptSession subtitleTranscriptSession, LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
        return new MediaSourceFactorySupplier() {
            @Nullable private Cache cache;
            @Nullable private DataSource.Factory upstream;

            @NonNull
            @Override
            public MediaSourceFactorySupplier setCache(@Nullable Cache cache) {
                this.cache = cache;
                return this;
            }

            @NonNull
            @Override
            public MediaSourceFactorySupplier setDataSourceFactory(@Nullable DataSource.Factory dataSourceFactory) {
                this.upstream = dataSourceFactory;
                return this;
            }

            @Override
            public MediaSource.Factory get() {
                return new ExoMediaSourceFactory(libassPlaybackSession, subtitleTranscriptSession, loadErrorHandlingPolicy, cache, upstream);
            }
        };
    }

    static DataSource.Factory createUpstreamDataSourceFactory(Map<String, String> headers, Auth.Context auth) {
        DataSource.Factory upstream = createUpstreamDataSourceFactory(headers, OkHttp.player(auth));
        if (auth == null || !auth.isSmb()) return upstream;
        Map<String, String> requestHeaders = headers == null ? Map.of() : headers;
        return new ResolvingDataSource.Factory(upstream, new ResolvingDataSource.Resolver() {
            @Override
            public DataSpec resolveDataSpec(DataSpec dataSpec) {
                String url = dataSpec.uri.toString();
                String resolved = auth.getUrl(url, requestHeaders);
                return url.equals(resolved) ? dataSpec : dataSpec.withUri(Uri.parse(resolved));
            }

            @Override
            public Uri resolveReportedUri(Uri uri) {
                return Auth.stripSmbUserInfo(uri);
            }
        });
    }

    private static DataSource.Factory createUpstreamDataSourceFactory(Map<String, String> headers, Call.Factory calls) {
        HttpDataSource.Factory factory = new OkHttpDataSource.Factory(calls);
        factory.setDefaultRequestProperties(headers == null ? Map.of() : headers);
        return new ResolvingDataSource.Factory(new DefaultDataSource.Factory(App.get(), factory), ExoMediaSourceFactory::resolveProxy);
    }

    private static DataSpec resolveProxy(DataSpec dataSpec) {
        Uri uri = UrlUtil.resolveProxy(dataSpec.uri);
        return uri == dataSpec.uri ? dataSpec : dataSpec.withUri(uri);
    }

    public static DataSource.Factory createDataSourceFactory(Map<String, String> headers) {
        return createDataSourceFactory(headers, null);
    }

    public static DataSource.Factory createDataSourceFactory(Map<String, String> headers, Auth.Context auth) {
        // Upstream 5.9.8: read-only disk cache keyed by headers/auth
        // (PlaybackCacheKey). Custom: app-layer ad filtering outside
        // the cache, so the cached playlist stays raw and is rewritten
        // on read. Both are kept.
        return wrapAdblock(createCachedDataSourceFactory(createUpstreamDataSourceFactory(headers, auth), getCache(), PlaybackCacheKey.create(headers, auth)));
    }

    // App-layer ad filtering (Exo only; mpv fetches URLs itself and has no
    // playlist-rewrite hook). Off means no wrapper at all, zero impact.
    private static DataSource.Factory wrapAdblock(DataSource.Factory factory) {
        return Setting.isAdblock() ? AdblockDataSource.wrap(factory) : factory;
    }

    private static DataSource.Factory createCachedDataSourceFactory(DataSource.Factory upstream, Cache sharedCache, CacheKeyFactory cacheKeyFactory) {
        // Read-only (no cache write sink), matching upstream's
        // ProgressiveIsoCache.withReadOnlyCache, which the shim does
        // not provide; withDiskCache is the identity in the shim and
        // only documents the ISO-cache degradation.
        CacheDataSource.Factory factory = new CacheDataSource.Factory().setCache(sharedCache).setUpstreamDataSourceFactory(upstream).setCacheWriteDataSinkFactory(null).setCacheKeyFactory(cacheKeyFactory).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
        return ProgressiveIsoCache.withDiskCache(factory, sharedCache);
    }

    public static DataSource.Factory createDataSourceFactoryForMediaItem(MediaItem item) {
        return createDataSourceFactory(PlaybackRequestHeaders.from(item), ExoUtil.extractAuth(item));
    }

    public static DataSource.Factory createDataSourceFactoryForMediaItem(MediaItem item, UnaryOperator<Call> track) {
        Map<String, String> headers = PlaybackRequestHeaders.from(item);
        Auth.Context auth = ExoUtil.extractAuth(item);
        Call.Factory client = OkHttp.player(auth);
        Call.Factory calls = request -> track.apply(client.newCall(request));
        return createCachedDataSourceFactory(createUpstreamDataSourceFactory(headers, calls), getCache(), PlaybackCacheKey.create(headers, auth));
    }

    /**
     * Build the shared disk cache and the player OkHttp client off
     * the main thread, ahead of the first start. Both are lazy
     * singletons otherwise first touched inside createMediaSource
     * on the main thread (SimpleCache scans its directory and
     * opens its SQLite database; the client builds its SSL
     * context), serially delaying the first prepare of the
     * process on low-end boxes. Called from engine construction,
     * which precedes the detail/playerContent network waits, so
     * the work overlaps them. Failure is ignored: the lazy path
     * retries on first real use, exactly as before.
     */
    static void warmUpAsync() {
        Task.execute(() -> {
            try {
                getCache();
                OkHttp.player();
            } catch (RuntimeException ignored) {
                // Warm-up only; first playback builds them lazily.
            }
        });
    }

    public static synchronized Cache getCache() {
        if (cache != null) return cache;
        File dir = Path.exoCache();
        cacheLimit = PreloadSetting.getSizeBytes();
        evictor = new MutableLruCacheEvictor(getMaxCacheSize(dir, cacheLimit));
        return cache = new SimpleCache(dir, evictor, getDatabaseProvider());
    }

    static synchronized void updateCacheLimit() {
        long limit = PreloadSetting.getSizeBytes();
        if (cache == null || limit == cacheLimit) return;
        evictor.setMaxBytes(cache, getMaxCacheSize(Path.exoCache(), limit));
        cacheLimit = limit;
    }

    private static StandaloneDatabaseProvider getDatabaseProvider() {
        if (databaseProvider == null) databaseProvider = new StandaloneDatabaseProvider(App.get());
        return databaseProvider;
    }

    private static long getMaxCacheSize(File dir, long maxCacheBytes) {
        long availableBytes = Math.max(0, Path.available(dir));
        if (availableBytes >= maxCacheBytes * 100 / CACHE_SPACE_PERCENT) return maxCacheBytes;
        long usedBytes = Path.size(dir);
        long storageBudget = (usedBytes + availableBytes) * CACHE_SPACE_PERCENT / 100;
        return Math.min(maxCacheBytes, storageBudget);
    }

    @NonNull
    @Override
    public MediaSource.Factory setDrmSessionManagerProvider(@NonNull DrmSessionManagerProvider drmSessionManagerProvider) {
        this.drmProvider = drmSessionManagerProvider;
        return this;
    }

    @NonNull
    @Override
    public MediaSource.Factory setLoadErrorHandlingPolicy(@NonNull LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
        this.loadErrorHandlingPolicy = loadErrorHandlingPolicy;
        return this;
    }

    @NonNull
    @Override
    public @C.ContentType int[] getSupportedTypes() {
        return defaultMediaSourceFactory.getSupportedTypes();
    }

    @NonNull
    @Override
    public MediaSource createMediaSource(@NonNull MediaItem mediaItem) {
        // Degraded vs upstream: LibassPlaybackSession.createMediaSource
        // / SourceFactory and ConcatenatingMediaSource2
        // .createFromMediaItem are private-variant APIs. The 5.9.3
        // custom structure is kept instead: transcript-bound source,
        // segments re-parsed from the concatenating URI (the public
        // RequestMetadata cannot carry them, see MediaSegment shim),
        // libass components folded into the extractors/parser
        // factories. Upstream behaviours preserved: SABR loader and
        // load policy, header/auth cache key, per-segment CMG
        // configuration, ClearKey local licence handling, adblock.
        SubtitleTranscript transcript = new SubtitleTranscript(mediaItem);
        DataSource.Factory upstream = createPlaybackDataSource(mediaItem);
        MediaSource.Factory factory = createConfiguredSourceFactory(mediaItem, transcript, upstream);
        List<MediaSegment> segments = mediaItem.localConfiguration == null ? List.of()
                : ConcatenatingUrl.parse(mediaItem.localConfiguration.uri.toString(), UriUtil::uri);
        MediaSource source = segments.isEmpty() ? factory.createMediaSource(mediaItem)
                : createConcatenatingMediaSource(mediaItem, factory, segments);
        return subtitleTranscriptSession.bindToSource(source, transcript);
    }

    private MediaSource createConcatenatingMediaSource(MediaItem mediaItem, MediaSource.Factory factory, List<MediaSegment> segments) {
        ConcatenatingMediaSource2.Builder builder = new ConcatenatingMediaSource2.Builder().setMediaItem(mediaItem);
        for (MediaSegment segment : segments) {
            MediaItem segmentItem = MediaItemFactory.withCmgConfiguration(mediaItem.buildUpon().setUri(segment.uri).build());
            builder.add(factory.createMediaSource(segmentItem), segment.durationMs);
        }
        // Degraded: public MediaSource has no getSideloadedSubtitleSupport
        // to declare MEDIA_ITEM_CONFIGURATION on the wrapping source;
        // ExoPlayerEngine takes that path for manual subtitles instead.
        return builder.build();
    }

    private DataSource.Factory createPlaybackDataSource(MediaItem mediaItem) {
        Map<String, String> headers = PlaybackRequestHeaders.from(mediaItem);
        Auth.Context auth = ExoUtil.extractAuth(mediaItem);
        DataSource.Factory upstream = upstreamFactory == null ? createUpstreamDataSourceFactory(headers, auth)
                // A supplier-provided upstream (preload manager) may not
                // resolve proxy:// URIs; upstream does that in the
                // media-source factory (setMediaUriResolver, private),
                // here it stays in the data source layer.
                : new ResolvingDataSource.Factory(upstreamFactory, ExoMediaSourceFactory::resolveProxy);
        if (mediaItem.localConfiguration != null && mediaItem.localConfiguration.tag instanceof SabrSource sabr) {
            return new SabrLoader(sabr, OkHttp.player()).wrap(upstream);
        }
        Cache sharedCache = sourceCache == null ? getCache() : sourceCache;
        return wrapAdblock(createCachedDataSourceFactory(upstream, sharedCache, PlaybackCacheKey.create(headers, auth)));
    }

    private MediaSource.Factory createConfiguredSourceFactory(MediaItem mediaItem, SubtitleTranscript transcript, DataSource.Factory dataSourceFactory) {
        boolean sabr = mediaItem.localConfiguration != null && mediaItem.localConfiguration.tag instanceof SabrSource;
        // Degraded: public DefaultExtractorsFactory has no setMp4ClearKeys,
        // so locally configured ClearKey keys are not handed to the MP4
        // extractor; ClearKey content relying on that path will not
        // decrypt (DRM configuration on the MediaItem is unaffected,
        // and local ClearKey licences are answered in-process below).
        ExtractorsFactory extractorsFactory = createDefaultExtractorsFactory();
        SubtitleParser.Factory subtitleParserFactory;
        if (libassPlaybackSession.isAvailable()) {
            LibassPlaybackSession.MediaComponents components = libassPlaybackSession.createMediaComponentsForSource(extractorsFactory, transcript);
            extractorsFactory = components.extractorsFactory;
            subtitleParserFactory = components.subtitleParserFactory;
        } else {
            subtitleParserFactory = new SubtitleTranscriptParserFactory(transcript);
        }
        // Degraded: public DefaultMediaSourceFactory has neither
        // setProgressiveLiveFromMediaItem (progressive live streams
        // use the default live handling instead of the TV-channel
        // tuning) nor enableSideloadedSubtitleAddition (external
        // subtitles are registered from the MediaItem's
        // subtitleConfigurations when the transcript is created;
        // dynamically added subtitles go through a MediaItem rebuild,
        // which re-registers them). ContentTypeResolvingMediaSource
        // .withManifestReuse is also private, so a probed manifest
        // may be fetched again by the delegate (the disk cache
        // usually absorbs the second fetch).
        DefaultMediaSourceFactory factory = new DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
                .setDrmSessionManagerProvider(new ClearKeyAwareDrmSessionManagerProvider(drmProvider))
                .setSubtitleParserFactory(subtitleParserFactory);
        factory.setLoadErrorHandlingPolicy(sabr ? SABR_LOAD_POLICY : loadErrorHandlingPolicy);
        // DASH manifest tolerance: an MPD with raw "&" in its segment
        // URLs is not valid XML and Media3 refuses it outright
        // ("Manifest Malformed / unterminated entity ref"). Items
        // resolved as DASH get the same default factory over a
        // repairing data source (MpdRepairDataSource), so sideloaded
        // subtitles, DRM and the load policy behave as before; every
        // other type keeps the plain factory.
        DefaultMediaSourceFactory dashFactory = new DefaultMediaSourceFactory(
                MpdRepairDataSource.wrap(dataSourceFactory), extractorsFactory)
                .setDrmSessionManagerProvider(new ClearKeyAwareDrmSessionManagerProvider(drmProvider))
                .setSubtitleParserFactory(subtitleParserFactory);
        dashFactory.setLoadErrorHandlingPolicy(sabr ? SABR_LOAD_POLICY : loadErrorHandlingPolicy);
        // AVS+ / AVS2 / AVS3 hardware decoding: Media3's TS reader drops
        // the AVS stream types, so HLS items route to an HlsMediaSource
        // factory whose TS extractor recognises them and labels the track
        // with the box hardware decoder's MIME type (AvsHardware). Public
        // DefaultMediaSourceFactory has no HLS extractor-factory setter,
        // hence the explicit routing, mirroring the DASH repair above.
        // Subtitle parsing during extraction defaults on in
        // DefaultMediaSourceFactory, so it is set on here too; chunkless
        // preparation matches its HLS setup.
        HlsMediaSource.Factory hlsFactory = new HlsMediaSource.Factory(dataSourceFactory)
                .setExtractorFactory(new AvsHardware.HlsExtractorFactoryWrapper())
                .setDrmSessionManagerProvider(new ClearKeyAwareDrmSessionManagerProvider(drmProvider))
                .setSubtitleParserFactory(subtitleParserFactory)
                .experimentalParseSubtitlesDuringExtraction(true)
                .setAllowChunklessPreparation(true);
        hlsFactory.setLoadErrorHandlingPolicy(sabr ? SABR_LOAD_POLICY : loadErrorHandlingPolicy);
        return new ContentTypeResolvingMediaSource.Factory(
                new DashAwareMediaSourceFactory(factory, dashFactory, hlsFactory), dataSourceFactory);
    }

    public static MediaSource.Factory createAudioClipSourceFactory(DataSource.Factory dataSource) {
        // Degraded: no shared Matroska cue index (private API absent
        // from public media3); the extractor reads cues itself.
        var extractors = createDefaultExtractorsFactory();
        return new ContentTypeResolvingMediaSource.Factory(new DefaultMediaSourceFactory(dataSource, extractors)
                .setDrmSessionManagerProvider(new ClearKeyAwareDrmSessionManagerProvider(null)), dataSource);
    }

    private static ExtractorsFactory createDefaultExtractorsFactory() {
        // Degraded: public DefaultExtractorsFactory/MatroskaExtractor have
        // no setMatroskaExtractorFlagsForHttpSources /
        // FLAG_DEFER_SEEK_FOR_CUES, so HTTP Matroska sources seek for
        // cues eagerly (an extra range request) instead of deferring.
        // Wrapped so progressive MPEG-TS recognises AVS+ / AVS2 / AVS3
        // and routes it to the box hardware decoder (AvsHardware); every
        // other container extractor passes through unchanged.
        return new AvsHardware.ExtractorsFactoryWrapper(new DefaultExtractorsFactory());
    }

    /**
     * Routes items the content-type resolver labelled DASH to the
     * factory whose data source repairs malformed MPDs, and items it
     * labelled HLS to the factory whose TS extractor recognises
     * AVS+ / AVS2 / AVS3 for the box hardware decoder; everything else
     * delegates unchanged. The resolver normalises every DASH/HLS
     * signal (.mpd/.m3u8 path, format markers, probed manifest) to
     * {@link MimeTypes#APPLICATION_MPD} / {@link MimeTypes#APPLICATION_M3U8}
     * before delegating, so the mime check is the whole routing rule.
     *
     * <p>HLS items carrying sideloaded subtitles, a clipping
     * configuration or an ads configuration stay on the default
     * factory: DefaultMediaSourceFactory merges/wraps those around the
     * HLS source, and the raw HlsMediaSource factory does not, so
     * routing them would silently drop external subtitles. The cost
     * is that an AVS HLS stream with external subtitles keeps the old
     * behaviour (no AVS track); plain AVS live/VOD HLS gets hardware
     * decoding.
     */
    private static final class DashAwareMediaSourceFactory implements MediaSource.Factory {

        private final MediaSource.Factory delegate;
        private final MediaSource.Factory dashDelegate;
        private final MediaSource.Factory hlsDelegate;

        DashAwareMediaSourceFactory(MediaSource.Factory delegate, MediaSource.Factory dashDelegate,
                                    MediaSource.Factory hlsDelegate) {
            this.delegate = delegate;
            this.dashDelegate = dashDelegate;
            this.hlsDelegate = hlsDelegate;
        }

        @NonNull
        @Override
        public MediaSource.Factory setDrmSessionManagerProvider(@NonNull DrmSessionManagerProvider provider) {
            DrmSessionManagerProvider clearKeyAware = new ClearKeyAwareDrmSessionManagerProvider(provider);
            delegate.setDrmSessionManagerProvider(clearKeyAware);
            dashDelegate.setDrmSessionManagerProvider(clearKeyAware);
            hlsDelegate.setDrmSessionManagerProvider(clearKeyAware);
            return this;
        }

        @NonNull
        @Override
        public MediaSource.Factory setLoadErrorHandlingPolicy(@NonNull LoadErrorHandlingPolicy policy) {
            delegate.setLoadErrorHandlingPolicy(policy);
            dashDelegate.setLoadErrorHandlingPolicy(policy);
            hlsDelegate.setLoadErrorHandlingPolicy(policy);
            return this;
        }

        @NonNull
        @Override
        public @C.ContentType int[] getSupportedTypes() {
            return delegate.getSupportedTypes();
        }

        @NonNull
        @Override
        public MediaSource createMediaSource(@NonNull MediaItem mediaItem) {
            if (mediaItem.localConfiguration == null) return delegate.createMediaSource(mediaItem);
            String mimeType = mediaItem.localConfiguration.mimeType;
            if (MimeTypes.APPLICATION_MPD.equals(mimeType)) {
                return dashDelegate.createMediaSource(mediaItem);
            }
            if (MimeTypes.APPLICATION_M3U8.equals(mimeType) && canRouteHls(mediaItem)) {
                return hlsDelegate.createMediaSource(mediaItem);
            }
            return delegate.createMediaSource(mediaItem);
        }

        private static boolean canRouteHls(MediaItem mediaItem) {
            if (!mediaItem.localConfiguration.subtitleConfigurations.isEmpty()) return false;
            if (mediaItem.localConfiguration.adsConfiguration != null) return false;
            MediaItem.ClippingConfiguration clipping = mediaItem.clippingConfiguration;
            return clipping.startPositionMs == 0
                    && clipping.endPositionMs == C.TIME_END_OF_SOURCE
                    && !clipping.relativeToDefaultPosition
                    && clipping.startsAtKeyFrame;
        }
    }

    /**
     * Live configs (#KODIPROP license_key, spider drm fields) carry
     * ClearKey material locally: the "license URI" on the MediaItem is
     * the ClearKey license JSON itself (or hex kid:key pairs), not a
     * server URL. The default provider would hand it to
     * HttpMediaDrmCallback, which tries to fetch the JSON as a URL and
     * fails with ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED
     * (MalformedURLException: no protocol). Detect local ClearKey
     * material and answer the key request in-process via
     * LocalMediaDrmCallback; everything else (Widevine/PlayReady
     * license URLs) delegates unchanged -- to the provider set through
     * {@link #setDrmSessionManagerProvider} when present, else the
     * default provider.
     */
    private static final class ClearKeyAwareDrmSessionManagerProvider implements DrmSessionManagerProvider {

        private final DrmSessionManagerProvider delegate;

        ClearKeyAwareDrmSessionManagerProvider(@Nullable DrmSessionManagerProvider delegate) {
            this.delegate = delegate == null ? new DefaultDrmSessionManagerProvider() : delegate;
        }

        @NonNull
        @Override
        public DrmSessionManager get(@NonNull MediaItem mediaItem) {
            MediaItem.DrmConfiguration configuration = mediaItem.localConfiguration == null
                    ? null : mediaItem.localConfiguration.drmConfiguration;
            if (configuration != null && configuration.licenseUri != null) {
                byte[] licenseResponse = LocalClearKeyLicense.toLicenseResponse(
                        configuration.licenseUri.toString());
                if (licenseResponse != null) {
                    return new DefaultDrmSessionManager.Builder()
                            .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                            .setMultiSession(configuration.multiSession)
                            .build(new LocalMediaDrmCallback(licenseResponse));
                }
            }
            return delegate.get(mediaItem);
        }
    }

    /**
     * Least-recently-used cache evictor with a mutable size cap.
     * Public LeastRecentlyUsedCacheEvictor has a final maxBytes and
     * no setMaxBytes, so the 5.9.8 cache-limit setting needs this
     * app-side equivalent; eviction semantics match the public one.
     */
    private static final class MutableLruCacheEvictor implements CacheEvictor {

        private final TreeSet<CacheSpan> leastRecentlyUsed = new TreeSet<>(
                (lhs, rhs) -> {
                    int result = Long.compare(lhs.lastTouchTimestamp, rhs.lastTouchTimestamp);
                    if (result != 0) return result;
                    result = lhs.key.compareTo(rhs.key);
                    return result != 0 ? result : Long.compare(lhs.position, rhs.position);
                });
        private long maxBytes;
        private long currentSize;

        MutableLruCacheEvictor(long maxBytes) {
            this.maxBytes = maxBytes;
        }

        void setMaxBytes(Cache cache, long maxBytes) {
            this.maxBytes = maxBytes;
            evictCache(cache, 0);
        }

        @Override
        public boolean requiresCacheSpanTouches() {
            return true;
        }

        @Override
        public void onCacheInitialized() {
        }

        @Override
        public void onStartFile(Cache cache, String key, long position, long length) {
            if (length != C.LENGTH_UNSET) evictCache(cache, length);
        }

        @Override
        public void onSpanAdded(Cache cache, CacheSpan span) {
            leastRecentlyUsed.add(span);
            currentSize += span.length;
            evictCache(cache, 0);
        }

        @Override
        public void onSpanRemoved(Cache cache, CacheSpan span) {
            leastRecentlyUsed.remove(span);
            currentSize -= span.length;
        }

        @Override
        public void onSpanTouched(Cache cache, CacheSpan oldSpan, CacheSpan newSpan) {
            onSpanRemoved(cache, oldSpan);
            onSpanAdded(cache, newSpan);
        }

        private void evictCache(Cache cache, long requiredSpace) {
            while (currentSize + requiredSpace > maxBytes && !leastRecentlyUsed.isEmpty()) {
                cache.removeSpan(leastRecentlyUsed.first());
            }
        }
    }
}
