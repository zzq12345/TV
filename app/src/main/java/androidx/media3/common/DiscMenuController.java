package androidx.media3.common;

import java.util.function.Consumer;

/**
 * Compatibility shim: disc (Blu-ray/DVD ISO) menu navigation controller.
 *
 * <p>Interface only — the real implementations live in the engines
 * (Exo: IsoNavigationPlayerController, mpv: MpvPlayer itself) and depend
 * on the BD-J runtime module / private media3 variant. Until those
 * batches land, engines may return a controller whose {@link #open}
 * reports {@link OpenResult#UNAVAILABLE} (or null from
 * PlayerEngine.getDiscMenuController), so ISO menu navigation stays
 * disabled while plain ISO playback continues.
 *
 * <p>Method set and action strings are exactly what PlaybackActivity
 * uses: "menu", "title-menu", "popup" to open; "up", "down", "left",
 * "right", "select", "prev" via {@link #sendAction}.
 */
public interface DiscMenuController {

    enum OpenResult {
        /** Menu opened and is now active. */
        OPENED,
        /** No menu available for the current media. */
        UNAVAILABLE,
        /** Opening the menu timed out. */
        TIMED_OUT,
        /** BD-J runtime module is not installed. */
        RUNTIME_MISSING
    }

    /**
     * Requests opening the menu identified by {@code action}
     * ("menu" / "title-menu" / "popup"). Returns false synchronously if
     * the request cannot even be attempted; otherwise the outcome is
     * delivered to {@code callback} exactly once.
     */
    boolean open(String action, Consumer<OpenResult> callback);

    /** Sends a navigation action ("up"/"down"/"left"/"right"/"select"/"prev"). */
    boolean sendAction(String action);

    /**
     * True when a disc menu exists for the current media and an
     * open request is worth attempting. Added for the 5.9.8
     * DiscMenuKeyDispatcher, which must not consume menu keys (or
     * surface an unavailable message) for non-disc playback.
     * Defaults to false: degraded controllers have no menu.
     */
    default boolean isAvailable() {
        return false;
    }

    /** True while the disc menu is open and consuming navigation keys. */
    boolean isActive();

    /** True while playback is driven by disc navigation (menu/title). */
    boolean isNavigationPlayback();

    /** True if the menu accepts pointer (touch/mouse) input. */
    boolean supportsPointer();
}
