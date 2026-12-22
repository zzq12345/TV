package androidx.media3.exoplayer.text;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.SubtitleContent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Compatibility shim: per-media-item registry of external (sidecar)
 * subtitle configurations plus subtitle cues captured while parsing
 * (see {@link SubtitleTranscriptParserFactory}).
 *
 * <p>Real implementation for the parts the app exercises:
 * ExoMediaSourceFactory creates one transcript per media item, registers
 * sideloaded subtitles through {@code enableSideloadedSubtitleAddition}
 * callbacks, and LibassSubtitleController / ExoPlayerEngine look the
 * external configuration back up by track {@link Format}. Captured cues
 * let {@code getSubtitleContent} return PARTIAL/COMPLETE content for
 * tracks whose whole file was parsed during playback (including
 * embedded text tracks if the extractor routes through our parser
 * factory; that routing is a public-media3 behavior to verify in
 * Actions).
 *
 * <p>The exact signatures of the private
 * {@code SideloadedSubtitleAddition}/{@code Replacement} listener
 * interfaces are not visible from the app, so registration/replacement
 * are offered in the plausible arities; method-reference resolution at
 * the call site picks the matching overload. If none matches, the
 * Actions log will show it and only this file needs a new overload.
 */
public final class SubtitleTranscript {

    private static final int MAX_CAPTURED_ENTRIES_PER_FORMAT = 20_000;

    private final MediaItem mediaItem;
    private final List<MediaItem.SubtitleConfiguration> externalSubtitles = new ArrayList<>();
    private final Map<String, CapturedTrack> capturedTracks = new LinkedHashMap<>();

    public SubtitleTranscript(MediaItem mediaItem) {
        this.mediaItem = mediaItem;
        if (mediaItem != null && mediaItem.localConfiguration != null) {
            for (MediaItem.SubtitleConfiguration config : mediaItem.localConfiguration.subtitleConfigurations) {
                registerExternalSubtitle(config);
            }
        }
    }

    public MediaItem getMediaItem() {
        return mediaItem;
    }

    // --- External subtitle registration (sideloaded addition callbacks) ---

    public synchronized boolean registerExternalSubtitle(MediaItem.SubtitleConfiguration config) {
        if (config == null || config.uri == null) return false;
        for (int i = 0; i < externalSubtitles.size(); i++) {
            MediaItem.SubtitleConfiguration existing = externalSubtitles.get(i);
            if (Objects.equals(existing.id, config.id) && config.id != null
                    || existing.uri.equals(config.uri) && Objects.equals(existing.mimeType, config.mimeType)) {
                externalSubtitles.set(i, config);
                return true;
            }
        }
        externalSubtitles.add(config);
        return true;
    }

    public synchronized boolean registerExternalSubtitle(Format format, MediaItem.SubtitleConfiguration config) {
        return registerExternalSubtitle(config);
    }

    public synchronized boolean registerExternalSubtitle(MediaItem.SubtitleConfiguration config, Format format) {
        return registerExternalSubtitle(config);
    }

    public synchronized boolean replaceExternalSubtitle(MediaItem.SubtitleConfiguration oldConfig,
                                                        MediaItem.SubtitleConfiguration newConfig) {
        if (newConfig == null) return false;
        if (oldConfig != null) {
            for (int i = 0; i < externalSubtitles.size(); i++) {
                MediaItem.SubtitleConfiguration existing = externalSubtitles.get(i);
                if (existing == oldConfig || Objects.equals(existing.id, oldConfig.id) && oldConfig.id != null
                        || existing.uri.equals(oldConfig.uri)) {
                    externalSubtitles.set(i, newConfig);
                    return true;
                }
            }
        }
        return registerExternalSubtitle(newConfig);
    }

    public synchronized boolean replaceExternalSubtitle(Format format,
                                                        MediaItem.SubtitleConfiguration oldConfig,
                                                        MediaItem.SubtitleConfiguration newConfig) {
        return replaceExternalSubtitle(oldConfig, newConfig);
    }

    public synchronized List<MediaItem.SubtitleConfiguration> getExternalSubtitles() {
        return List.copyOf(externalSubtitles);
    }

    /**
     * Finds the sidecar configuration that produced this track format.
     * Sideloaded track formats carry the configuration id in public
     * media3; mime/language/label matching is the fallback.
     */
    @Nullable
    public synchronized MediaItem.SubtitleConfiguration getExternalSubtitle(Format format) {
        if (format == null) return null;
        if (format.id != null) {
            for (MediaItem.SubtitleConfiguration config : externalSubtitles) {
                if (format.id.equals(config.id)) return config;
            }
        }
        MediaItem.SubtitleConfiguration match = null;
        for (MediaItem.SubtitleConfiguration config : externalSubtitles) {
            if (!Objects.equals(config.mimeType, format.sampleMimeType)) continue;
            if (!Objects.equals(normalizeLanguage(config.language), normalizeLanguage(format.language))) continue;
            if (config.label != null && format.label != null && !config.label.equals(format.label)) continue;
            if (match != null) return null; // Ambiguous: do not guess a sidecar.
            match = config;
        }
        return match;
    }

    @Nullable
    public synchronized Uri getExternalSubtitleUri(Format format) {
        MediaItem.SubtitleConfiguration config = getExternalSubtitle(format);
        return config == null ? null : config.uri;
    }

    // --- Captured cue content ---

    /** Records one parsed cue group for a track format. */
    public synchronized void recordCues(Format format, List<Cue> cues, long startTimeUs, long durationUs) {
        if (format == null || cues == null || cues.isEmpty()) return;
        CapturedTrack track = capturedTracks.computeIfAbsent(formatKey(format), key -> new CapturedTrack());
        if (track.entries.size() >= MAX_CAPTURED_ENTRIES_PER_FORMAT) {
            track.truncated = true;
            return;
        }
        StringBuilder text = new StringBuilder();
        boolean image = false;
        for (Cue cue : cues) {
            if (cue.text != null && cue.text.length() > 0) {
                if (text.length() > 0) text.append('\n');
                text.append(cue.text);
            }
            if (cue.bitmap != null) image = true;
        }
        if (text.length() == 0 && !image) return;
        long endTimeUs = durationUs == C.TIME_UNSET ? C.TIME_UNSET : startTimeUs + durationUs;
        SubtitleContent.Entry entry = new SubtitleContent.Entry(startTimeUs, endTimeUs, text.toString(), image && text.length() == 0);
        track.entries.putIfAbsent(entry.startTimeUs + "|" + entry.endTimeUs + "|" + entry.text, entry);
    }

    /** Marks a format's captured cues as the whole track (full-file parse). */
    public synchronized void markComplete(Format format) {
        if (format == null) return;
        capturedTracks.computeIfAbsent(formatKey(format), key -> new CapturedTrack()).complete = true;
    }

    public synchronized boolean hasCapturedContent(Format format) {
        CapturedTrack track = format == null ? null : capturedTracks.get(formatKey(format));
        return track != null && !track.entries.isEmpty();
    }

    /**
     * Captured content for a format: COMPLETE after a full-file parse,
     * TRUNCATED when the capture cap was hit, PARTIAL otherwise, or null
     * when nothing was captured for this format.
     */
    @Nullable
    public synchronized SubtitleContent getCapturedContent(Format format) {
        CapturedTrack track = format == null ? null : capturedTracks.get(formatKey(format));
        if (track == null || track.entries.isEmpty()) return null;
        List<SubtitleContent.Entry> entries = new ArrayList<>(track.entries.values());
        entries.sort(Comparator.comparingLong(entry -> entry.startTimeUs));
        SubtitleContent.State state = track.truncated ? SubtitleContent.State.TRUNCATED
                : track.complete ? SubtitleContent.State.COMPLETE
                : SubtitleContent.State.PARTIAL;
        return new SubtitleContent(entries, state);
    }

    /** Stable cache/identity key for a track format across recreations. */
    public static String formatKey(Format format) {
        return String.valueOf(format.id) + '|' + format.sampleMimeType + '|'
                + normalizeLanguage(format.language) + '|' + format.label;
    }

    @Nullable
    private static String normalizeLanguage(@Nullable String language) {
        return language == null || language.isEmpty() || "und".equals(language) ? null : language;
    }

    private static final class CapturedTrack {
        final Map<String, SubtitleContent.Entry> entries = new LinkedHashMap<>();
        boolean complete;
        boolean truncated;
    }
}
