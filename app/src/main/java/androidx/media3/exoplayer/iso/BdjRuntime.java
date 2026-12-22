package androidx.media3.exoplayer.iso;

import android.content.Context;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;

import java.io.IOException;

/**
 * Compatibility shim: BD-J runtime entry point.
 *
 * <p>Degradation (empty shell): the BD-J runtime module is part of
 * the private variant and is not available in this hybrid build, so
 * {@link #prepare} always fails with an {@link IOException} (the
 * module test in the app reports the failure instead of claiming the
 * runtime is ready) and {@link #getStatus} reports unavailable with
 * no restart required. Blu-ray ISO menu navigation stays disabled;
 * plain playback of non-ISO media is unaffected.
 */
public final class BdjRuntime {

    private BdjRuntime() {
    }

    public static final class Status {

        public final boolean available;
        public final boolean restartRequired;

        Status(boolean available, boolean restartRequired) {
            this.available = available;
            this.restartRequired = restartRequired;
        }
    }

    public static Status getStatus(Context context) {
        return new Status(false, false);
    }

    public static void prepare(Context context, CancellationSignal signal) throws IOException {
        if (signal != null && signal.isCanceled()) throw new OperationCanceledException();
        throw new IOException("BD-J runtime is not available in this build");
    }
}
