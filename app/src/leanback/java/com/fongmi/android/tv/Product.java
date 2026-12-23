package com.fongmi.android.tv;

import com.fongmi.android.tv.bean.Style;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.utils.ResUtil;

public class Product {

    // Leanback layouts are scaled by AutoSize to a 960dp design width
    // (see leanback AndroidManifest), and BaseActivity forces the same
    // density. Poster sizes must therefore be computed in design dp and
    // converted with that density, not with the application context:
    // on a phone the app context still reports portrait, so the old
    // screen-width math produced posters only half a row wide.
    private static final float DESIGN_WIDTH = 960f;

    public static int getDeviceType() {
        return 0;
    }

    public static int getColumn() {
        return Math.abs(PlayerSetting.getSize() - 7);
    }

    public static int getColumn(Style style) {
        return style.isLand() ? getColumn() - 1 : getColumn();
    }

    private static float getDensity() {
        int longSide = Math.max(ResUtil.getScreenWidth(), ResUtil.getScreenHeight());
        return longSide > 0 ? longSide / DESIGN_WIDTH : 1f;
    }

    public static int[] getSpec(Style style) {
        int column = getColumn(style);
        float space = 48 + 16 * (column - 1);
        if (style.isOval()) space += column * 16;
        return getSpec(space, column, style);
    }

    // space is in design dp (960dp-wide layout), not pixels.
    public static int[] getSpec(float space, int column, Style style) {
        float density = getDensity();
        float widthDp = (DESIGN_WIDTH - space) / column;
        int width = Math.round(widthDp * density);
        int height = Math.round(width / style.getRatio());
        return new int[]{width, height};
    }
}
