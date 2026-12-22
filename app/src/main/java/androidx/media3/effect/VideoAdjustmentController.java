package androidx.media3.effect;

import androidx.annotation.Nullable;
import androidx.media3.common.Effect;
import androidx.media3.common.util.UnstableApi;

import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/**
 * Compatibility shim: applies a {@link VideoAdjustment} through the public
 * media3 video effects pipeline ({@code ExoPlayer.setVideoEffects}).
 *
 * <p>Partial real implementation: saturation, hue, contrast, brightness,
 * red/blue gain and (approximately, as a linear offset) shadow lift are
 * folded into a single public {@link RgbMatrix} effect. Gamma and
 * sharpness/threshold need a custom shader in the private variant and are
 * dropped here, so presets relying on them (e.g. cinema/soft gamma, clear
 * sharpening) look slightly flatter than the official build; the rest of
 * each preset still applies.
 *
 * <p>待 Actions 驗證: {@code RgbMatrix.getMatrix} is assumed to return a
 * 4x4 matrix in column-major order (GLSL {@code mat4} upload order), and
 * {@code ExoPlayer.setVideoEffects(List<Effect>)} is the public signature
 * the method reference at the call site binds to.
 */
@UnstableApi
public final class VideoAdjustmentController {

    private final Consumer<List<Effect>> effectsSink;

    @Nullable
    private VideoAdjustment current;

    public VideoAdjustmentController(Consumer<List<Effect>> effectsSink) {
        this.effectsSink = effectsSink;
    }

    /**
     * Applies {@code adjustment}. {@code playWhenReady} is the caller's
     * playback state; the public effects pipeline applies effects whether
     * or not playback is running, so it does not change behaviour here.
     */
    public void setAdjustment(@Nullable VideoAdjustment adjustment, boolean playWhenReady) {
        if (adjustment == null || adjustment.isIdentity()) {
            clear();
            return;
        }
        if (adjustment.equals(current)) return;
        current = adjustment;
        float[] matrix = toColumnMajorMatrix(adjustment);
        RgbMatrix effect = (presentationTimeUs, useHdr) -> matrix.clone();
        effectsSink.accept(Collections.singletonList(effect));
    }

    public void clear() {
        if (current == null) return;
        current = null;
        effectsSink.accept(Collections.emptyList());
    }

    @Nullable
    public VideoAdjustment getAdjustment() {
        return current;
    }

    /**
     * Builds the combined color matrix in row-major math form
     * ({@code out = M * [r, g, b, 1]}), then transposes it into the
     * column-major layout {@link RgbMatrix} expects.
     */
    private static float[] toColumnMajorMatrix(VideoAdjustment adjustment) {
        double[][] matrix = multiply(contrastBrightness(adjustment),
                multiply(gains(adjustment), multiply(hue(adjustment.hue), saturation(adjustment.saturation))));
        float[] columnMajor = new float[16];
        for (int row = 0; row < 4; row++) {
            for (int column = 0; column < 4; column++) {
                columnMajor[column * 4 + row] = (float) matrix[row][column];
            }
        }
        return columnMajor;
    }

    private static double[][] saturation(float saturation) {
        double s = saturation;
        return new double[][]{
                {0.213 + 0.787 * s, 0.715 - 0.715 * s, 0.072 - 0.072 * s, 0},
                {0.213 - 0.213 * s, 0.715 + 0.285 * s, 0.072 - 0.072 * s, 0},
                {0.213 - 0.213 * s, 0.715 - 0.715 * s, 0.072 + 0.928 * s, 0},
                {0, 0, 0, 1}};
    }

    private static double[][] hue(float hueDegrees) {
        double radians = Math.toRadians(hueDegrees);
        double cos = Math.cos(radians);
        double sin = Math.sin(radians);
        return new double[][]{
                {0.213 + cos * 0.787 - sin * 0.213, 0.715 - cos * 0.715 - sin * 0.715, 0.072 - cos * 0.072 + sin * 0.928, 0},
                {0.213 - cos * 0.213 + sin * 0.143, 0.715 + cos * 0.285 + sin * 0.140, 0.072 - cos * 0.072 - sin * 0.283, 0},
                {0.213 - cos * 0.213 - sin * 0.787, 0.715 - cos * 0.715 + sin * 0.715, 0.072 + cos * 0.928 + sin * 0.072, 0},
                {0, 0, 0, 1}};
    }

    private static double[][] gains(VideoAdjustment adjustment) {
        return new double[][]{
                {adjustment.redGain, 0, 0, 0},
                {0, 1, 0, 0},
                {0, 0, adjustment.blueGain, 0},
                {0, 0, 0, 1}};
    }

    private static double[][] contrastBrightness(VideoAdjustment adjustment) {
        double contrast = adjustment.contrast;
        // Contrast pivots around mid grey; brightness and the linear
        // shadow-lift approximation are plain offsets. Gamma and
        // sharpness/threshold cannot be expressed in a color matrix.
        double offset = 0.5 - 0.5 * contrast + adjustment.brightness + adjustment.shadowLift;
        return new double[][]{
                {contrast, 0, 0, offset},
                {0, contrast, 0, offset},
                {0, 0, contrast, offset},
                {0, 0, 0, 1}};
    }

    private static double[][] multiply(double[][] left, double[][] right) {
        double[][] result = new double[4][4];
        for (int row = 0; row < 4; row++) {
            for (int column = 0; column < 4; column++) {
                double sum = 0;
                for (int k = 0; k < 4; k++) sum += left[row][k] * right[k][column];
                result[row][column] = sum;
            }
        }
        return result;
    }
}
