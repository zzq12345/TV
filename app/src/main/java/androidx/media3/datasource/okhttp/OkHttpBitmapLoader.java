package androidx.media3.datasource.okhttp;

import android.graphics.Bitmap;

import androidx.media3.common.util.BitmapLoader;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;

import java.io.IOException;
import java.io.InputStream;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Compatibility shim (added for the 5.9.8 port): loads artwork
 * through a caller-built OkHttp {@link Call} (so per-item headers
 * apply) and decodes it with a delegate {@link BitmapLoader}, new
 * in upstream 5.9.8. Public media3 1.11.2 has no such type.
 *
 * <p>Real implementation: the call runs asynchronously, the body
 * is read with a hard byte cap, and the bytes are handed to the
 * delegate decoder. Cancelling the returned future cancels the
 * call.
 */
public final class OkHttpBitmapLoader {

    private final BitmapLoader decoder;
    private final long maxBytes;

    public OkHttpBitmapLoader(BitmapLoader decoder, long maxBytes) {
        this.decoder = decoder;
        this.maxBytes = maxBytes;
    }

    /** Loads and decodes the bitmap fetched by {@code call}. */
    public ListenableFuture<Bitmap> loadBitmap(Call call) {
        SettableFuture<Bitmap> future = SettableFuture.create();
        future.addListener(() -> {
            if (future.isCancelled()) call.cancel();
        }, MoreExecutors.directExecutor());
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException error) {
                future.setException(error);
            }

            @Override
            public void onResponse(Call call, Response response) {
                try (response) {
                    if (!response.isSuccessful()) {
                        future.setException(new IOException("Artwork HTTP " + response.code()));
                        return;
                    }
                    ResponseBody body = response.body();
                    if (body == null) {
                        future.setException(new IOException("Artwork response has no body"));
                        return;
                    }
                    byte[] data = readCapped(body);
                    relay(decoder.decodeBitmap(data), future);
                } catch (Exception error) {
                    future.setException(error);
                }
            }
        });
        return future;
    }

    private byte[] readCapped(ResponseBody body) throws IOException {
        if (body.contentLength() > maxBytes) {
            throw new IOException("Artwork exceeds " + maxBytes + " bytes");
        }
        try (InputStream input = body.byteStream()) {
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
                if (output.size() > maxBytes) {
                    throw new IOException("Artwork exceeds " + maxBytes + " bytes");
                }
            }
            return output.toByteArray();
        }
    }

    private static void relay(ListenableFuture<Bitmap> source, SettableFuture<Bitmap> target) {
        source.addListener(() -> {
            try {
                target.set(Futures.getDone(source));
            } catch (Exception error) {
                target.setException(error.getCause() == null ? error : error.getCause());
            }
        }, MoreExecutors.directExecutor());
    }
}
