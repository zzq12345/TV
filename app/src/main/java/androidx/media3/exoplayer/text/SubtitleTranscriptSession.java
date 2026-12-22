package androidx.media3.exoplayer.text;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.text.SubtitleContent;
import androidx.media3.exoplayer.source.MediaSource;
import android.net.Uri;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Compatibility shim: owns the {@link SubtitleTranscript}s bound to
 * media sources and serves whole-track subtitle content to the app.
 *
 * <p>Behavior, derived from the call sites:
 * <ul>
 *   <li>{@link #bindToSource} registers the transcript created for a
 *   media item (playback and preload sources alike) and returns the
 *   source unchanged; no source wrapping is needed because cue capture
 *   happens in {@link SubtitleTranscriptParserFactory} and external
 *   subtitle registration arrives through the media source factory
 *   callbacks.</li>
 *   <li>{@link #getSubtitleContent} is called on the UI thread
 *   (PlaybackContentPanel), so it never blocks: captured cues are
 *   returned immediately (COMPLETE/PARTIAL/TRUNCATED), a known sidecar
 *   file is loaded asynchronously through the loader set with
 *   {@link #setLoader} and reported as LOADING meanwhile, a failed load
 *   is ERROR and can be retried with {@link #retryContent}, and tracks
 *   with neither capture nor sidecar (embedded tracks that were never
 *   parsed through our factory) are UNSUPPORTED.</li>
 *   <li>Asynchronous loading only runs while content is enabled
 *   ({@link #setContentEnabled}, driven by the content panel being
 *   open), so normal playback pays no extra file/network reads.</li>
 * </ul>
 *
 * <p>The loader type is this class's own {@link Loader} interface,
 * implemented by the app's SubtitleFileContent. It replaces the
 * private MpvSubtitleContentLoader, which the NewTV2 mpv AAR does
 * not contain, so the loader can no longer be handed to MpvPlayer;
 * this Exo-side session is unaffected.
 */
public final class SubtitleTranscriptSession implements AutoCloseable {

    /** Whole-track subtitle content loader (see class doc). */
    public interface Loader {
        SubtitleContent load(MediaItem item, Uri uri, Format format) throws IOException;
    }

    private static final int MAX_TRANSCRIPTS = 4;

    private final Map<String, SubtitleTranscript> transcripts = new LinkedHashMap<>();
    private final Map<String, LoadState> loadStates = new LinkedHashMap<>();
    private final ExecutorService loadExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "SubtitleTranscriptLoader");
        thread.setDaemon(true);
        return thread;
    });

    @Nullable
    private Player player;
    @Nullable
    private Loader loader;
    @Nullable
    private MediaItem preloadMediaItem;
    @Nullable
    private SubtitleTranscript lastBoundTranscript;
    private boolean contentEnabled;
    private boolean closed;

    public SubtitleTranscriptSession() {
    }

    public synchronized void setPlayer(@Nullable Player player) {
        this.player = player;
    }

    public synchronized void setLoader(@Nullable Loader loader) {
        this.loader = loader;
    }

    public synchronized void setPreloadMediaItem(@Nullable MediaItem mediaItem) {
        preloadMediaItem = mediaItem;
    }

    /**
     * Binds a transcript to the media source created for its item and
     * returns the source to play. The source itself is not wrapped.
     */
    public synchronized MediaSource bindToSource(MediaSource source, SubtitleTranscript transcript) {
        if (transcript != null && transcript.getMediaItem() != null) {
            transcripts.put(transcript.getMediaItem().mediaId, transcript);
            while (transcripts.size() > MAX_TRANSCRIPTS) {
                String eldest = transcripts.keySet().iterator().next();
                if (eldest.equals(transcript.getMediaItem().mediaId)) break;
                transcripts.remove(eldest);
            }
            lastBoundTranscript = transcript;
        }
        return source;
    }

    /** Sidecar configuration that produced this track format, if known. */
    @Nullable
    public synchronized MediaItem.SubtitleConfiguration getExternalSubtitle(Format format) {
        for (SubtitleTranscript transcript : transcriptsInPriorityOrder()) {
            MediaItem.SubtitleConfiguration config = transcript.getExternalSubtitle(format);
            if (config != null) return config;
        }
        return null;
    }

    @Nullable
    public synchronized MediaItem getCurrentMediaItem() {
        MediaItem item = player == null ? null : player.getCurrentMediaItem();
        if (item != null) return item;
        return lastBoundTranscript == null ? null : lastBoundTranscript.getMediaItem();
    }

    public synchronized void setContentEnabled(boolean enabled) {
        contentEnabled = enabled;
    }

    public synchronized boolean isContentEnabled() {
        return contentEnabled;
    }

    /**
     * Non-blocking whole-track content for a selection; see class doc
     * for the state machine. Never returns null.
     */
    public SubtitleContent getSubtitleContent(@Nullable TrackSelectionOverride selection) {
        Format format = formatOf(selection);
        if (format == null) return SubtitleContent.UNSUPPORTED;
        SubtitleTranscript transcript = transcriptFor(format);
        SubtitleContent captured = transcript == null ? null : transcript.getCapturedContent(format);
        if (captured != null && captured.state == SubtitleContent.State.COMPLETE) return captured;
        MediaItem.SubtitleConfiguration external = getExternalSubtitle(format);
        if (external == null) {
            return captured != null ? captured : SubtitleContent.UNSUPPORTED;
        }
        String key = SubtitleTranscript.formatKey(format);
        synchronized (this) {
            LoadState state = loadStates.get(key);
            if (state != null && state.content != null) return state.content;
            if (state != null && state.failed) return SubtitleContent.ERROR;
            if (contentEnabled && loader != null && !closed) {
                if (state == null) {
                    loadStates.put(key, new LoadState());
                    MediaItem item = transcript == null ? getCurrentMediaItem() : transcript.getMediaItem();
                    loadExecutor.execute(() -> loadContent(key, item, external, format));
                }
                return captured != null ? captured : SubtitleContent.LOADING;
            }
            return captured != null ? captured : SubtitleContent.UNSUPPORTED;
        }
    }

    /** True when a previous whole-track load failed and may be retried. */
    public synchronized boolean canRetryContent(Format format) {
        if (format == null || closed) return false;
        LoadState state = loadStates.get(SubtitleTranscript.formatKey(format));
        return state != null && state.failed && getExternalSubtitle(format) != null;
    }

    /** Clears a failed load so the next content request reloads it. */
    public synchronized void retryContent(Format format) {
        if (format == null) return;
        LoadState state = loadStates.get(SubtitleTranscript.formatKey(format));
        if (state != null && state.failed) loadStates.remove(SubtitleTranscript.formatKey(format));
    }

    @Override
    public synchronized void close() {
        closed = true;
        loadExecutor.shutdownNow();
        transcripts.clear();
        loadStates.clear();
        lastBoundTranscript = null;
        player = null;
    }

    private void loadContent(String key, @Nullable MediaItem item,
                             MediaItem.SubtitleConfiguration external, Format format) {
        Loader currentLoader;
        synchronized (this) {
            currentLoader = loader;
        }
        SubtitleContent content = null;
        boolean failed = false;
        try {
            if (currentLoader == null || item == null) throw new IOException("No subtitle content loader");
            content = currentLoader.load(item, external.uri, format);
            if (content == null || content.state == SubtitleContent.State.ERROR
                    || content.state == SubtitleContent.State.UNSUPPORTED) {
                failed = true;
                content = null;
            }
        } catch (IOException | RuntimeException e) {
            failed = true;
        }
        synchronized (this) {
            LoadState state = loadStates.get(key);
            if (state != null) {
                state.content = content;
                state.failed = failed;
            }
        }
    }

    @Nullable
    private synchronized SubtitleTranscript transcriptFor(Format format) {
        for (SubtitleTranscript transcript : transcriptsInPriorityOrder()) {
            if (transcript.hasCapturedContent(format) || transcript.getExternalSubtitle(format) != null) {
                return transcript;
            }
        }
        return lastBoundTranscript;
    }

    /** Current item's transcript first, then preload, then the rest. */
    private List<SubtitleTranscript> transcriptsInPriorityOrder() {
        List<SubtitleTranscript> ordered = new ArrayList<>();
        MediaItem current = player == null ? null : player.getCurrentMediaItem();
        addTranscript(ordered, current);
        addTranscript(ordered, preloadMediaItem);
        if (lastBoundTranscript != null && !ordered.contains(lastBoundTranscript)) {
            ordered.add(lastBoundTranscript);
        }
        for (SubtitleTranscript transcript : transcripts.values()) {
            if (!ordered.contains(transcript)) ordered.add(transcript);
        }
        return ordered;
    }

    private void addTranscript(List<SubtitleTranscript> ordered, @Nullable MediaItem item) {
        if (item == null) return;
        SubtitleTranscript transcript = transcripts.get(item.mediaId);
        if (transcript != null && !ordered.contains(transcript)) ordered.add(transcript);
        // Preload/current items may be rebuilt copies with the same URI
        // but a different mediaId; fall back to URI identity.
        if (transcript == null && item.localConfiguration != null) {
            for (SubtitleTranscript candidate : transcripts.values()) {
                MediaItem candidateItem = candidate.getMediaItem();
                if (candidateItem != null && candidateItem.localConfiguration != null
                        && Objects.equals(candidateItem.localConfiguration.uri, item.localConfiguration.uri)
                        && !ordered.contains(candidate)) {
                    ordered.add(candidate);
                }
            }
        }
    }

    @Nullable
    private static Format formatOf(@Nullable TrackSelectionOverride selection) {
        if (selection == null || selection.trackIndices.size() != 1) return null;
        return selection.mediaTrackGroup.getFormat(selection.trackIndices.get(0));
    }

    private static final class LoadState {
        @Nullable
        SubtitleContent content;
        boolean failed;
    }
}
