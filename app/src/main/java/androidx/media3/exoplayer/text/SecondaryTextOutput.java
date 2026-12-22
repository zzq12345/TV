package androidx.media3.exoplayer.text;

import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.Consumer;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Compatibility shim: {@link TextOutput} sink for the secondary subtitle
 * renderer (ExoUtil adds a second public {@code TextRenderer} feeding
 * this output).
 *
 * <p>Real implementation as a cue sink: it keeps the latest cue group
 * and fans it out to registered listeners, which is what
 * LibassSubtitleController's live-output observation and the ui.libass
 * view controller need. Whether a secondary track is actually selected
 * into this renderer depends on SecondaryTextTrackSelector (separate
 * batch); without it this output simply never receives cues and the
 * secondary subtitle stays blank, while primary rendering is unaffected.
 *
 * <p>Public API assumption to verify in Actions: {@code TextOutput}
 * declares {@code void onCues(CueGroup)} in the bundled media3 version
 * (older versions used {@code List<Cue>}).
 */
public final class SecondaryTextOutput implements TextOutput {

    private final List<Consumer<CueGroup>> listeners = new CopyOnWriteArrayList<>();
    private volatile CueGroup currentCues = CueGroup.EMPTY_TIME_UNSET;

    @Override
    public void onCues(CueGroup cueGroup) {
        currentCues = cueGroup == null ? CueGroup.EMPTY_TIME_UNSET : cueGroup;
        for (Consumer<CueGroup> listener : listeners) listener.accept(currentCues);
    }

    /** Latest cue group delivered to the secondary renderer. */
    public CueGroup getCurrentCues() {
        return currentCues;
    }

    public void addListener(Consumer<CueGroup> listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public void removeListener(Consumer<CueGroup> listener) {
        listeners.remove(listener);
    }

    /** Drops the current cues and notifies listeners with an empty group. */
    public void clear() {
        onCues(CueGroup.EMPTY_TIME_UNSET);
    }
}
