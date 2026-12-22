package androidx.media3.datasource;

import androidx.media3.datasource.cache.Cache;

/**
 * Compatibility shim: disk-cache wrapper for progressive ISO playback.
 *
 * <p>In the private media3 variant this wraps the cache data source factory
 * with ISO-aware progressive caching (the disc image is cached in a way the
 * ISO extractor can seek through). The public media3 has no such layer, so
 * this shim returns the factory unchanged: callers already pass a
 * {@code CacheDataSource.Factory} backed by the shared disk {@link Cache},
 * so ordinary disk caching keeps working; only the ISO-specific cache
 * semantics are degraded (an ISO may be re-fetched / seek less efficiently,
 * plain playback is unaffected).
 */
public final class ProgressiveIsoCache {

    private ProgressiveIsoCache() {
    }

    public static DataSource.Factory withDiskCache(DataSource.Factory factory, Cache cache) {
        return factory;
    }
}
