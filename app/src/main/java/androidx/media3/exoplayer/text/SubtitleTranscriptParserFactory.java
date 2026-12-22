package androidx.media3.exoplayer.text;

import androidx.media3.common.Format;
import androidx.media3.common.util.Consumer;
import androidx.media3.extractor.text.CuesWithTiming;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.extractor.text.SubtitleParser;

/**
 * Compatibility shim: {@link SubtitleParser.Factory} that delegates to
 * the public {@link DefaultSubtitleParserFactory} and records every
 * parsed cue group into a {@link SubtitleTranscript}, so whole-track
 * subtitle content is available for the playback-content panel and
 * live translation timing without re-reading the file.
 *
 * <p>This is the non-libass branch in ExoMediaSourceFactory, so with
 * libass unavailable this factory is what actually parses sidecar
 * subtitles during playback: parsing behavior itself is the public
 * media3 behavior (SRT/WebVTT/ASS/TTML etc.), only cue capture is added.
 * A full-file parse ({@code outputAllCues}) marks the track COMPLETE;
 * segmented parses accumulate as PARTIAL.
 *
 * <p>Public API assumptions to verify in Actions:
 * {@code SubtitleParser.Factory#create(Format)/supportsFormat(Format)},
 * {@code SubtitleParser#parse(byte[], int, int, OutputOptions, Consumer)},
 * {@code getCueReplacementBehavior} on both factory and parser
 * with {@code OutputOptions.outputAllCues} and
 * {@code CuesWithTiming{cues, startTimeUs, durationUs}}, and a no-arg
 * {@code DefaultSubtitleParserFactory} constructor.
 */
public final class SubtitleTranscriptParserFactory implements SubtitleParser.Factory {

    private final SubtitleTranscript transcript;
    private final SubtitleParser.Factory delegate;

    public SubtitleTranscriptParserFactory(SubtitleTranscript transcript) {
        this(transcript, new DefaultSubtitleParserFactory());
    }

    public SubtitleTranscriptParserFactory(SubtitleTranscript transcript, SubtitleParser.Factory delegate) {
        this.transcript = transcript;
        this.delegate = delegate;
    }

    @Override
    public SubtitleParser create(Format format) {
        SubtitleParser parser = delegate.create(format);
        return new SubtitleParser() {
            @Override
            public void parse(byte[] data, int offset, int length, OutputOptions outputOptions,
                              Consumer<CuesWithTiming> output) {
                parser.parse(data, offset, length, outputOptions, cuesWithTiming -> {
                    if (transcript != null) {
                        transcript.recordCues(format, cuesWithTiming.cues,
                                cuesWithTiming.startTimeUs, cuesWithTiming.durationUs);
                    }
                    output.accept(cuesWithTiming);
                });
                if (transcript != null && outputOptions.outputAllCues) transcript.markComplete(format);
            }

            @Override
            public void reset() {
                parser.reset();
            }

            @Override
            public @Format.CueReplacementBehavior int getCueReplacementBehavior() {
                // Public SubtitleParser requires this; delegate so the
                // wrapping parser reports the real parser's behaviour.
                return parser.getCueReplacementBehavior();
            }
        };
    }

    @Override
    public boolean supportsFormat(Format format) {
        return delegate.supportsFormat(format);
    }

    @Override
    public @Format.CueReplacementBehavior int getCueReplacementBehavior(Format format) {
        // Public SubtitleParser.Factory requires this; delegate so
        // unsupported formats throw exactly as the delegate would.
        return delegate.getCueReplacementBehavior(format);
    }
}
