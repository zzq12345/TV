package com.fongmi.android.tv.player.audio;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.App;
import com.github.catvod.net.OkHttp;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Downloads and stores the on-device sherpa-onnx streaming ASR models
 * (one {@link LanguagePack} per source language) used by
 * {@link AudioTranslationService#LOCAL}.
 *
 * <p>Every pack is only published as a single {@code .tar.bz2}
 * release asset on GitHub. The archive is streamed through a
 * bzip2/tar reader and only the four files the recognizer needs
 * (encoder/decoder/joiner/tokens) are kept; everything else (fp32
 * weights where an int8 variant exists, test wavs, ...) is discarded
 * while streaming, so disk use stays at the kept size even though
 * some downloads are several hundred MB.
 *
 * <p>Archive member names differ per model
 * ({@code encoder-epoch-99-avg-1.int8.onnx}, {@code encoder.onnx},
 * ...), so extraction selects members by name pattern (see
 * {@link #slotOf(String)} / {@link #rankOf(Slot, String, String)})
 * and stores them under unified names
 * ({@code encoder.onnx}/{@code decoder.onnx}/{@code joiner.onnx}/
 * {@code tokens.txt}). Installs made before language packs existed
 * keep their epoch-suffixed file names; file resolution recognises
 * those too, so an already-downloaded bilingual pack stays usable.
 *
 * <p>Layout: {@code filesDir/asr/<model-id>/} per pack, containing
 * the model files plus a {@code .complete} marker written last.
 * Files are first written as {@code <name>.part} and renamed into
 * place, so an interrupted download never looks installed.
 *
 * <p>This class deliberately does not read the selected language
 * pack from settings (that would be a package cycle: settings
 * already depend on this class). Callers resolve the selected pack
 * code themselves and pass it in. The no-argument methods are
 * legacy shims for callers that predate language packs:
 * {@link #isInstalled()} reports whether <em>any</em> pack is
 * installed, the rest act on {@link #DEFAULT_PACK}.
 */
public final class SherpaModelManager {

    /**
     * One downloadable source-language model. {@code code} is the
     * stable identifier stored in settings; {@code modelId} is the
     * upstream release asset name (and the on-disk directory name,
     * which keeps the pre-pack bilingual install in place).
     * {@code downloadBytes} is the verified archive size, used only
     * as a UI hint / progress fallback.
     */
    public enum LanguagePack {

        ZH_EN("zh-en", "sherpa-onnx-streaming-zipformer-small-bilingual-zh-en-2023-02-16", 458_187_351L),
        // Mandarin streaming zipformer (int8); archive is ~133 MB.
        ZH("zh", "sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30", 133_000_000L),
        // Cantonese has no streaming transducer model upstream; the
        // official streaming option is this trilingual Paraformer
        // (Mandarin + Cantonese + English). It is large (~1 GB
        // download) and heavy for TV boxes, but it is a real
        // streaming Cantonese model, not a placeholder.
        YUE("yue", "sherpa-onnx-streaming-paraformer-trilingual-zh-cantonese-en", 1_048_000_000L, true),
        EN("en", "sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06", 57_300_000L),
        FR("fr", "sherpa-onnx-streaming-zipformer-fr-kroko-2025-08-06", 57_200_000L),
        ES("es", "sherpa-onnx-streaming-zipformer-es-kroko-2025-08-06", 124_000_000L),
        // No streaming Japanese-only model; this multilingual pack
        // (ar/en/id/ja/ru/th/vi/zh) is the one that covers Japanese.
        JA("ja", "sherpa-onnx-streaming-zipformer-ar_en_id_ja_ru_th_vi_zh-2025-02-10", 259_000_000L),
        DE("de", "sherpa-onnx-streaming-zipformer-de-kroko-2025-08-06", 57_600_000L),
        KO("ko", "sherpa-onnx-streaming-zipformer-korean-2024-06-16", 418_000_000L);

        public final String code;
        public final String modelId;
        public final long downloadBytes;
        /** Paraformer packs have encoder/decoder/tokens, no joiner. */
        public final boolean paraformer;

        LanguagePack(String code, String modelId, long downloadBytes) {
            this(code, modelId, downloadBytes, false);
        }

        LanguagePack(String code, String modelId, long downloadBytes, boolean paraformer) {
            this.code = code;
            this.modelId = modelId;
            this.downloadBytes = downloadBytes;
            this.paraformer = paraformer;
        }

        boolean requires(Slot slot) {
            return slot != Slot.JOINER || !paraformer;
        }

        public String downloadUrl() {
            return "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" + modelId + ".tar.bz2";
        }

        /** Unknown / unset codes fall back to {@link #DEFAULT_PACK}. */
        public static LanguagePack fromCode(@Nullable String code) {
            if (code != null) {
                for (LanguagePack pack : values()) if (pack.code.equalsIgnoreCase(code.strip())) return pack;
            }
            return DEFAULT_PACK;
        }
    }

    /** The four files a streaming transducer recognizer needs. */
    enum Slot {

        ENCODER(ENCODER_FILE),
        DECODER(DECODER_FILE),
        JOINER(JOINER_FILE),
        TOKENS(TOKENS_FILE);

        final String fileName;

        Slot(String fileName) {
            this.fileName = fileName;
        }
    }

    public static final LanguagePack DEFAULT_PACK = LanguagePack.ZH_EN;
    public static final List<LanguagePack> PACKS = List.of(LanguagePack.values());

    /** Legacy aliases for the default (bilingual zh/en) pack. */
    public static final String MODEL_ID = DEFAULT_PACK.modelId;
    public static final long DOWNLOAD_BYTES = DEFAULT_PACK.downloadBytes;

    /** Unified on-disk names new downloads are stored under. */
    public static final String ENCODER_FILE = "encoder.onnx";
    public static final String DECODER_FILE = "decoder.onnx";
    public static final String JOINER_FILE = "joiner.onnx";
    public static final String TOKENS_FILE = "tokens.txt";
    public static final List<String> MODEL_FILES = List.of(ENCODER_FILE, DECODER_FILE, JOINER_FILE, TOKENS_FILE);

    private static final String MARKER_FILE = ".complete";
    private static final String PART_SUFFIX = ".part";
    private static final long PROGRESS_STEP_BYTES = 256 * 1024;
    private static final Pattern EPOCH = Pattern.compile("epoch-(\\d+)");

    /** Only one pack downloads at a time, whichever it is. */
    private static final AtomicBoolean DOWNLOADING = new AtomicBoolean();
    @Nullable private static volatile LanguagePack downloadingPack;
    @Nullable private static volatile Call activeCall;

    public interface ProgressCallback {

        /** Called on the downloading thread; {@code total} is -1 when unknown. */
        void onProgress(long downloadedBytes, long totalBytes);
    }

    private SherpaModelManager() {
    }

    public static File modelDir(LanguagePack pack) {
        return new File(new File(App.get().getFilesDir(), "asr"), pack.modelId);
    }

    public static File modelDir() {
        return modelDir(DEFAULT_PACK);
    }

    public static File modelFile(LanguagePack pack, String name) {
        return new File(modelDir(pack), name);
    }

    public static File modelFile(String name) {
        return modelFile(DEFAULT_PACK, name);
    }

    /**
     * Resolves one model file of a pack: the unified name when
     * present, otherwise the best legacy/epoch-suffixed name found
     * in the pack directory, otherwise the (missing) unified path.
     *
     * @param unifiedName one of {@link #MODEL_FILES}
     */
    public static File resolveModelFile(LanguagePack pack, String unifiedName) {
        Slot slot = slotForUnifiedName(unifiedName);
        File dir = modelDir(pack);
        File unified = new File(dir, unifiedName);
        if (slot == null || isUsable(unified)) return unified;
        File legacy = bestInDirectory(dir, slot);
        return legacy != null ? legacy : unified;
    }

    /** Encoder, decoder, joiner, tokens of a pack, in that order. */
    public static File[] modelFiles(LanguagePack pack) {
        File[] files = new File[Slot.values().length];
        for (Slot slot : Slot.values()) files[slot.ordinal()] = resolveModelFile(pack, slot.fileName);
        return files;
    }

    /** Cheap check: completion marker plus every model file present and non-empty. */
    public static boolean isInstalled(LanguagePack pack) {
        if (!new File(modelDir(pack), MARKER_FILE).isFile()) return false;
        File[] files = modelFiles(pack);
        for (Slot slot : Slot.values()) if (pack.requires(slot) && !isUsable(files[slot.ordinal()])) return false;
        return true;
    }

    public static boolean isInstalled(@Nullable String packCode) {
        return isInstalled(LanguagePack.fromCode(packCode));
    }

    /** Legacy shim: whether any language pack is installed. */
    public static boolean isInstalled() {
        for (LanguagePack pack : PACKS) if (isInstalled(pack)) return true;
        return false;
    }

    public static long installedBytes(LanguagePack pack) {
        long total = 0;
        for (File file : modelFiles(pack)) total += file.length();
        return total;
    }

    public static long installedBytes(@Nullable String packCode) {
        return installedBytes(LanguagePack.fromCode(packCode));
    }

    public static long installedBytes() {
        return installedBytes(DEFAULT_PACK);
    }

    /** Verified archive size of a pack; a UI hint / progress fallback. */
    public static long downloadBytes(LanguagePack pack) {
        return pack.downloadBytes;
    }

    public static long downloadBytes(@Nullable String packCode) {
        return downloadBytes(LanguagePack.fromCode(packCode));
    }

    public static long downloadBytes() {
        return DOWNLOAD_BYTES;
    }

    public static boolean isDownloading() {
        return DOWNLOADING.get();
    }

    public static boolean isDownloading(LanguagePack pack) {
        return DOWNLOADING.get() && downloadingPack == pack;
    }

    public static boolean isDownloading(@Nullable String packCode) {
        return isDownloading(LanguagePack.fromCode(packCode));
    }

    /** The pack currently downloading, or null. */
    @Nullable
    public static LanguagePack downloadingPack() {
        return DOWNLOADING.get() ? downloadingPack : null;
    }

    public static void cancelDownload() {
        Call call = activeCall;
        if (call != null) call.cancel();
    }

    /** Cancels only if {@code pack} is the one downloading. */
    public static void cancelDownload(LanguagePack pack) {
        if (isDownloading(pack)) cancelDownload();
    }

    public static void cancelDownload(@Nullable String packCode) {
        cancelDownload(LanguagePack.fromCode(packCode));
    }

    /** Removes a pack (and any partial download). No-op while that pack is downloading. */
    public static boolean delete(LanguagePack pack) {
        if (isDownloading(pack)) return false;
        return deleteRecursively(modelDir(pack));
    }

    public static boolean delete(@Nullable String packCode) {
        return delete(LanguagePack.fromCode(packCode));
    }

    public static boolean delete() {
        return delete(DEFAULT_PACK);
    }

    /**
     * Blocking download + extraction; call from a background thread.
     * Only one download runs at a time across all packs.
     */
    public static void download(LanguagePack pack, @Nullable ProgressCallback callback) throws IOException {
        if (isInstalled(pack)) return;
        if (!DOWNLOADING.compareAndSet(false, true)) throw new IOException("Model download already in progress");
        downloadingPack = pack;
        try {
            downloadArchive(pack, callback);
        } finally {
            activeCall = null;
            downloadingPack = null;
            DOWNLOADING.set(false);
        }
    }

    public static void download(@Nullable String packCode, @Nullable ProgressCallback callback) throws IOException {
        download(LanguagePack.fromCode(packCode), callback);
    }

    public static void download(@Nullable ProgressCallback callback) throws IOException {
        download(DEFAULT_PACK, callback);
    }

    private static void downloadArchive(LanguagePack pack, @Nullable ProgressCallback callback) throws IOException {
        File dir = modelDir(pack);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create model directory");
        // A stale marker must not survive a re-download.
        new File(dir, MARKER_FILE).delete();
        OkHttpClient client = OkHttp.client().newBuilder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .build();
        Call call = client.newCall(new Request.Builder().url(pack.downloadUrl()).build());
        activeCall = call;
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) throw new IOException("Model download HTTP " + response.code());
            ResponseBody body = response.body();
            if (body == null) throw new IOException("Model download has no body");
            long total = body.contentLength() > 0 ? body.contentLength() : pack.downloadBytes;
            extract(body.byteStream(), dir, total, callback);
        } catch (IOException e) {
            deleteParts(dir);
            throw call.isCanceled() ? new IOException("Model download cancelled", e) : e;
        }
        if (!hasAllModelFiles(pack, dir)) {
            deleteParts(dir);
            throw new IOException("Model archive is missing required files");
        }
        File marker = new File(dir, MARKER_FILE);
        try (OutputStream output = new FileOutputStream(marker)) {
            output.write(pack.modelId.getBytes(StandardCharsets.UTF_8));
        }
        if (callback != null) callback.onProgress(pack.downloadBytes, pack.downloadBytes);
    }

    /**
     * Streams the archive, keeping the best-ranked member per slot
     * under its unified name. A better candidate arriving later in
     * the archive replaces the one already stored; worse or
     * unrelated members are skipped (the tar reader drains them).
     */
    private static void extract(InputStream raw, File dir, long total, @Nullable ProgressCallback callback) throws IOException {
        Map<Slot, Integer> bestRank = new EnumMap<>(Slot.class);
        CountingInputStream counting = new CountingInputStream(new BufferedInputStream(raw, 64 * 1024), total, callback);
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new BZip2CompressorInputStream(counting))) {
            TarArchiveEntry entry;
            byte[] buffer = new byte[64 * 1024];
            while ((entry = tar.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String path = entry.getName();
                String name = new File(path).getName();
                Slot slot = slotOf(name);
                if (slot == null) continue;
                int rank = rankOf(slot, path, name);
                if (rank <= bestRank.getOrDefault(slot, Integer.MIN_VALUE)) continue;
                File part = new File(dir, slot.fileName + PART_SUFFIX);
                try (OutputStream output = new FileOutputStream(part)) {
                    int read;
                    while ((read = tar.read(buffer)) != -1) output.write(buffer, 0, read);
                }
                File target = new File(dir, slot.fileName);
                if (target.exists() && !target.delete()) throw new IOException("Cannot replace " + slot.fileName);
                if (!part.renameTo(target)) throw new IOException("Cannot store " + slot.fileName);
                bestRank.put(slot, rank);
            }
        }
    }

    /** Which slot an archive member / on-disk file name belongs to, or null. */
    @Nullable
    private static Slot slotOf(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals(TOKENS_FILE)) return Slot.TOKENS;
        if (!lower.endsWith(".onnx")) return null;
        if (lower.startsWith("encoder")) return Slot.ENCODER;
        if (lower.startsWith("decoder")) return Slot.DECODER;
        if (lower.startsWith("joiner")) return Slot.JOINER;
        return null;
    }

    @Nullable
    private static Slot slotForUnifiedName(String unifiedName) {
        for (Slot slot : Slot.values()) if (slot.fileName.equals(unifiedName)) return slot;
        return null;
    }

    /**
     * Preference among candidates for one slot; higher wins.
     * Encoder/joiner prefer int8 weights (much smaller, same
     * recognizer config), the decoder prefers fp32 (it is small and
     * is the variant upstream ships unquantized). Later epochs beat
     * earlier ones, plain names beat chunk-size variants, and
     * shallower archive paths beat nested ones (e.g. a stray
     * {@code test_wavs/tokens.txt}).
     */
    private static int rankOf(Slot slot, String path, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        boolean int8 = lower.contains("int8");
        int rank = 0;
        if (slot == Slot.ENCODER || slot == Slot.JOINER) rank += int8 ? 1_000_000 : 0;
        if (slot == Slot.DECODER) rank += int8 ? 500_000 : 0;
        Matcher epoch = EPOCH.matcher(lower);
        if (epoch.find()) rank += Integer.parseInt(epoch.group(1)) * 1_000;
        if (lower.contains("chunk")) rank -= 100;
        int depth = 0;
        for (int i = 0; i < path.length(); i++) if (path.charAt(i) == '/') depth++;
        return rank - depth;
    }

    /** Best legacy-named file for a slot already on disk, or null. */
    @Nullable
    private static File bestInDirectory(File dir, Slot slot) {
        File[] children = dir.listFiles();
        if (children == null) return null;
        File best = null;
        int bestRank = Integer.MIN_VALUE;
        for (File child : children) {
            if (!isUsable(child) || slotOf(child.getName()) != slot) continue;
            int rank = rankOf(slot, child.getName(), child.getName());
            if (rank > bestRank) {
                best = child;
                bestRank = rank;
            }
        }
        return best;
    }

    private static boolean hasAllModelFiles(LanguagePack pack, File dir) {
        for (Slot slot : Slot.values()) {
            if (!pack.requires(slot)) continue;
            File unified = new File(dir, slot.fileName);
            if (!isUsable(unified) && bestInDirectory(dir, slot) == null) return false;
        }
        return true;
    }

    private static boolean isUsable(File file) {
        return file.isFile() && file.length() > 0;
    }

    private static void deleteParts(File dir) {
        for (Slot slot : Slot.values()) new File(dir, slot.fileName + PART_SUFFIX).delete();
    }

    private static boolean deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        return !file.exists() || file.delete();
    }

    private static final class CountingInputStream extends InputStream {

        private final InputStream input;
        private final long total;
        @Nullable private final ProgressCallback callback;
        private long downloaded;
        private long reported;

        CountingInputStream(InputStream input, long total, @Nullable ProgressCallback callback) {
            this.input = input;
            this.total = total;
            this.callback = callback;
        }

        @Override
        public int read() throws IOException {
            int value = input.read();
            if (value != -1) advance(1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = input.read(buffer, offset, length);
            if (read > 0) advance(read);
            return read;
        }

        private void advance(int count) {
            downloaded += count;
            if (callback == null || downloaded - reported < PROGRESS_STEP_BYTES) return;
            reported = downloaded;
            callback.onProgress(downloaded, total);
        }

        @Override
        public void close() throws IOException {
            input.close();
        }
    }
}
