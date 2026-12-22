package com.fongmi.android.tv.player.audio;

import android.util.Log;

import com.k2fsa.sherpa.onnx.EndpointConfig;
import com.k2fsa.sherpa.onnx.EndpointRule;
import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

import java.io.File;
import java.io.IOException;

/**
 * Reference-counted singleton {@link OnlineRecognizer} for the local
 * streaming zipformer model.
 *
 * <p>Loading the model takes seconds and a few hundred MB of native
 * memory on TV boxes, so sessions share one recognizer (each session
 * still owns its own {@code OnlineStream}) and the native object is
 * released only when the last session lets go. Callers must serialize
 * native calls on the returned recognizer instance
 * ({@code synchronized (recognizer)}) because sherpa-onnx does not
 * document concurrent decode on one recognizer.
 *
 * <p>NOTE: the sherpa-onnx Java API jar is supplied by the build
 * workflow (app/libs) and is not present in this working tree, so the
 * builder/method signatures below follow the official java-api but
 * could not be compile-verified locally.
 */
final class SherpaRecognizerPool {

    private static final String TAG = "SubtitleTranslation";
        private static final int SAMPLE_RATE = 16_000;
    private static final int NUM_THREADS = 2;

    private static OnlineRecognizer recognizer;
    private static int references;

    private SherpaRecognizerPool() {
    }

    /**
     * Returns the shared recognizer, loading the model on first use.
     * Blocks the calling thread for the duration of the load; call
     * from a worker thread only.
     *
     * @throws IOException if the model is not downloaded or a model
     *                     file is missing
     */
    static synchronized OnlineRecognizer acquire() throws IOException {
        if (recognizer == null) recognizer = create();
        references++;
        return recognizer;
    }

    static synchronized void release(OnlineRecognizer current) {
        if (current == null || current != recognizer) return;
        if (--references > 0) return;
        references = 0;
        recognizer = null;
        current.release();
        Log.i(TAG, "mode=audio provider=LOCAL stage=model_released");
    }

    private static OnlineRecognizer create() throws IOException {
        if (!SherpaModelManager.isInstalled()) throw new IOException("Local speech model is not downloaded");
        File dir = SherpaModelManager.modelDir();
        File encoder = requireFile(dir, SherpaModelManager.ENCODER_FILE);
        File decoder = requireFile(dir, SherpaModelManager.DECODER_FILE);
        File joiner = requireFile(dir, SherpaModelManager.JOINER_FILE);
        File tokens = requireFile(dir, SherpaModelManager.TOKENS_FILE);
        long startedAtMs = System.currentTimeMillis();
        OnlineTransducerModelConfig transducer = OnlineTransducerModelConfig.builder()
                .setEncoder(encoder.getAbsolutePath())
                .setDecoder(decoder.getAbsolutePath())
                .setJoiner(joiner.getAbsolutePath())
                .build();
        OnlineModelConfig model = OnlineModelConfig.builder()
                .setTransducer(transducer)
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
                        .setRule1(EndpointRule.builder().setMustContainNonSilence(false).setMinTrailingSilence(2.4f).setMinUtteranceLength(0f).build())
                        .setRule2(EndpointRule.builder().setMustContainNonSilence(true).setMinTrailingSilence(1.2f).setMinUtteranceLength(0f).build())
                        .setRule3(EndpointRule.builder().setMustContainNonSilence(false).setMinTrailingSilence(0f).setMinUtteranceLength(20f).build())
                        .build())
                .build();
        OnlineRecognizer created = new OnlineRecognizer(config);
        Log.i(TAG, "mode=audio provider=LOCAL stage=model_loaded elapsedMs=" + (System.currentTimeMillis() - startedAtMs));
        return created;
    }

    private static File requireFile(File dir, String name) throws IOException {
        File file = new File(dir, name);
        if (!file.isFile() || file.length() == 0) throw new IOException("Local speech model file is missing: " + name);
        return file;
    }
}
