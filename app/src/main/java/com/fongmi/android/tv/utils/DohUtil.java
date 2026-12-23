package com.fongmi.android.tv.utils;

import com.fongmi.android.tv.R;

/**
 * DoH entry names come from the user's config JSON, so they arrive in
 * whatever language the config author used. Map the well-known names
 * to localized strings for display; unknown names pass through.
 * The stored config value is never changed.
 */
public class DohUtil {

    public static String displayName(String name) {
        if (name == null) return "";
        return switch (name.trim()) {
            case "系统", "系統", "System" -> ResUtil.getString(R.string.doh_system);
            case "腾讯", "騰訊", "Tencent" -> ResUtil.getString(R.string.doh_tencent);
            case "阿里", "Alibaba" -> ResUtil.getString(R.string.doh_alibaba);
            case "适合境外", "適合境外", "Best overseas" -> ResUtil.getString(R.string.doh_overseas);
            case "适合境内", "適合境內", "Best in mainland China" -> ResUtil.getString(R.string.doh_mainland);
            default -> name;
        };
    }
}
