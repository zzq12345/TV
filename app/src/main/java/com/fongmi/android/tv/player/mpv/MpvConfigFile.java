package com.fongmi.android.tv.player.mpv;

import android.net.Uri;

import androidx.annotation.Nullable;

import com.github.catvod.utils.Path;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

public final class MpvConfigFile {

    private static final String MPV_CONF = "mpv.conf";

    public static String read() {
        return Path.read(Path.mpv(MPV_CONF));
    }

    public static String read(Uri uri) throws IOException {
        try (InputStream input = Path.open(uri, "Unable to open mpv.conf")) {
            InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder());
            StringBuilder content = new StringBuilder();
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) != -1) content.append(buffer, 0, count);
            return content.toString();
        }
    }

    @Nullable
    public static File getSubtitleFontsDirectory() {
        // App-side replacement for the private MpvConfigFileInspector
        // absent from the NewTV2 AAR: parse sub-fonts-dir from
        // mpv.conf (last assignment wins, as in mpv), resolving
        // relative paths against the mpv config directory.
        String content = read();
        if (content == null) return null;
        String value = null;
        for (String line : content.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("#") || trimmed.startsWith("[")) continue;
            int equals = trimmed.indexOf('=');
            if (equals <= 0) continue;
            if (!"sub-fonts-dir".equals(trimmed.substring(0, equals).trim())) continue;
            value = trimmed.substring(equals + 1).trim();
        }
        if (value == null || value.isEmpty()) return null;
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        File directory = new File(value);
        return directory.isAbsolute() ? directory : new File(Path.mpv(), value);
    }

    public static boolean write(String content) {
        try {
            Path.writeAtomically(Path.mpv(MPV_CONF), content.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException | SecurityException e) {
            return false;
        }
    }
}
