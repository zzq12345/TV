package com.fongmi.android.tv.player.audio;

import android.util.Log;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.player.audio.SherpaModelManager.LanguagePack;
import com.k2fsa.sherpa.onnx.EndpointConfig;
import com.k2fsa.sherpa.onnx.EndpointRule;
import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

import java.io.File;
import java.io.IOException;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Reference-counted {@link OnlineRecognizer} cache, one entry per
 * {@link LanguagePack}.
 *
 * <p>Loading a model takes seconds and a few hundred MB of native
 * memory on TV boxes, so sessions share one recognizer per pack
 * (each session still owns its own {@code OnlineStream}). Only the
 * most recently acquired pack stays cached once idle: acquiring a
 * different pack releases every idle recognizer of the old pack, so
 * switching language frees the old model instead of holding two.
 * A recognizer still referenced by a live session is never released
 * under it; it is freed when its last reference goes away and it is
 * no longer the most recent pack.
 *
 * <p>Callers must serialize native calls on the returned recognizer
 * instance ({@code synchronized (recognizer)}) because sherpa-onnx
 * does not document concurrent decode on one recognizer.
 *
 * <p>NOTE: the sherpa-onnx Java API jar is supplied by the build
 * workflow (app/libs) and is not present in this working tree, so the
 * builder/method signatures below follow the official java-api but
 * could not be compile-verified locally.
 */
final class SherpaRecognizerPool {

    private static final String TAG = "SubtitleTranslation";
    private static final int SAMPLE_RATE = 16_000;
    /** Phones get 4 decode threads; 4-core boxes (N1) stay at 2 to leave room for playback. */
    private static final int NUM_THREADS = Runtime.getRuntime().availableProcessors() >= 8 ? 4 : 2;

    private static final class Entry {

        final OnlineRecognizer recognizer;
        int references;

        Entry(OnlineRecognizer recognizer) {
            this.recognizer = recognizer;
        }
    }

    private static final Map<LanguagePack, Entry> ENTRIES = new EnumMap<>(LanguagePack.class);
    @Nullable private static LanguagePack lastPack;

    private SherpaRecognizerPool() {
    }

    /**
     * Returns the shared recognizer for {@code pack}, loading the
     * model on first use and releasing idle recognizers of other
     * packs. Blocks the calling thread for the duration of the
     * load; call from a worker thread only.
     *
     * @throws IOException if the pack is not downloaded or a model
     *                     file is missing
     */
    static synchronized OnlineRecognizer acquire(LanguagePack pack) throws IOException {
        Entry entry = ENTRIES.get(pack);
        if (entry == null) {
            entry = new Entry(create(pack));
            ENTRIES.put(pack, entry);
        }
        entry.references++;
        lastPack = pack;
        releaseIdleExcept(pack);
        return entry.recognizer;
    }

    static synchronized OnlineRecognizer acquire(@Nullable String packCode) throws IOException {
        return acquire(LanguagePack.fromCode(packCode));
    }

    /** Legacy shim: the default (bilingual zh/en) pack. */
    static synchronized OnlineRecognizer acquire() throws IOException {
        return acquire(SherpaModelManager.DEFAULT_PACK);
    }

    static synchronized void release(@Nullable OnlineRecognizer current) {
        if (current == null) return;
        Iterator<Map.Entry<LanguagePack, Entry>> iterator = ENTRIES.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<LanguagePack, Entry> mapEntry = iterator.next();
            Entry entry = mapEntry.getValue();
            if (entry.recognizer != current) continue;
            if (--entry.references > 0) return;
            entry.references = 0;
            // Keep the most recent pack cached for the next session;
            // a superseded pack is freed as soon as it goes idle.
            if (mapEntry.getKey() != lastPack) {
                iterator.remove();
                current.release();
                Log.i(TAG, "mode=audio provider=LOCAL stage=model_released pack=" + mapEntry.getKey().code);
            }
            return;
        }
    }

    /**
     * Drops the cached recognizer for {@code pack} if it is idle
     * (e.g. after the pack was deleted). A recognizer still in use
     * is left alone and freed on release if superseded.
     */
    static synchronized void evict(LanguagePack pack) {
        Entry entry = ENTRIES.get(pack);
        if (entry == null || entry.references > 0) return;
        ENTRIES.remove(pack);
        if (lastPack == pack) lastPack = null;
        entry.recognizer.release();
        Log.i(TAG, "mode=audio provider=LOCAL stage=model_released pack=" + pack.code);
    }

    static synchronized void evict(@Nullable String packCode) {
        evict(LanguagePack.fromCode(packCode));
    }

    private static void releaseIdleExcept(LanguagePack keep) {
        Iterator<Map.Entry<LanguagePack, Entry>> iterator = ENTRIES.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<LanguagePack, Entry> mapEntry = iterator.next();
            if (mapEntry.getKey() == keep || mapEntry.getValue().references > 0) continue;
            iterator.remove();
            mapEntry.getValue().recognizer.release();
            Log.i(TAG, "mode=audio provider=LOCAL stage=model_released pack=" + mapEntry.getKey().code);
        }
    }

    private static OnlineRecognizer create(LanguagePack pack) throws IOException {
        if (!SherpaModelManager.isInstalled(pack)) throw new IOException("Local speech model is not downloaded: " + pack.code);
        File[] files = SherpaModelManager.modelFiles(pack);
        File encoder = requireFile(files[0]);
        File decoder = requireFile(files[1]);
        File tokens = requireFile(files[3]);
        long startedAtMs = System.currentTimeMillis();
        OnlineModelConfig.Builder modelBuilder = OnlineModelConfig.builder();
        if (pack.paraformer) {
            // Cantonese pack: streaming Paraformer, no joiner file.
            modelBuilder.setParaformer(OnlineParaformerModelConfig.builder()
                    .setEncoder(encoder.getAbsolutePath())
                    .setDecoder(decoder.getAbsolutePath())
                    .build());
        } else {
            modelBuilder.setTransducer(OnlineTransducerModelConfig.builder()
                    .setEncoder(encoder.getAbsolutePath())
                    .setDecoder(decoder.getAbsolutePath())
                    .setJoiner(requireFile(files[2]).getAbsolutePath())
                    .build());
        }
        OnlineModelConfig model = modelBuilder
                .setTokens(tokens.getAbsolutePath())
                .setNumThreads(NUM_THREADS)
                .setDebug(false)
                .build();
        OnlineRecognizerConfig config = OnlineRecognizerConfig.builder()
                .setFeatureConfig(FeatureConfig.builder().setSampleRate(SAMPLE_RATE).setFeatureDim(80).build())
                .setOnlineModelConfig(model)
                .setDecodingMethod("greedy_search")
                .setEnableEndpoint(true)
                .setEndpointConfig(EndpointConfig.builder()
                        .setRule1(EndpointRule.builder().setMustContainNonSilence(false).setMinTrailingSilence(1.2f).setMinUtteranceLength(0f).build())
                        .setRule2(EndpointRule.builder().setMustContainNonSilence(true).setMinTrailingSilence(0.6f).setMinUtteranceLength(0f).build())
                        .setRule3(EndpointRule.builder().setMustContainNonSilence(false).setMinTrailingSilence(0f).setMinUtteranceLength(12f).build())
                        .build())
                .build();
        OnlineRecognizer created = new OnlineRecognizer(config);
        Log.i(TAG, "mode=audio provider=LOCAL stage=model_loaded pack=" + pack.code + " elapsedMs=" + (System.currentTimeMillis() - startedAtMs));
        return created;
    }

    private static File requireFile(File file) throws IOException {
        if (!file.isFile() || file.length() == 0) throw new IOException("Local speech model file is missing: " + file.getName());
        return file;
    }
}
