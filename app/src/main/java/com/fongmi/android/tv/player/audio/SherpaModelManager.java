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
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Downloads and stores the on-device sherpa-onnx streaming ASR model
 * (bilingual zh/en zipformer, small) used by
 * {@link AudioTranslationService#LOCAL}.
 *
 * <p>The model is only published as a single {@code .tar.bz2} release
 * asset on GitHub (there is no Hugging Face repo with individual files
 * for the small variant; the non-small bilingual model's int8 encoder
 * alone is ~182 MB). The archive is therefore streamed through a
 * bzip2/tar reader and only the four files the recognizer needs are
 * kept; everything else (fp32 weights, test wavs, ...) is discarded
 * while streaming, so disk use stays at the kept size (~58 MB) even
 * though the download itself is ~458 MB.
 *
 * <p>Layout: {@code filesDir/asr/<model-id>/} containing the model
 * files plus a {@code .complete} marker written last. Files are first
 * written as {@code <name>.part} and renamed into place, so an
 * interrupted download never looks installed.
 */
public final class SherpaModelManager {

    public static final String MODEL_ID = "sherpa-onnx-streaming-zipformer-small-bilingual-zh-en-2023-02-16";
    public static final String ENCODER_FILE = "encoder-epoch-99-avg-1.int8.onnx";
    public static final String DECODER_FILE = "decoder-epoch-99-avg-1.onnx";
    public static final String JOINER_FILE = "joiner-epoch-99-avg-1.int8.onnx";
    public static final String TOKENS_FILE = "tokens.txt";
    public static final List<String> MODEL_FILES = List.of(ENCODER_FILE, DECODER_FILE, JOINER_FILE, TOKENS_FILE);

    private static final String DOWNLOAD_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" + MODEL_ID + ".tar.bz2";
    /** Archive size verified against the release asset; only a UI hint / progress fallback. */
    public static final long DOWNLOAD_BYTES = 458_187_351L;
    private static final String MARKER_FILE = ".complete";
    private static final String PART_SUFFIX = ".part";
    private static final long PROGRESS_STEP_BYTES = 256 * 1024;

    private static final AtomicBoolean DOWNLOADING = new AtomicBoolean();
    @Nullable private static volatile Call activeCall;

    public interface ProgressCallback {

        /** Called on the downloading thread; {@code total} is -1 when unknown. */
        void onProgress(long downloadedBytes, long totalBytes);
    }

    private SherpaModelManager() {
    }

    public static File modelDir() {
        return new File(new File(App.get().getFilesDir(), "asr"), MODEL_ID);
    }

    public static File modelFile(String name) {
        return new File(modelDir(), name);
    }

    /** Cheap check: completion marker plus every model file present and non-empty. */
    public static boolean isInstalled() {
        File dir = modelDir();
        if (!new File(dir, MARKER_FILE).isFile()) return false;
        for (String name : MODEL_FILES) {
            File file = new File(dir, name);
            if (!file.isFile() || file.length() == 0) return false;
        }
        return true;
    }

    public static long installedBytes() {
        long total = 0;
        for (String name : MODEL_FILES) total += modelFile(name).length();
        return total;
    }

    public static boolean isDownloading() {
        return DOWNLOADING.get();
    }

    public static void cancelDownload() {
        Call call = activeCall;
        if (call != null) call.cancel();
    }

    /** Removes the model (and any partial download). No-op while downloading. */
    public static boolean delete() {
        if (DOWNLOADING.get()) return false;
        return deleteRecursively(modelDir());
    }

    /**
     * Blocking download + extraction; call from a background thread.
     * Only one download runs at a time.
     */
    public static void download(@Nullable ProgressCallback callback) throws IOException {
        if (isInstalled()) return;
        if (!DOWNLOADING.compareAndSet(false, true)) throw new IOException("Model download already in progress");
        try {
            downloadArchive(callback);
        } finally {
            activeCall = null;
            DOWNLOADING.set(false);
        }
    }

    private static void downloadArchive(@Nullable ProgressCallback callback) throws IOException {
        File dir = modelDir();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create model directory");
        // A stale marker must not survive a re-download.
        new File(dir, MARKER_FILE).delete();
        OkHttpClient client = OkHttp.client().newBuilder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .build();
        Call call = client.newCall(new Request.Builder().url(DOWNLOAD_URL).build());
        activeCall = call;
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) throw new IOException("Model download HTTP " + response.code());
            ResponseBody body = response.body();
            if (body == null) throw new IOException("Model download has no body");
            long total = body.contentLength() > 0 ? body.contentLength() : DOWNLOAD_BYTES;
            extract(body.byteStream(), dir, total, callback);
        } catch (IOException e) {
            deleteParts(dir);
            throw call.isCanceled() ? new IOException("Model download cancelled", e) : e;
        }
        if (!isInstalledFiles(dir)) {
            deleteParts(dir);
            throw new IOException("Model archive is missing required files");
        }
        File marker = new File(dir, MARKER_FILE);
        try (OutputStream output = new FileOutputStream(marker)) {
            output.write(MODEL_ID.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if (callback != null) callback.onProgress(DOWNLOAD_BYTES, DOWNLOAD_BYTES);
    }

    private static void extract(InputStream raw, File dir, long total, @Nullable ProgressCallback callback) throws IOException {
        Set<String> wanted = Set.copyOf(MODEL_FILES);
        CountingInputStream counting = new CountingInputStream(new BufferedInputStream(raw, 64 * 1024), total, callback);
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new BZip2CompressorInputStream(counting))) {
            TarArchiveEntry entry;
            byte[] buffer = new byte[64 * 1024];
            while ((entry = tar.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = new File(entry.getName()).getName();
                if (!wanted.contains(name)) continue;
                File part = new File(dir, name + PART_SUFFIX);
                try (OutputStream output = new FileOutputStream(part)) {
                    int read;
                    while ((read = tar.read(buffer)) != -1) output.write(buffer, 0, read);
                }
                File target = new File(dir, name);
                if (target.exists() && !target.delete()) throw new IOException("Cannot replace " + name);
                if (!part.renameTo(target)) throw new IOException("Cannot store " + name);
            }
        }
    }

    private static boolean isInstalledFiles(File dir) {
        for (String name : MODEL_FILES) {
            File file = new File(dir, name);
            if (!file.isFile() || file.length() == 0) return false;
        }
        return true;
    }

    private static void deleteParts(File dir) {
        for (String name : MODEL_FILES) new File(dir, name + PART_SUFFIX).delete();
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
