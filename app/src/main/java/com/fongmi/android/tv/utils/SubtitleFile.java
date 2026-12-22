package com.fongmi.android.tv.utils;

import androidx.annotation.Nullable;
import androidx.media3.common.MimeTypes;

import com.github.catvod.utils.UriUtil;

import java.util.Locale;

public final class SubtitleFile {

    public static boolean isSubtitle(String path) {
        return isSubtitleExtension(getExtension(path));
    }

    public static String getMimeType(String path) {
        if (path == null || path.isEmpty()) return "";
        String mimeType = findMimeType(getExtension(path));
        return mimeType == null ? MimeTypes.APPLICATION_SUBRIP : mimeType;
    }

    public static String getMimeType(String name, String path) {
        String mimeType = findMimeType(getExtension(name));
        if (mimeType != null) return mimeType;
        return getMimeType(path == null || path.isEmpty() ? name : path);
    }

    static String getExtension(String text) {
        if (text == null || text.isEmpty()) return "";
        String path = text.trim();
        if (path.contains("://")) path = UriUtil.stripQueryAndFragment(path);
        int index = path.lastIndexOf('.');
        return index < 0 ? "" : path.substring(index).toLowerCase(Locale.ROOT);
    }

    static boolean isSubtitleExtension(String extension) {
        return findMimeType(extension) != null;
    }

    @Nullable
    private static String findMimeType(String extension) {
        // Degraded: public MimeTypes has no
        // getSubtitleMimeTypeFromExtension; map app-side.
        return switch (extension) {
            case ".srt" -> MimeTypes.APPLICATION_SUBRIP;
            case ".vtt" -> MimeTypes.TEXT_VTT;
            case ".ass", ".ssa" -> MimeTypes.TEXT_SSA;
            case ".ttml", ".xml", ".dfxp" -> MimeTypes.APPLICATION_TTML;
            case ".mp4vtt" -> MimeTypes.APPLICATION_MP4VTT;
            default -> null;
        };
    }
}
