package androidx.media3.exoplayer.text;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.SubtitleContent;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.extractor.text.CuesWithTiming;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.extractor.text.SubtitleParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * Compatibility shim: loads a whole sidecar subtitle file into
 * {@link SubtitleContent} using the public media3 subtitle parsers.
 *
 * <p>Semantics at the call site (SubtitleFileContent, used by subtitle
 * translation on a background thread and as the mpv content loader) are
 * synchronous and blocking: {@link #load} reads the file through the
 * supplied {@link DataSource.Factory} (so headers/auth/cache configured
 * by ExoMediaSourceFactory apply) and parses it in one
 * {@code outputAllCues} pass. Text formats the public
 * {@link DefaultSubtitleParserFactory} supports (SubRip, WebVTT, SSA/ASS,
 * TTML, ...) are really parsed; bitmap formats (PGS/DVB/VobSub) and
 * unknown mime types return {@link SubtitleContent#UNSUPPORTED}, and a
 * parser failure returns {@link SubtitleContent#ERROR} instead of
 * throwing, matching the caller's state check. I/O failures and
 * cancellation still throw {@link IOException} /
 * {@link InterruptedIOException}.
 *
 * <p>ASS files parse to plain-text entries here (override tags stripped
 * by the public SSA parser); the styled-script path for translation
 * goes through {@link #readFile} + the app's own ASS handling, which is
 * unaffected.
 *
 * <p>Public API assumptions to verify in Actions:
 * {@code DataSpec.Builder#setUri(Uri)}, {@code DataSource#open/read/close},
 * and the {@code SubtitleParser} surface noted in
 * {@link SubtitleTranscriptParserFactory}.
 */
public final class DefaultSubtitleContentLoader {

    private static final int MAX_FILE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_ENTRIES = 20_000;
    private static final int READ_BUFFER_BYTES = 64 * 1024;

    private final DataSource.Factory dataSourceFactory;
    @Nullable
    private final BooleanSupplier cancelled;
    private final SubtitleParser.Factory parserFactory = new DefaultSubtitleParserFactory();

    public DefaultSubtitleContentLoader(DataSource.Factory dataSourceFactory) {
        this(dataSourceFactory, null);
    }

    public DefaultSubtitleContentLoader(DataSource.Factory dataSourceFactory,
                                        @Nullable BooleanSupplier cancelled) {
        this.dataSourceFactory = dataSourceFactory;
        this.cancelled = cancelled;
    }

    /**
     * Synchronously loads and parses a whole subtitle file.
     *
     * @param item   media item the subtitle belongs to (headers/auth are
     *               already baked into the data source factory by the
     *               caller; kept for signature compatibility)
     * @param uri    subtitle file URI
     * @param format track format; its sample mime type selects the parser,
     *               with the URI extension as fallback
     */
    public SubtitleContent load(MediaItem item, Uri uri, Format format) throws IOException {
        checkCancelled();
        String mimeType = resolveMimeType(uri, format);
        if (mimeType == null || isBitmapMimeType(mimeType)) return SubtitleContent.UNSUPPORTED;
        Format parseFormat = new Format.Builder().setSampleMimeType(mimeType).build();
        if (!parserFactory.supportsFormat(parseFormat)) return SubtitleContent.UNSUPPORTED;
        byte[] data = readFile(uri);
        checkCancelled();
        List<SubtitleContent.Entry> entries = new ArrayList<>();
        boolean[] truncated = {false};
        try {
            SubtitleParser parser = parserFactory.create(parseFormat);
            parser.parse(data, 0, data.length, SubtitleParser.OutputOptions.allCues(), cuesWithTiming -> {
                if (isCancelled()) throw new CancelledException();
                if (entries.size() >= MAX_ENTRIES) {
                    truncated[0] = true;
                    return;
                }
                SubtitleContent.Entry entry = toEntry(cuesWithTiming);
                if (entry != null) entries.add(entry);
            });
        } catch (CancelledException e) {
            throw new InterruptedIOException("Subtitle load cancelled");
        } catch (RuntimeException e) {
            return SubtitleContent.ERROR;
        }
        entries.sort(Comparator.comparingLong(entry -> entry.startTimeUs));
        return new SubtitleContent(entries,
                truncated[0] ? SubtitleContent.State.TRUNCATED : SubtitleContent.State.COMPLETE);
    }

    /** Reads a whole subtitle file (used for the ASS script path). */
    public byte[] readFile(Uri uri) throws IOException {
        checkCancelled();
        DataSource dataSource = dataSourceFactory.createDataSource();
        try {
            dataSource.open(new DataSpec.Builder().setUri(uri).build());
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[READ_BUFFER_BYTES];
            int read;
            while ((read = dataSource.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
                checkCancelled();
                if (output.size() + read > MAX_FILE_BYTES) throw new IOException("Subtitle file is too large");
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        } finally {
            try {
                dataSource.close();
            } catch (IOException | RuntimeException ignored) {
                // Closing a read-only source must not mask the read
                // result; an HTTP/2 close can also throw
                // NetworkOnMainThreadException (RuntimeException) if a
                // caller ever runs this on the main thread.
            }
        }
    }

    @Nullable
    private static SubtitleContent.Entry toEntry(CuesWithTiming cuesWithTiming) {
        StringBuilder text = new StringBuilder();
        boolean image = false;
        for (Cue cue : cuesWithTiming.cues) {
            if (cue.text != null && cue.text.length() > 0) {
                if (text.length() > 0) text.append('\n');
                text.append(cue.text);
            }
            if (cue.bitmap != null) image = true;
        }
        if (text.length() == 0 && !image) return null;
        long endTimeUs = cuesWithTiming.durationUs == C.TIME_UNSET
                ? C.TIME_UNSET : cuesWithTiming.startTimeUs + cuesWithTiming.durationUs;
        return new SubtitleContent.Entry(cuesWithTiming.startTimeUs, endTimeUs,
                text.toString(), image && text.length() == 0);
    }

    @Nullable
    private static String resolveMimeType(Uri uri, @Nullable Format format) {
        if (format != null && format.sampleMimeType != null) return format.sampleMimeType;
        String path = uri == null ? null : uri.getPath();
        if (path == null) return null;
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".srt")) return MimeTypes.APPLICATION_SUBRIP;
        if (lower.endsWith(".vtt")) return MimeTypes.TEXT_VTT;
        if (lower.endsWith(".ass") || lower.endsWith(".ssa")) return MimeTypes.TEXT_SSA;
        if (lower.endsWith(".ttml") || lower.endsWith(".dfxp") || lower.endsWith(".xml")) return MimeTypes.APPLICATION_TTML;
        if (lower.endsWith(".smi") || lower.endsWith(".sami")) return "application/x-sami";
        return null;
    }

    /** Whether the parser factory can parse this subtitle mime type. */
    public static boolean supportsMimeType(@Nullable String mimeType) {
        if (mimeType == null || isBitmapMimeType(mimeType)) return false;
        Format format = new Format.Builder().setSampleMimeType(mimeType).build();
        return new DefaultSubtitleParserFactory().supportsFormat(format);
    }

    private static boolean isBitmapMimeType(String mimeType) {
        return MimeTypes.APPLICATION_PGS.equals(mimeType)
                || MimeTypes.APPLICATION_DVBSUBS.equals(mimeType)
                || MimeTypes.APPLICATION_VOBSUB.equals(mimeType);
    }

    private boolean isCancelled() {
        return cancelled != null && cancelled.getAsBoolean()
                || Thread.currentThread().isInterrupted();
    }

    private void checkCancelled() throws InterruptedIOException {
        if (isCancelled()) throw new InterruptedIOException("Subtitle load cancelled");
    }

    private static final class CancelledException extends RuntimeException {
    }
}
