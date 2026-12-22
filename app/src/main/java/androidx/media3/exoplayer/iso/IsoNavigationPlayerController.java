package androidx.media3.exoplayer.iso;

import android.content.Context;

import androidx.annotation.Nullable;
import androidx.media3.common.DiscMenuController;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.MediaSource;

import java.util.function.Consumer;

/**
 * Compatibility shim: ISO disc-navigation controller.
 *
 * <p>Degradation (empty shell): without the private BD-J/ISO
 * navigation stack there is no disc menu, so this controller passes
 * the player and media sources through unchanged, never reports
 * navigation playback, and answers menu-open requests with
 * {@link OpenResult#RUNTIME_MISSING} (the app shows the
 * missing-module message). Non-ISO playback is completely
 * unaffected; ISO items play only as far as the regular extractors
 * can handle them, with no menu/title navigation.
 */
public final class IsoNavigationPlayerController implements DiscMenuController {

    private final ExoPlayer player;

    public IsoNavigationPlayerController(ExoPlayer player) {
        this.player = player;
    }

    public Player getPlayer() {
        return player;
    }

    /**
     * Prepares a media source for playback. Returns the source
     * unchanged in this shim; the private variant rewrites ISO items
     * into a navigable disc source and may return null on failure.
     */
    @Nullable
    public MediaSource prepareMediaSource(Context context, MediaSource mediaSource,
                                          DataSource.Factory dataSourceFactory) {
        return mediaSource;
    }

    /** True while disc navigation playback is running; never here. */
    public boolean isStarted() {
        return false;
    }

    public void close() {
        // Nothing to release in the degraded implementation.
    }

    @Override
    public boolean open(String action, Consumer<OpenResult> callback) {
        callback.accept(OpenResult.RUNTIME_MISSING);
        return true;
    }

    @Override
    public boolean sendAction(String action) {
        return false;
    }

    @Override
    public boolean isActive() {
        return false;
    }

    @Override
    public boolean isNavigationPlayback() {
        return false;
    }

    @Override
    public boolean supportsPointer() {
        return false;
    }
}
