package androidx.media3.common;

import androidx.annotation.IntDef;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Compatibility shim. Values are persisted as ints and used as indices into
 * R.array.select_dolby_vision_output (Auto / On / Off), so the numeric
 * values and their order are part of the contract.
 */
public final class DolbyVisionOutputPolicy {

    public static final int AUTO = 0;
    public static final int ASSUME_SUPPORTED = 1;
    public static final int ASSUME_UNSUPPORTED = 2;

    @Retention(RetentionPolicy.SOURCE)
    @IntDef({AUTO, ASSUME_SUPPORTED, ASSUME_UNSUPPORTED})
    public @interface Mode {
    }

    private DolbyVisionOutputPolicy() {
    }
}
