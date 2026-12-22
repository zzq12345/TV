package androidx.media3.ui;

import android.util.SparseBooleanArray;
import android.view.KeyEvent;

import androidx.annotation.Nullable;
import androidx.media3.common.DiscMenuController;

import java.util.function.Predicate;

/**
 * Compatibility shim (added for the 5.9.8 port): routes remote keys
 * to a disc menu, new in upstream 5.9.8. Public media3 1.11.2 has
 * no such type.
 *
 * <p>Real implementation of the 5.9.3 PlaybackActivity key logic
 * it replaced: DPAD/enter keys become navigation actions while
 * the menu is active; top-menu / menu / contents-menu keys ask
 * the caller to open the corresponding menu ("menu" /
 * "title-menu" / "popup") when the controller reports a menu is
 * available. Key repeats are swallowed for keys this dispatcher
 * consumed, and the matching key-up is consumed too, so a held
 * key cannot leak into the underlying UI. {@link #reset()} drops
 * the held-key state (prepare / player replacement / web
 * playback).
 */
public final class DiscMenuKeyDispatcher {

    private final SparseBooleanArray heldKeys = new SparseBooleanArray();

    /** Drops held-key state. */
    public void reset() {
        heldKeys.clear();
    }

    /**
     * Handles {@code event} for {@code menu}. {@code openMenu} is
     * asked to open a menu by action name and returns whether the
     * request was accepted. Returns true when the event was
     * consumed.
     */
    public boolean dispatch(KeyEvent event, @Nullable DiscMenuController menu,
                            Predicate<String> openMenu) {
        int keyCode = event.getKeyCode();
        if (event.getAction() == KeyEvent.ACTION_UP) {
            if (!heldKeys.get(keyCode)) return false;
            heldKeys.delete(keyCode);
            return true;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (event.getRepeatCount() > 0) return heldKeys.get(keyCode);
        heldKeys.delete(keyCode);
        if (menu == null) return false;
        String action = switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP -> "up";
            case KeyEvent.KEYCODE_DPAD_DOWN -> "down";
            case KeyEvent.KEYCODE_DPAD_LEFT -> "left";
            case KeyEvent.KEYCODE_DPAD_RIGHT -> "right";
            case KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "select";
            case KeyEvent.KEYCODE_MEDIA_TOP_MENU -> "menu";
            case KeyEvent.KEYCODE_MENU -> "title-menu";
            case KeyEvent.KEYCODE_TV_CONTENTS_MENU -> "popup";
            default -> null;
        };
        if (action == null) return false;
        boolean opensMenu = "menu".equals(action)
                || "title-menu".equals(action)
                || "popup".equals(action);
        boolean handled = opensMenu
                ? menu.isAvailable() && openMenu.test(action)
                : menu.isActive() && menu.sendAction(action);
        if (!handled) return false;
        heldKeys.put(keyCode, true);
        return true;
    }
}
