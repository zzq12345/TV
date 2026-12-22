package androidx.media3.exoplayer.analytics;

import androidx.media3.exoplayer.audio.AudioSink;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Compatibility shim (added for the 5.9.8 port): tracks live
 * decoder / audio-output instances for playback logging and
 * notifies when the audio output set changes, new in upstream
 * 5.9.8. Public media3 1.11.2 has no such type.
 *
 * <p>Real implementation on the public {@link AnalyticsListener}
 * events: decoder initialized/released and audio-track
 * initialized/released maintain reference counts by decoder name
 * and by audio-track configuration (compared by field values, as
 * the public {@link AudioSink.AudioTrackConfig} has no equals).
 * {@code onAudioOutputChanged} runs whenever an audio output is
 * added or removed, which is how the engine reapplies audio
 * effects and refreshes PCM-capture availability.
 */
public final class ActivePlaybackResources implements AnalyticsListener {

    private final Runnable onAudioOutputChanged;
    private final Map<String, Integer> audioDecoders = new LinkedHashMap<>();
    private final Map<String, Integer> videoDecoders = new LinkedHashMap<>();
    private final Map<AudioSink.AudioTrackConfig, Integer> audioOutputs = new LinkedHashMap<>();

    public ActivePlaybackResources(Runnable onAudioOutputChanged) {
        this.onAudioOutputChanged = onAudioOutputChanged;
    }

    /** Live audio decoder instance counts by decoder name. */
    public synchronized Map<String, Integer> getAudioDecoders() {
        return new LinkedHashMap<>(audioDecoders);
    }

    /** Live video decoder instance counts by decoder name. */
    public synchronized Map<String, Integer> getVideoDecoders() {
        return new LinkedHashMap<>(videoDecoders);
    }

    /** Live audio output instance counts by track configuration. */
    public synchronized Map<AudioSink.AudioTrackConfig, Integer> getAudioOutputs() {
        return new LinkedHashMap<>(audioOutputs);
    }

    /** Drops all tracked resources (engine release). */
    public synchronized void clear() {
        audioDecoders.clear();
        videoDecoders.clear();
        audioOutputs.clear();
    }

    @Override
    public void onAudioDecoderInitialized(EventTime eventTime, String decoderName,
                                          long initializedTimestampMs,
                                          long initializationDurationMs) {
        synchronized (this) {
            increment(audioDecoders, decoderName);
        }
    }

    @Override
    public void onAudioDecoderReleased(EventTime eventTime, String decoderName) {
        synchronized (this) {
            decrement(audioDecoders, decoderName);
        }
    }

    @Override
    public void onVideoDecoderInitialized(EventTime eventTime, String decoderName,
                                          long initializedTimestampMs,
                                          long initializationDurationMs) {
        synchronized (this) {
            increment(videoDecoders, decoderName);
        }
    }

    @Override
    public void onVideoDecoderReleased(EventTime eventTime, String decoderName) {
        synchronized (this) {
            decrement(videoDecoders, decoderName);
        }
    }

    @Override
    public void onAudioTrackInitialized(EventTime eventTime,
                                        AudioSink.AudioTrackConfig audioTrackConfig) {
        synchronized (this) {
            AudioSink.AudioTrackConfig key = findKey(audioTrackConfig);
            audioOutputs.put(key, audioOutputs.getOrDefault(key, 0) + 1);
        }
        onAudioOutputChanged.run();
    }

    @Override
    public void onAudioTrackReleased(EventTime eventTime,
                                     AudioSink.AudioTrackConfig audioTrackConfig) {
        synchronized (this) {
            AudioSink.AudioTrackConfig key = findKey(audioTrackConfig);
            int count = audioOutputs.getOrDefault(key, 0) - 1;
            if (count <= 0) audioOutputs.remove(key);
            else audioOutputs.put(key, count);
        }
        onAudioOutputChanged.run();
    }

    private AudioSink.AudioTrackConfig findKey(AudioSink.AudioTrackConfig config) {
        for (AudioSink.AudioTrackConfig existing : audioOutputs.keySet()) {
            if (existing.encoding == config.encoding
                    && existing.sampleRate == config.sampleRate
                    && existing.channelConfig == config.channelConfig
                    && existing.tunneling == config.tunneling
                    && existing.offload == config.offload
                    && existing.bufferSize == config.bufferSize) {
                return existing;
            }
        }
        return config;
    }

    private static void increment(Map<String, Integer> counts, String name) {
        counts.put(name, counts.getOrDefault(name, 0) + 1);
    }

    private static void decrement(Map<String, Integer> counts, String name) {
        int count = counts.getOrDefault(name, 0) - 1;
        if (count <= 0) counts.remove(name);
        else counts.put(name, count);
    }
}
