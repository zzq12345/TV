package com.fongmi.android.tv.player.exo;

import androidx.annotation.NonNull;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.util.LocalClearKeyLicense;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.ProgressiveIsoCache;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider;
import androidx.media3.exoplayer.drm.DrmSessionManager;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.drm.FrameworkMediaDrm;
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback;
import androidx.media3.exoplayer.libass.LibassPlaybackSession;
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2;
import androidx.media3.exoplayer.source.ContentTypeResolvingMediaSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.preload.MediaSourceFactorySupplier;
import androidx.media3.exoplayer.text.SubtitleTranscript;
import androidx.media3.exoplayer.text.SubtitleTranscriptParserFactory;
import androidx.media3.exoplayer.text.SubtitleTranscriptSession;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.text.SubtitleParser;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.player.media.ConcatenatingUrl;
import com.fongmi.android.tv.setting.PreloadSetting;
import com.fongmi.android.tv.setting.Setting;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Auth;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.UriUtil;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import okhttp3.Call;

public class ExoMediaSourceFactory implements MediaSource.Factory {

    private static final int CACHE_SPACE_PERCENT = 80;

    private static StandaloneDatabaseProvider databaseProvider;
    private static Cache cache;

    private final DefaultMediaSourceFactory defaultMediaSourceFactory;
    private final LibassPlaybackSession libassPlaybackSession;
    private final SubtitleTranscriptSession subtitleTranscriptSession;

    private ExoMediaSourceFactory(LibassPlaybackSession libassPlaybackSession, SubtitleTranscriptSession subtitleTranscriptSession) {
        this.libassPlaybackSession = libassPlaybackSession;
        this.subtitleTranscriptSession = subtitleTranscriptSession;
        this.defaultMediaSourceFactory = new DefaultMediaSourceFactory(App.get(), createDefaultExtractorsFactory())
                .setDrmSessionManagerProvider(new ClearKeyAwareDrmSessionManagerProvider());
    }

    static MediaSourceFactorySupplier supplier(LibassPlaybackSession libassPlaybackSession, SubtitleTranscriptSession subtitleTranscriptSession) {
        return new MediaSourceFactorySupplier() {
            @NonNull
            @Override
            public MediaSourceFactorySupplier setCache(Cache cache) {
                return this;
            }

            @NonNull
            @Override
            public MediaSourceFactorySupplier setDataSourceFactory(DataSource.Factory dataSourceFactory) {
                return this;
            }

            @Override
            public MediaSource.Factory get() {
                return new ExoMediaSourceFactory(libassPlaybackSession, subtitleTranscriptSession);
            }
        };
    }

    static DataSource.Factory createUpstreamDataSourceFactory(Map<String, String> headers, Auth.Context auth) {
        return createUpstreamDataSourceFactory(headers, OkHttp.player(auth));
    }

    private static DataSource.Factory createUpstreamDataSourceFactory(Map<String, String> headers, Call.Factory calls) {
        HttpDataSource.Factory factory = new OkHttpDataSource.Factory(calls);
        factory.setDefaultRequestProperties(headers == null ? Map.of() : headers);
        return new DefaultDataSource.Factory(App.get(), factory);
    }

    public static DataSource.Factory createDataSourceFactory(Map<String, String> headers) {
        return createDataSourceFactory(headers, null);
    }

    public static DataSource.Factory createDataSourceFactory(Map<String, String> headers, Auth.Context auth) {
        return wrapAdblock(createCachedDataSourceFactory(createUpstreamDataSourceFactory(headers, auth)));
    }

    // App-layer ad filtering (Exo only; mpv fetches URLs itself and has no
    // playlist-rewrite hook). Off means no wrapper at all, zero impact.
    private static DataSource.Factory wrapAdblock(DataSource.Factory factory) {
        return Setting.isAdblock() ? AdblockDataSource.wrap(factory) : factory;
    }

    private static DataSource.Factory createCachedDataSourceFactory(DataSource.Factory upstream) {
        Cache sharedCache = getCache();
        CacheDataSource.Factory factory = new CacheDataSource.Factory().setCache(sharedCache).setUpstreamDataSourceFactory(upstream).setCacheWriteDataSinkFactory(null).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
        return ProgressiveIsoCache.withDiskCache(factory, sharedCache);
    }

    public static DataSource.Factory createDataSourceFactoryForMediaItem(MediaItem item) {
        return createDataSourceFactory(ExoUtil.extractHeaders(item), ExoUtil.extractAuth(item));
    }

    public static DataSource.Factory createDataSourceFactoryForMediaItem(MediaItem item, UnaryOperator<Call> track) {
        Call.Factory client = OkHttp.player(ExoUtil.extractAuth(item));
        Call.Factory calls = request -> track.apply(client.newCall(request));
        return createCachedDataSourceFactory(createUpstreamDataSourceFactory(ExoUtil.extractHeaders(item), calls));
    }

    public static synchronized Cache getCache() {
        if (cache != null) return cache;
        File dir = Path.exoCache();
        return cache = new SimpleCache(dir, new LeastRecentlyUsedCacheEvictor(getMaxCacheSize(dir)), getDatabaseProvider());
    }

    private static StandaloneDatabaseProvider getDatabaseProvider() {
        if (databaseProvider == null) databaseProvider = new StandaloneDatabaseProvider(App.get());
        return databaseProvider;
    }

    private static long getMaxCacheSize(File dir) {
        long availableBytes = Math.max(0, Path.available(dir));
        long maxCacheBytes = PreloadSetting.getSizeBytes();
        if (availableBytes >= maxCacheBytes * 100 / CACHE_SPACE_PERCENT) return maxCacheBytes;
        long usedBytes = Path.size(dir);
        long storageBudget = (usedBytes + availableBytes) * CACHE_SPACE_PERCENT / 100;
        return Math.min(maxCacheBytes, storageBudget);
    }

    @NonNull
    @Override
    public MediaSource.Factory setDrmSessionManagerProvider(@NonNull DrmSessionManagerProvider drmSessionManagerProvider) {
        return this;
    }

    @NonNull
    @Override
    public MediaSource.Factory setLoadErrorHandlingPolicy(@NonNull LoadErrorHandlingPolicy loadErrorHandlingPolicy) {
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
        List<ConcatenatingUrl.Segment> segments = ConcatenatingUrl.parse(mediaItem.localConfiguration.uri.toString());
        SubtitleTranscript transcript = new SubtitleTranscript(mediaItem);
        MediaSource.Factory factory = createMediaSourceFactory(mediaItem, transcript);
        MediaSource source = segments.isEmpty() ? factory.createMediaSource(mediaItem) : createConcatenatingMediaSource(mediaItem, factory, segments);
        return subtitleTranscriptSession.bindToSource(source, transcript);
    }

    private MediaSource createConcatenatingMediaSource(MediaItem mediaItem, MediaSource.Factory factory, List<ConcatenatingUrl.Segment> segments) {
        ConcatenatingMediaSource2.Builder builder = new ConcatenatingMediaSource2.Builder().setMediaItem(mediaItem);
        for (ConcatenatingUrl.Segment segment : segments) builder.add(factory.createMediaSource(mediaItem.buildUpon().setUri(UriUtil.uri(segment.url())).build()), segment.durationMs());
        // Degraded: public MediaSource has no getSideloadedSubtitleSupport
        // to declare MEDIA_ITEM_CONFIGURATION on the wrapping source;
        // ExoPlayerEngine now always takes that path for added subtitles.
        return builder.build();
    }

    private MediaSource.Factory createMediaSourceFactory(MediaItem mediaItem, SubtitleTranscript transcript) {
        // Degraded: public DefaultExtractorsFactory has no setMp4ClearKeys,
        // so locally configured ClearKey keys are not handed to the MP4
        // extractor; ClearKey content relying on that path will not
        // decrypt (DRM configuration on the MediaItem is unaffected).
        ExtractorsFactory extractorsFactory = createDefaultExtractorsFactory();
        SubtitleParser.Factory subtitleParserFactory;
        if (libassPlaybackSession.isAvailable()) {
            LibassPlaybackSession.MediaComponents components = libassPlaybackSession.createMediaComponentsForSource(extractorsFactory, transcript);
            extractorsFactory = components.extractorsFactory;
            subtitleParserFactory = components.subtitleParserFactory;
        } else {
            subtitleParserFactory = new SubtitleTranscriptParserFactory(transcript);
        }
        DataSource.Factory dataSourceFactory = createDataSourceFactoryForMediaItem(mediaItem);
        // Degraded: public DefaultMediaSourceFactory has neither
        // setProgressiveLiveEnabled (progressive live streams use the
        // default live handling instead of the TV-channel tuning) nor
        // enableSideloadedSubtitleAddition (external subtitles are
        // registered from the MediaItem's subtitleConfigurations when
        // the transcript is created; dynamically added subtitles go
        // through a MediaItem rebuild, which re-registers them).
        MediaSource.Factory factory = new DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
                .setDrmSessionManagerProvider(new ClearKeyAwareDrmSessionManagerProvider())
                .setSubtitleParserFactory(subtitleParserFactory);
        return new ContentTypeResolvingMediaSource.Factory(factory, dataSourceFactory);
    }

    public static MediaSource.Factory createAudioClipSourceFactory(DataSource.Factory dataSource) {
        // Degraded: no shared Matroska cue index (private API absent
        // from public media3); the extractor reads cues itself.
        var extractors = createDefaultExtractorsFactory();
        return new ContentTypeResolvingMediaSource.Factory(new DefaultMediaSourceFactory(dataSource, extractors)
                .setDrmSessionManagerProvider(new ClearKeyAwareDrmSessionManagerProvider()), dataSource);
    }

    private static DefaultExtractorsFactory createDefaultExtractorsFactory() {
        // Degraded: public DefaultExtractorsFactory/MatroskaExtractor have
        // no setMatroskaExtractorFlagsForHttpSources /
        // FLAG_DEFER_SEEK_FOR_CUES, so HTTP Matroska sources seek for
        // cues eagerly (an extra range request) instead of deferring.
        return new DefaultExtractorsFactory();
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
     * license URLs) delegates to the default provider unchanged.
     */
    private static final class ClearKeyAwareDrmSessionManagerProvider implements DrmSessionManagerProvider {

        private final DefaultDrmSessionManagerProvider delegate = new DefaultDrmSessionManagerProvider();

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
}
