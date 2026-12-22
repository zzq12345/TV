package androidx.media3.exoplayer.text;

import androidx.annotation.Nullable;
import androidx.media3.common.MediaItem;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.util.Consumer;
import androidx.media3.common.util.NullableType;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Compatibility shim (added for the 5.9.8 port): bookkeeping for
 * in-flight sideloaded-subtitle additions, new in upstream 5.9.8.
 * Public media3 1.11.2 has no such type.
 *
 * <p>Each request carries an app value {@code T}; when the engine's
 * add callback fires, the completion is invoked with whether the
 * value is still current (per the predicate given at construction),
 * so stale completions after an episode/engine change can be dropped
 * by the caller. Requests are keyed by subtitle configuration id for
 * {@link #replacePending} / {@link #getPendingSubtitles}.
 */
public final class SideloadedSubtitleRequests<T> {

    /** Starts an addition; returns false if it was rejected outright. */
    public interface Adder {
        boolean add(MediaItem.SubtitleConfiguration subtitle, boolean select,
                    Consumer<@NullableType TrackSelectionOverride> onCompleted);
    }

    /** Receives the outcome of an addition. */
    public interface Completion<T> {
        void onCompleted(MediaItem.SubtitleConfiguration subtitle, T value,
                         @Nullable TrackSelectionOverride selection, boolean current);
    }

    private static final class Request<T> {
        final MediaItem.SubtitleConfiguration subtitle;
        T value;

        Request(MediaItem.SubtitleConfiguration subtitle, T value) {
            this.subtitle = subtitle;
            this.value = value;
        }
    }

    private final Predicate<T> isCurrent;
    private final List<Request<T>> pending = new ArrayList<>();

    public SideloadedSubtitleRequests(Predicate<T> isCurrent) {
        this.isCurrent = isCurrent;
    }

    public synchronized boolean add(MediaItem.SubtitleConfiguration subtitle, boolean select, T value,
                                    Adder adder, Completion<T> completion) {
        Request<T> request = new Request<>(subtitle, value);
        pending.add(request);
        boolean accepted = adder.add(subtitle, select, selection -> {
            synchronized (SideloadedSubtitleRequests.this) {
                pending.remove(request);
            }
            completion.onCompleted(subtitle, request.value, selection, isCurrent.test(request.value));
        });
        if (!accepted) {
            synchronized (this) {
                pending.remove(request);
            }
        }
        return accepted;
    }

    /**
     * Replaces the value of a pending request with the same subtitle
     * id; true if one was pending (the addition itself continues).
     */
    public synchronized boolean replacePending(@Nullable String subtitleId, T value) {
        for (Request<T> request : pending) {
            if (Objects.equals(request.subtitle.id, subtitleId)) {
                request.value = value;
                return true;
            }
        }
        return false;
    }

    public synchronized List<MediaItem.SubtitleConfiguration> getPendingSubtitles() {
        List<MediaItem.SubtitleConfiguration> subtitles = new ArrayList<>(pending.size());
        for (Request<T> request : pending) subtitles.add(request.subtitle);
        return subtitles;
    }

    public synchronized void clear() {
        pending.clear();
    }
}
