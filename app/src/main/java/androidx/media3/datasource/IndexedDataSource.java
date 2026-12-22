package androidx.media3.datasource;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;

import java.io.IOException;

/**
 * Compatibility shim (added for the 5.9.8 port): a {@link DataSource}
 * over an indexed resource whose bytes arrive in discrete chunks
 * (SABR segments), new in upstream 5.9.8. Public media3 1.11.2
 * has no such type.
 *
 * <p>Real implementation: {@link #open} asks the {@link ReaderFactory}
 * for a {@link Reader} for the requested URI, validates the
 * requested position against the reader length, and {@link #read}
 * serves bytes from the chunk covering the current position,
 * fetching the next chunk as the position advances. When
 * {@code verifyOnRead} is set, {@link Reader#checkReadable()} is
 * consulted before each chunk fetch so a latched verification
 * error surfaces instead of stale data.
 */
public final class IndexedDataSource extends BaseDataSource {

    /** One contiguous chunk of the resource starting at {@link #offset}. */
    public static final class Chunk {

        public final long offset;
        public final byte[] data;

        public Chunk(long offset, byte[] data) {
            this.offset = offset;
            this.data = data;
        }

        long end() {
            return offset + data.length;
        }
    }

    /** Random access to one indexed resource. */
    public interface Reader {

        /** Total resource length in bytes. */
        long getLength() throws IOException;

        /** The chunk covering {@code position}; may load it on demand. */
        Chunk getChunk(long position) throws IOException;

        /** Throws when the resource must not be read (e.g. verification pending). */
        void checkReadable() throws IOException;
    }

    /** Creates a {@link Reader} for a URI. */
    @FunctionalInterface
    public interface ReaderFactory {

        Reader create(Uri uri) throws IOException;
    }

    private final ReaderFactory readerFactory;
    private final boolean verifyOnRead;

    @Nullable private Uri uri;
    @Nullable private Reader reader;
    @Nullable private Chunk chunk;
    private long position;
    private long remaining;
    private boolean opened;

    public IndexedDataSource(ReaderFactory readerFactory, boolean verifyOnRead) {
        super(/* isNetwork= */ true);
        this.readerFactory = readerFactory;
        this.verifyOnRead = verifyOnRead;
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        transferInitializing(dataSpec);
        uri = dataSpec.uri;
        reader = readerFactory.create(dataSpec.uri);
        if (verifyOnRead) reader.checkReadable();
        long length = reader.getLength();
        boolean unknownLength = length == C.LENGTH_UNSET;
        if (!unknownLength && dataSpec.position > length) {
            throw new DataSourceException(
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
        }
        position = dataSpec.position;
        remaining = dataSpec.length == C.LENGTH_UNSET
                ? unknownLength ? Long.MAX_VALUE : length - position
                : unknownLength ? dataSpec.length
                        : Math.min(dataSpec.length, length - position);
        chunk = null;
        opened = true;
        transferStarted(dataSpec);
        return remaining == Long.MAX_VALUE ? C.LENGTH_UNSET : remaining;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (remaining == 0) return C.RESULT_END_OF_INPUT;
        if (reader == null) throw new IOException("IndexedDataSource is not open");
        if (chunk == null || position < chunk.offset || position >= chunk.end()) {
            if (verifyOnRead) reader.checkReadable();
            try {
                chunk = reader.getChunk(position);
            } catch (DataSourceException error) {
                // Unknown-length resource: the first position past
                // the last chunk is the end of input, not an error.
                if (remaining == Long.MAX_VALUE
                        && DataSourceException.isCausedByPositionOutOfRange(error)) {
                    remaining = 0;
                    return C.RESULT_END_OF_INPUT;
                }
                throw error;
            }
            if (chunk == null || position < chunk.offset || position >= chunk.end()) {
                if (remaining == Long.MAX_VALUE) {
                    remaining = 0;
                    return C.RESULT_END_OF_INPUT;
                }
                throw new DataSourceException(
                        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
            }
        }
        int chunkOffset = (int) (position - chunk.offset);
        int count = (int) Math.min(length,
                Math.min(remaining, chunk.data.length - chunkOffset));
        System.arraycopy(chunk.data, chunkOffset, buffer, offset, count);
        position += count;
        remaining -= count;
        bytesTransferred(count);
        return count;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return uri;
    }

    @Override
    public void close() {
        if (opened) {
            opened = false;
            transferEnded();
        }
        uri = null;
        reader = null;
        chunk = null;
        position = 0;
        remaining = 0;
    }
}
