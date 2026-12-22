package androidx.media3.ui.danmaku;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.danmaku.fetcher.Fetcher;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import android.util.Xml;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Compatibility shim: danmaku overlay controller. The NewTV2
 * lib-ui-danmaku AAR contains {@link Danmaku} and {@link DanmakuConfig}
 * but not this controller, so it is reimplemented here against the
 * call sites in PlaybackActivity:
 * <ul>
 *   <li>{@link #bind} attaches a transparent overlay to the
 *   {@link PlayerView} and follows whichever {@link Player} it holds.</li>
 *   <li>{@link #setDataSource} fetches a danmaku file (Bilibili XML or
 *   JSON, including the dandanplay {@code p}-field shape) with the
 *   client from {@link #setOkHttpClient} and spawns items in sync
 *   with the player position, honouring {@code timeOffsetMs}.</li>
 *   <li>{@link #post} spawns a live item immediately (LiveDanmaku),
 *   {@link #sendNow} spawns the user's own comment.</li>
 *   <li>Rendering honours the config's text scale/transparency/bold/
 *   typeface, style mode (none/shadow/stroke/projection), colour mode,
 *   scroll/fixed durations, lane limits, scroll area and the
 *   per-type show switches, as far as their semantics can be derived
 *   from DanmakuSetting. Colourful/gradient modes are approximations;
 *   positioned/subtitle/special item types beyond the four known
 *   {@link Danmaku} types are shown as scrolling items when
 *   {@code showSpecial} is on and dropped otherwise.</li>
 * </ul>
 * All public methods are expected on the main thread, matching the
 * call sites; network callbacks hop back to it.
 */
public final class DanmakuPlayerViewController implements AutoCloseable {

    private static final int MAX_ITEMS = 20_000;
    private static final long TICK_MS = 100;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<Active> actives = new ArrayList<>();
    private final Runnable tick = this::onTick;

    @Nullable private PlayerView playerView;
    @Nullable private OverlayView overlay;
    @Nullable private OkHttpClient okHttpClient;
    @Nullable private Call fetchCall;
    @Nullable private Uri dataSource;
    private DanmakuConfig config = DanmakuConfig.DEFAULT;
    private List<Danmaku> items = List.of();
    private boolean enabled = true;
    private boolean closed;
    private long generation;
    private int nextIndex;
    private long lastPositionMs = -1;

    private final List<Fetcher> fetchers;

    public DanmakuPlayerViewController() {
        this(List.of());
    }

    // 5.9.8: site fetchers (Bilibili/iQIYI/MGTV/QQ/Youku) resolve a
    // video page URL into danmaku segments; plain danmaku file URLs
    // keep the direct fetch path below.
    public DanmakuPlayerViewController(List<Fetcher> fetchers) {
        this.fetchers = fetchers == null ? List.of() : List.copyOf(fetchers);
    }

    public void bind(@Nullable PlayerView view) {
        if (playerView == view) return;
        detachOverlay();
        playerView = view;
        if (view == null || closed) return;
        overlay = new OverlayView(view.getContext());
        overlay.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        view.addView(overlay);
        restartTicker();
    }

    public void setConfig(@Nullable DanmakuConfig config) {
        if (config != null) this.config = config;
        invalidate();
    }

    public void setOkHttpClient(@Nullable OkHttpClient client) {
        okHttpClient = client;
    }

    public void setEnabled(boolean enabled) {
        if (this.enabled == enabled) return;
        this.enabled = enabled;
        if (!enabled) actives.clear();
        else resetSpawnIndex(currentPositionMs());
        invalidate();
    }

    /** Items of the current data source, for the content panel. */
    public List<Danmaku> getItems() {
        return items;
    }

    public void setDataSource(@Nullable Uri uri) {
        if (closed || Objects.equals(dataSource, uri)) return;
        dataSource = uri;
        long token = ++generation;
        cancelFetch();
        items = List.of();
        actives.clear();
        nextIndex = 0;
        lastPositionMs = -1;
        invalidate();
        if (uri == null) return;
        String scheme = uri.getScheme();
        if (("http".equals(scheme) || "https".equals(scheme)) && !fetchers.isEmpty()) {
            fetchViaFetchers(uri, token);
        } else if ("http".equals(scheme) || "https".equals(scheme)) {
            fetchHttp(uri, token);
        } else {
            fetchLocal(uri, token);
        }
    }

    /** Spawns a live danmaku item immediately. */
    public void post(Danmaku item) {
        if (closed || !enabled || item == null || item.text == null || item.text.isEmpty()) return;
        spawn(item, System.currentTimeMillis());
        invalidate();
    }

    /** Spawns the user's own comment as a scrolling item. */
    public void sendNow(String text) {
        if (text == null || text.isEmpty()) return;
        post(new Danmaku(text, Math.max(0, currentPositionMs()), Danmaku.TYPE_SCROLL,
                Color.WHITE, 0, null));
    }

    @Override
    public void close() {
        closed = true;
        generation++;
        cancelFetch();
        handler.removeCallbacks(tick);
        actives.clear();
        detachOverlay();
        playerView = null;
    }

    // ---- data loading ----

    private void fetchViaFetchers(Uri uri, long token) {
        OkHttpClient client = okHttpClient;
        if (client == null) return;
        PlayerView view = playerView;
        Player player = view == null ? null : view.getPlayer();
        long durationMs = player == null ? 0 : player.getDuration();
        new Thread(() -> {
            for (Fetcher fetcher : fetchers) {
                try {
                    Fetcher.Session session = fetcher.prepare(uri, client, durationMs);
                    List<Danmaku> all = new ArrayList<>();
                    for (int i = 1; i <= session.segmentCount(); i++) {
                        if (closed || token != generation) return;
                        all.addAll(session.fetchSegment(i));
                        if (all.size() > MAX_ITEMS) break;
                    }
                    handler.post(() -> onLoadedItems(token, all));
                    return;
                } catch (IOException | RuntimeException ignored) {
                    // Not this fetcher's site; try the next one.
                }
            }
            // No fetcher matched: treat as a plain danmaku file URL.
            handler.post(() -> {
                if (!closed && token == generation) fetchHttp(uri, token);
            });
        }, "DanmakuFetcher").start();
    }

    private void onLoadedItems(long token, List<Danmaku> loaded) {
        if (closed || token != generation) return;
        List<Danmaku> sorted = new ArrayList<>(loaded);
        sorted.sort(Comparator.comparingLong(item -> item.timeMs));
        if (sorted.size() > MAX_ITEMS) sorted = new ArrayList<>(sorted.subList(0, MAX_ITEMS));
        items = List.copyOf(sorted);
        resetSpawnIndex(currentPositionMs());
    }

    private void fetchHttp(Uri uri, long token) {
        OkHttpClient client = okHttpClient;
        if (client == null) return;
        Call call = client.newCall(new Request.Builder().url(uri.toString()).build());
        fetchCall = call;
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                // No danmaku is a normal outcome; stay silent like the
                // private controller did (no error surface in the UI).
            }

            @Override
            public void onResponse(Call call, Response response) {
                try (response) {
                    ResponseBody body = response.body();
                    if (!response.isSuccessful() || body == null) return;
                    byte[] data = body.bytes();
                    handler.post(() -> onLoaded(token, data));
                } catch (IOException ignored) {
                }
            }
        });
    }

    private void fetchLocal(Uri uri, long token) {
        PlayerView view = playerView;
        if (view == null) return;
        Context context = view.getContext();
        new Thread(() -> {
            try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                if (input == null) return;
                java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
                byte[] data = output.toByteArray();
                handler.post(() -> onLoaded(token, data));
            } catch (IOException | RuntimeException ignored) {
            }
        }, "DanmakuLoader").start();
    }

    private void onLoaded(long token, byte[] data) {
        if (closed || token != generation) return;
        List<Danmaku> parsed = parse(data);
        parsed.sort(Comparator.comparingLong(item -> item.timeMs));
        if (parsed.size() > MAX_ITEMS) parsed = new ArrayList<>(parsed.subList(0, MAX_ITEMS));
        items = List.copyOf(parsed);
        resetSpawnIndex(currentPositionMs());
    }

    private void cancelFetch() {
        if (fetchCall != null) {
            fetchCall.cancel();
            fetchCall = null;
        }
    }

    static List<Danmaku> parse(byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8).trim();
        if (text.startsWith("<")) return parseXml(data);
        if (text.startsWith("[") || text.startsWith("{")) return parseJson(text);
        return new ArrayList<>();
    }

    /** Bilibili shape: {@code <d p="time,type,size,color,...">text</d>}. */
    private static List<Danmaku> parseXml(byte[] data) {
        List<Danmaku> result = new ArrayList<>();
        try {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(new ByteArrayInputStream(data), null);
            int event;
            while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
                if (event != XmlPullParser.START_TAG || !"d".equals(parser.getName())) continue;
                String p = parser.getAttributeValue(null, "p");
                String body = parser.nextText();
                if (p == null || body == null || body.isEmpty()) continue;
                String[] parts = p.split(",");
                if (parts.length < 4) continue;
                try {
                    long timeMs = Math.round(Double.parseDouble(parts[0]) * 1000);
                    int type = Integer.parseInt(parts[1].trim());
                    float size = Float.parseFloat(parts[2].trim());
                    int color = 0xff000000 | (Integer.parseInt(parts[3].trim()) & 0xffffff);
                    result.add(new Danmaku(body, timeMs, type, color, size, null));
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (Exception ignored) {
            // Malformed file: return whatever parsed so far.
        }
        return result;
    }

    /**
     * JSON shapes: a bare array, or {@code {"comments": [...]}}; each
     * entry either carries explicit fields or a dandanplay
     * {@code p="time,type,color,..."} plus {@code m}/{@code text}.
     */
    private static List<Danmaku> parseJson(String text) {
        List<Danmaku> result = new ArrayList<>();
        try {
            JSONArray array = text.startsWith("[")
                    ? new JSONArray(text)
                    : new JSONObject(text).optJSONArray("comments");
            if (array == null) return result;
            for (int i = 0; i < array.length(); i++) {
                JSONObject entry = array.optJSONObject(i);
                if (entry == null) continue;
                String body = entry.optString("text", entry.optString("m", ""));
                if (body.isEmpty()) continue;
                long timeMs;
                int type = Danmaku.TYPE_SCROLL;
                int color = Color.WHITE;
                float size = 0;
                String p = entry.optString("p", "");
                if (!p.isEmpty()) {
                    String[] parts = p.split(",");
                    if (parts.length < 3) continue;
                    timeMs = Math.round(Double.parseDouble(parts[0]) * 1000);
                    type = Integer.parseInt(parts[1].trim());
                    color = 0xff000000 | (Integer.parseInt(parts[2].trim()) & 0xffffff);
                } else {
                    double time = entry.optDouble("time", entry.optDouble("timeMs", 0) / 1000.0);
                    timeMs = Math.round(time * 1000);
                    type = entry.optInt("type", Danmaku.TYPE_SCROLL);
                    color = 0xff000000 | (entry.optInt("color", 0xffffff) & 0xffffff);
                    size = (float) entry.optDouble("size", 0);
                }
                result.add(new Danmaku(body, timeMs, type, color, size, null));
            }
        } catch (Exception ignored) {
            // Malformed file: return whatever parsed so far.
        }
        return result;
    }

    // ---- playback sync ----

    private void restartTicker() {
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, TICK_MS);
    }

    private long currentPositionMs() {
        PlayerView view = playerView;
        Player player = view == null ? null : view.getPlayer();
        return player == null ? -1 : player.getCurrentPosition();
    }

    private boolean isPlaying() {
        PlayerView view = playerView;
        Player player = view == null ? null : view.getPlayer();
        return player != null && player.isPlaying();
    }

    private void onTick() {
        if (closed) return;
        handler.postDelayed(tick, TICK_MS);
        if (!enabled || overlay == null) return;
        long positionMs = currentPositionMs();
        if (positionMs < 0) return;
        if (lastPositionMs >= 0 && (positionMs < lastPositionMs - 1000
                || positionMs > lastPositionMs + 5000)) {
            // Seek: drop on-screen items and respawn from the new spot.
            actives.clear();
            resetSpawnIndex(positionMs);
        }
        lastPositionMs = positionMs;
        if (isPlaying()) spawnDue(positionMs);
        pruneFinished();
        if (!actives.isEmpty()) invalidate();
    }

    private void resetSpawnIndex(long positionMs) {
        long target = positionMs - config.timeOffsetMs;
        int index = 0;
        while (index < items.size() && items.get(index).timeMs < target) index++;
        nextIndex = index;
        lastPositionMs = positionMs;
    }

    private void spawnDue(long positionMs) {
        long now = System.currentTimeMillis();
        while (nextIndex < items.size()
                && items.get(nextIndex).timeMs + config.timeOffsetMs <= positionMs) {
            spawn(items.get(nextIndex), now);
            nextIndex++;
        }
    }

    private void pruneFinished() {
        long now = System.currentTimeMillis();
        actives.removeIf(active -> now - active.startWallMs >= active.durationMs);
    }

    private boolean isTypeShown(int type) {
        if (type == Danmaku.TYPE_SCROLL) return config.showScroll;
        if (type == Danmaku.TYPE_TOP) return config.showTop;
        if (type == Danmaku.TYPE_BOTTOM) return config.showBottom;
        if (type == Danmaku.TYPE_REVERSE) return config.showReverse;
        return config.showSpecial;
    }

    private void spawn(Danmaku item, long now) {
        if (!isTypeShown(item.type)) return;
        if (config.maxOnScreen > 0 && actives.size() >= config.maxOnScreen) return;
        boolean fixed = item.type == Danmaku.TYPE_TOP || item.type == Danmaku.TYPE_BOTTOM;
        long duration = fixed ? config.fixedDurationMs : config.durationMs;
        if (duration <= 0) duration = fixed ? 4000 : 8000;
        int lane = pickLane(item.type, now, duration);
        if (lane < 0) return;
        actives.add(new Active(item, lane, now, duration));
    }

    private int laneLimit(int type) {
        if (type == Danmaku.TYPE_TOP) return config.maxTopLines;
        if (type == Danmaku.TYPE_BOTTOM) return config.maxBottomLines;
        return config.maxScrollLines;
    }

    /** First lane whose last item has cleared the entry edge. */
    private int pickLane(int type, long now, long duration) {
        int limit = laneLimit(type);
        if (limit <= 0) limit = 12;
        boolean fixed = type == Danmaku.TYPE_TOP || type == Danmaku.TYPE_BOTTOM;
        for (int lane = 0; lane < limit; lane++) {
            boolean free = true;
            for (Active active : actives) {
                if (active.lane != lane || !sameLaneGroup(active.item.type, type)) continue;
                long elapsed = now - active.startWallMs;
                if (fixed) {
                    if (elapsed < active.durationMs) free = false;
                } else if (elapsed < active.durationMs * 0.25) {
                    // Scrolling: wait until the previous item is well in.
                    free = false;
                }
                if (!free) break;
            }
            if (free) return lane;
        }
        return -1;
    }

    private static boolean sameLaneGroup(int a, int b) {
        boolean aFixed = a == Danmaku.TYPE_TOP || a == Danmaku.TYPE_BOTTOM;
        boolean bFixed = b == Danmaku.TYPE_TOP || b == Danmaku.TYPE_BOTTOM;
        if (aFixed || bFixed) return a == b;
        return true;
    }

    private void detachOverlay() {
        if (overlay != null && overlay.getParent() instanceof FrameLayout parent) {
            parent.removeView(overlay);
        }
        overlay = null;
    }

    private void invalidate() {
        if (overlay != null) overlay.invalidate();
    }

    private static final class Active {
        final Danmaku item;
        final int lane;
        final long startWallMs;
        final long durationMs;

        Active(Danmaku item, int lane, long startWallMs, long durationMs) {
            this.item = item;
            this.lane = lane;
            this.startWallMs = startWallMs;
            this.durationMs = durationMs;
        }
    }

    private final class OverlayView extends View {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        OverlayView(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!enabled || actives.isEmpty() || getWidth() == 0 || getHeight() == 0) return;
            long now = System.currentTimeMillis();
            float baseSize = getHeight() * 0.045f * Math.max(0.1f, config.textScale);
            float lineHeight = baseSize * (1f + Math.max(0f, config.lineSpacing));
            int alpha = Math.round(255 * (1f - clamp01(config.transparency)));
            for (Active active : actives) {
                drawItem(canvas, active, now, baseSize, lineHeight, alpha);
            }
        }

        private void drawItem(Canvas canvas, Active active, long now,
                              float baseSize, float lineHeight, int alpha) {
            Danmaku item = active.item;
            float progress = (float) (now - active.startWallMs) / active.durationMs;
            if (progress < 0 || progress > 1) return;
            // Degraded: Danmaku's constructor accepts a per-item size
            // but the AAR exposes no size field/getter, so every item
            // renders at the config base size (per-item size ignored).
            float textSize = baseSize;
            paint.setTextSize(textSize);
            paint.setTypeface(typeface());
            paint.setFakeBoldText(config.textBold);
            paint.setShader(null);
            paint.clearShadowLayer();
            float textWidth = paint.measureText(item.text);
            float x;
            float y;
            if (item.type == Danmaku.TYPE_TOP) {
                x = (getWidth() - textWidth) / 2f;
                y = textSize + active.lane * lineHeight;
            } else if (item.type == Danmaku.TYPE_BOTTOM) {
                x = (getWidth() - textWidth) / 2f;
                y = getHeight() - active.lane * lineHeight - baseSize * 0.3f;
            } else {
                float areaHeight = getHeight() * clamp01(
                        config.scrollAreaRatio > 0 ? config.scrollAreaRatio : 1f);
                float laneY = textSize + active.lane * lineHeight;
                if (laneY > areaHeight) return;
                y = laneY;
                float travel = getWidth() + textWidth;
                x = item.type == Danmaku.TYPE_REVERSE
                        ? -textWidth + travel * progress
                        : getWidth() - travel * progress;
            }
            int color = resolveColor(item);
            drawStyled(canvas, item, x, y, textSize, color, alpha);
        }

        private void drawStyled(Canvas canvas, Danmaku item, float x, float y,
                                float textSize, int color, int alpha) {
            if (config.styleMode == DanmakuConfig.STYLE_PROJECTION) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.BLACK);
                paint.setAlpha(Math.round(alpha * (1f - clamp01(config.projectionTransparency))));
                float offsetX = textSize * config.projectionOffsetXMultiplier;
                float offsetY = textSize * config.projectionOffsetYMultiplier;
                canvas.drawText(item.text, x + offsetX, y + offsetY, paint);
            } else if (config.styleMode == DanmakuConfig.STYLE_STROKE) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1f, textSize * config.strokeWidthMultiplier));
                paint.setColor(Color.BLACK);
                paint.setAlpha(alpha);
                canvas.drawText(item.text, x, y, paint);
            } else if (config.styleMode == DanmakuConfig.STYLE_SHADOW) {
                paint.setShadowLayer(textSize * 0.12f, textSize * 0.05f, textSize * 0.05f,
                        Color.argb(Math.round(255 * (1f - clamp01(config.shadowTransparency))), 0, 0, 0));
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            paint.setAlpha(alpha);
            if (config.colorMode == DanmakuConfig.COLOR_MODE_GRADIENT) {
                // Degraded: Danmaku's constructor accepts gradient
                // colours but the AAR exposes no colors field/getter,
                // so gradient mode always fades item colour -> white.
                int[] colors = new int[]{color, Color.WHITE};
                float width = Math.max(1f, paint.measureText(item.text));
                paint.setShader(new LinearGradient(x, y, x + width, y, colors, null,
                        Shader.TileMode.CLAMP));
            }
            canvas.drawText(item.text, x, y, paint);
            paint.setShader(null);
            paint.clearShadowLayer();
        }

        private int resolveColor(Danmaku item) {
            if (config.colorMode == DanmakuConfig.COLOR_MODE_COLORFUL) {
                float hue = Math.abs(item.text.hashCode() % 360);
                return Color.HSVToColor(new float[]{hue, 0.65f, 1f});
            }
            return item.color;
        }

        private Typeface typeface() {
            Typeface configured = config.typeface;
            if (configured != null) return configured;
            return config.textBold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT;
        }

        private float clamp01(float value) {
            return Math.max(0f, Math.min(1f, value));
        }
    }
}
