package androidx.media3.common;

/**
 * Compatibility shim (added for the 5.9.8 port): temporary
 * long-press speed override, new in upstream 5.9.8. Public media3
 * 1.11.2 has no such type; this reproduces the 5.9.3 app behaviour
 * (remember the pre-press speed once, restore it on release).
 */
public final class PlaybackSpeedOverride {

    private float speedBeforePress = Float.NaN;

    /** Applies {@code speed}; false if the player cannot set speed. */
    public boolean start(Player player, float speed) {
        if (player == null || !player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) return false;
        float previous = player.getPlaybackParameters().speed;
        player.setPlaybackParameters(player.getPlaybackParameters().withSpeed(speed));
        if (Float.isNaN(speedBeforePress)) speedBeforePress = previous;
        return true;
    }

    /** Restores the pre-press speed, if an override is active. */
    public void restore(Player player) {
        if (Float.isNaN(speedBeforePress)) return;
        float speed = speedBeforePress;
        clear();
        if (player != null && player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) {
            player.setPlaybackParameters(player.getPlaybackParameters().withSpeed(speed));
        }
    }

    public void clear() {
        speedBeforePress = Float.NaN;
    }
}
