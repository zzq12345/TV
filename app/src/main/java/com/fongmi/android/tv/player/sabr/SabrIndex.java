package com.fongmi.android.tv.player.sabr;

import androidx.media3.common.C;
import androidx.media3.common.ParserException;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSourceException;
import androidx.media3.exoplayer.source.chunk.ChunkIndexReader;
import androidx.media3.extractor.ChunkIndex;

import com.github.catvod.runtime.NewPipeRuntime.Track;

import java.io.IOException;

final class SabrIndex {

    private final ChunkIndex chunks;

    private SabrIndex(ChunkIndex chunks) {
        this.chunks = chunks;
    }

    static SabrIndex parse(Track track, byte[] header) throws IOException {
        if (track.initEnd() >= header.length) throw ParserException.createForMalformedContainer("Invalid SABR initialization range", null);
        return new SabrIndex(ChunkIndexReader.readAfterInitialization(header, track.indexStart(), track.indexEnd() + 1, track.mimeType()));
    }

    int sequence(long position) throws DataSourceException {
        // Public ChunkIndex has no getChunkIndexForPosition; binary
        // search its offsets for the chunk covering the position.
        int index = C.INDEX_UNSET;
        int low = 0;
        int high = chunks.length - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (chunks.offsets[middle] <= position) {
                index = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        if (index == C.INDEX_UNSET || length() != C.LENGTH_UNSET && position >= length()) {
            throw new DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
        }
        return index + 1;
    }

    long time(int sequence) {
        return Util.usToMs(chunks.timesUs[sequence - 1]);
    }

    long offset(int sequence) {
        return chunks.offsets[sequence - 1];
    }

    long size(int sequence) {
        return sequence < 1 || sequence > chunks.length ? C.LENGTH_UNSET : chunks.sizes[sequence - 1];
    }

    long length() {
        // Public ChunkIndex has no getEndPosition. The last chunk
        // size is unknown for WebM cues, so the total length is
        // LENGTH_UNSET then; IndexedDataSource treats that as an
        // unknown-length resource ending at the last chunk's end,
        // and segment length checks against size() must skip
        // LENGTH_UNSET.
        if (chunks.length == 0) return 0;
        int last = chunks.length - 1;
        return chunks.sizes[last] == C.LENGTH_UNSET
                ? C.LENGTH_UNSET
                : chunks.offsets[last] + chunks.sizes[last];
    }
}
