package androidx.media3.common.util;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Compatibility shim: writes a fontconfig configuration for native
 * consumers (mpv/libass) pointing at the app's external font directories,
 * with a cache directory and a generic sans-serif fallback alias.
 * NOTE: the private variant may include additional system font dirs or
 * aliases; this version covers the app font dirs plus /system/fonts,
 * which is what ExternalFont's call site needs.
 */
public final class AndroidFontConfig {

    private AndroidFontConfig() {
    }

    public static File writeForNative(File configFile, File cacheDirectory, List<File> fontDirectories)
            throws IOException {
        File parent = configFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create font config directory: " + parent);
        }
        if (!cacheDirectory.exists() && !cacheDirectory.mkdirs()) {
            throw new IOException("Cannot create font cache directory: " + cacheDirectory);
        }
        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\"?>\n");
        xml.append("<!DOCTYPE fontconfig SYSTEM \"fonts.dtd\">\n");
        xml.append("<fontconfig>\n");
        for (File directory : fontDirectories) {
            if (directory == null) continue;
            if (!directory.exists()) directory.mkdirs();
            xml.append("  <dir>").append(escape(directory.getAbsolutePath())).append("</dir>\n");
        }
        xml.append("  <dir>/system/fonts</dir>\n");
        xml.append("  <cachedir>").append(escape(cacheDirectory.getAbsolutePath())).append("</cachedir>\n");
        xml.append("  <alias>\n");
        xml.append("    <family>sans-serif</family>\n");
        xml.append("    <prefer><family>Roboto</family><family>Noto Sans</family></prefer>\n");
        xml.append("  </alias>\n");
        xml.append("</fontconfig>\n");
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(configFile), StandardCharsets.UTF_8)) {
            writer.write(xml.toString());
        }
        return configFile;
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
