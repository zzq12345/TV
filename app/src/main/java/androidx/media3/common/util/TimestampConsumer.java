package androidx.media3.common.util;

/**
 * Compatibility shim (added for the 5.9.8 port): consumer of a
 * microsecond timestamp, new in upstream 5.9.8. Public media3
 * 1.11.2 has no such type; used as the TimedPcmBuffer input
 * listener (oldest queued chunk end time) by realtime audio
 * translation.
 */
@FunctionalInterface
public interface TimestampConsumer {

    void accept(long timestampUs);
}
