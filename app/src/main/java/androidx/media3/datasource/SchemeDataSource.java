package androidx.media3.datasource;

import android.net.Uri;

import androidx.annotation.Nullable;

import java.io.IOException;
import java.util.function.Supplier;

/**
 * Compatibility shim (added for the 5.9.8 port): routes data specs
 * with one URI scheme to a dedicated data source and everything
 * else to an upstream factory, new in upstream 5.9.8. Public
 * media3 1.11.2 has no such type.
 *
 * <p>Real implementation: {@link #factory} returns a
 * {@link DataSource.Factory} whose sources delegate each
 * {@link #open} to a fresh scheme source when the URI scheme
 * matches (SABR {@code sabr://} track URIs) and to the upstream
 * factory otherwise. Transfer listeners registered before open
 * are forwarded to the delegate.
 */
public final class SchemeDataSource implements DataSource {

    private final String scheme;
    private final Supplier<DataSource> schemeSourceFactory;
    private final DataSource.Factory upstreamFactory;

    @Nullable private TransferListener transferListener;
    @Nullable private DataSource delegate;

    public SchemeDataSource(String scheme, Supplier<DataSource> schemeSourceFactory,
                            DataSource.Factory upstreamFactory) {
        this.scheme = scheme;
        this.schemeSourceFactory = schemeSourceFactory;
        this.upstreamFactory = upstreamFactory;
    }

    /** Factory routing {@code scheme} URIs to {@code schemeSourceFactory}. */
    public static DataSource.Factory factory(String scheme,
                                             Supplier<DataSource> schemeSourceFactory,
                                             DataSource.Factory upstreamFactory) {
        return () -> new SchemeDataSource(scheme, schemeSourceFactory, upstreamFactory);
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        this.transferListener = transferListener;
        if (delegate != null) delegate.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        closeDelegate();
        delegate = scheme.equals(dataSpec.uri.getScheme())
                ? schemeSourceFactory.get()
                : upstreamFactory.createDataSource();
        if (transferListener != null) delegate.addTransferListener(transferListener);
        return delegate.open(dataSpec);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (delegate == null) throw new IOException("SchemeDataSource is not open");
        return delegate.read(buffer, offset, length);
    }

    @Nullable
    @Override
    public Uri getUri() {
        return delegate == null ? null : delegate.getUri();
    }

    @Override
    public void close() throws IOException {
        closeDelegate();
    }

    private void closeDelegate() throws IOException {
        if (delegate != null) {
            delegate.close();
            delegate = null;
        }
    }
}
