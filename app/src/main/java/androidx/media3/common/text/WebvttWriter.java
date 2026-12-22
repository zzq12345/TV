package androidx.media3.common.text;

import java.io.IOException;
import java.io.Writer;
import java.util.Locale;

/**
 * Compatibility shim: minimal WebVTT writer used for translated subtitles.
 * Writes the WEBVTT header lazily before the first cue, then one cue block
 * per {@link #writeCue} call. Cue text is written verbatim (callers pass
 * plain translated text); "-->" sequences are escaped by inserting a
 * zero-width space so cue text cannot break the block structure.
 */
public final class WebvttWriter {

    private final Writer output;
    private boolean headerWritten;

    public WebvttWriter(Writer output) {
        this.output = output;
    }

    public void writeCue(long startTimeUs, long endTimeUs, String text) throws IOException {
        if (!headerWritten) {
            output.write("WEBVTT\n\n");
            headerWritten = true;
        }
        output.write(formatTimestamp(startTimeUs));
        output.write(" --> ");
        output.write(formatTimestamp(endTimeUs));
        output.write('\n');
        output.write(text.replace("-->", "--\u200B>"));
        output.write("\n\n");
    }

    private static String formatTimestamp(long timeUs) {
        long totalMs = Math.max(0, timeUs / 1000);
        long ms = totalMs % 1000;
        long totalSeconds = totalMs / 1000;
        long seconds = totalSeconds % 60;
        long minutes = (totalSeconds / 60) % 60;
        long hours = totalSeconds / 3600;
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", hours, minutes, seconds, ms);
    }
}
