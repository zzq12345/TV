package androidx.media3.exoplayer.iso;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.MediaItem;

import java.util.Locale;

/**
 * Compatibility shim: identifies disc-image media items so the app
 * can skip end-trim/preload handling for them.
 *
 * <p>Real detection by URI path extension (.iso) and mime type
 * (application/x-iso9660-image). Degradation vs the private variant:
 * no content sniffing and no edition/playlist preparation, so an ISO
 * served from an extension-less URL with a generic mime type is not
 * recognised (end-trim/preload would then be attempted for it).
 */
public final class IsoDiscPreparation {

    private IsoDiscPreparation() {
    }

    public static boolean isIso(@Nullable MediaItem mediaItem) {
        if (mediaItem == null || mediaItem.localConfiguration == null) return false;
        String mimeType = mediaItem.localConfiguration.mimeType;
        if ("application/x-iso9660-image".equals(mimeType)) return true;
        return isIsoUri(mediaItem.localConfiguration.uri);
    }

    public static boolean isIsoUri(@Nullable Uri uri) {
        if (uri == null) return false;
        String path = uri.getPath();
        if (path == null) path = uri.toString();
        return path.toLowerCase(Locale.ROOT).endsWith(".iso");
    }
}
