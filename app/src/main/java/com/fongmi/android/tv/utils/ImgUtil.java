package com.fongmi.android.tv.utils;

import static android.widget.ImageView.ScaleType.CENTER_CROP;
import static android.widget.ImageView.ScaleType.FIT_CENTER;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.Base64;
import android.view.View;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.LazyHeaders;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.target.Target;
import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.impl.CustomTarget;
import com.fongmi.android.tv.server.Server;
import com.github.catvod.utils.Crypto;
import com.github.catvod.utils.Json;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.net.HttpHeaders;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import jahirfiquitiva.libs.textdrawable.TextDrawable;

public class ImgUtil {

    private static final int MAX_CACHE_SIZE = 16 * 1024 * 1024;
    private static final int MAX_DATA_URI_LENGTH = 8 * 1024 * 1024;
    private static final Pattern IMAGE_MIME = Pattern.compile("image/[a-z0-9.+-]+");
    // Failed image URLs are remembered only briefly: a transient
    // failure (host hiccup, network switch) used to blacklist the
    // poster/logo for the whole process lifetime, so it never
    // retried even after the network recovered.
    private static final long FAILED_TTL_MS = 5 * 60 * 1000;
    private static final Map<String, Long> failed = new ConcurrentHashMap<>();
    private static final Cache<String, Image> CACHE = CacheBuilder.newBuilder().maximumWeight(MAX_CACHE_SIZE).weigher((String key, Image value) -> value.data().length).build();

    public static void logo(ImageView view) {
        try {
            Glide.with(view).load(UrlUtil.convert(VodConfig.get().getConfig().getLogo())).circleCrop().override(Target.SIZE_ORIGINAL, Target.SIZE_ORIGINAL).error(R.drawable.ic_logo).into(view);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public static void load(String url, CustomTarget<Bitmap> target) {
        try {
            Glide.with(App.get()).asBitmap().load(getUrl(url)).override(ResUtil.dp2px(96), ResUtil.dp2px(96)).error(R.drawable.artwork).into(target);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public static void load(Context context, String url, CustomTarget<Drawable> target) {
        try {
            Glide.with(context).load(getUrl(url)).override(ResUtil.getScreenWidth(), ResUtil.getScreenHeight()).error(R.drawable.artwork).into(target);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public static void load(String text, String url, ImageView view) {
        load(text, url, view, true);
    }

    public static void load(String text, String url, ImageView view, boolean vod) {
        if (view == null) return;
        view.setScaleType(vod ? CENTER_CROP : FIT_CENTER);
        // Glide.with(view) throws IllegalArgumentException once
        // the hosting activity is destroyed, and channel rows
        // can still bind/recycle during teardown (or right
        // after an import replaces the list). The empty/failed
        // branches used to call it unguarded, unlike loadImage.
        try {
            if (!vod && TextUtils.isEmpty(url)) {
                Glide.with(view).clear(view);
                view.setImageDrawable(null);
                view.setVisibility(View.GONE);
                return;
            }
            if (!vod) view.setVisibility(View.VISIBLE);
            if (TextUtils.isEmpty(url) || isFailed(url)) {
                Glide.with(view).clear(view);
                view.setImageDrawable(getTextDrawable(text, vod));
                return;
            }
        } catch (Throwable e) {
            e.printStackTrace();
            if (!vod && TextUtils.isEmpty(url)) view.setVisibility(View.GONE);
            else view.setImageDrawable(getTextDrawable(text, vod));
            return;
        }
        loadImage(text, url, view, vod);
    }

    private static boolean isFailed(String url) {
        Long at = failed.get(url);
        if (at == null) return false;
        if (System.currentTimeMillis() - at < FAILED_TTL_MS) return true;
        failed.remove(url, at);
        return false;
    }

    private static void loadImage(String text, String url, ImageView view, boolean vod) {
        try {
            // Channel logos (vod=false) load in bursts when the
            // channel panel opens, right as a zap is starting;
            // keep them behind poster/normal work in Glide's queue
            // so they do not compete with first picture.
            RequestBuilder<Drawable> builder = Glide.with(view).load(getUrl(url)).priority(vod ? com.bumptech.glide.Priority.NORMAL : com.bumptech.glide.Priority.LOW).listener(getListener(text, url, view, vod));
            if (vod) builder.centerCrop().into(view);
            // Channel logos render at most 48dp wide (panel 40dp,
            // info bar 48dp) but had no decode bound: a large
            // source logo was decoded near full size for every
            // visible row when the panel opened mid-zap. Cap the
            // decode well above the display size.
            else builder.fitCenter().override(ResUtil.dp2px(64), ResUtil.dp2px(64)).into(view);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public static Object getUrl(String url) {
        if (TextUtils.isEmpty(url)) return null;
        url = UrlUtil.convert(url);
        if (TextUtils.isEmpty(url)) return null;
        if (url.startsWith("data:")) return url;
        // Logo URLs come from imported playlists and are not
        // trustworthy: a trailing "@Headers=" (or "@Cookie="
        // etc.) made split(...)[1] throw
        // ArrayIndexOutOfBoundsException, and a null URL NPE'd
        // on startsWith. Ignore empty/malformed params instead.
        LazyHeaders.Builder builder = new LazyHeaders.Builder();
        String headers = paramValue(url, "@Headers=");
        String cookie = paramValue(url, "@Cookie=");
        String referer = paramValue(url, "@Referer=");
        String userAgent = paramValue(url, "@User-Agent=");
        if (headers != null) addHeader(builder, headers);
        if (cookie != null) builder.addHeader(HttpHeaders.COOKIE, cookie);
        if (referer != null) builder.addHeader(HttpHeaders.REFERER, referer);
        if (userAgent != null) builder.addHeader(HttpHeaders.USER_AGENT, userAgent);
        if (headers != null || cookie != null || referer != null || userAgent != null) url = url.split("@")[0];
        return TextUtils.isEmpty(url) ? null : new GlideUrl(url, builder.build());
    }

    private static String paramValue(String url, String marker) {
        int start = url.indexOf(marker);
        if (start < 0) return null;
        String value = url.substring(start + marker.length()).split("@")[0];
        return value.isEmpty() ? null : value;
    }

    public static String cache(String url) {
        if (!isData(url)) return url;
        if (url.length() > MAX_DATA_URI_LENGTH) return "";
        String key = Crypto.md5(url);
        if (TextUtils.isEmpty(key)) return "";
        if (CACHE.asMap().computeIfAbsent(key, ignored -> decode(url)) == null) return "";
        String address = Server.get().getAddress("/image/" + key);
        failed.remove(address);
        return address;
    }

    private static boolean isData(String url) {
        return !TextUtils.isEmpty(url) && url.regionMatches(true, 0, "data:", 0, 5);
    }

    private static Image decode(String url) {
        try {
            int comma = url.indexOf(',');
            if (comma == -1) return null;
            String metadata = url.substring(5, comma).toLowerCase(Locale.ROOT);
            String mime = metadata.split(";", 2)[0];
            if (!IMAGE_MIME.matcher(mime).matches() || !metadata.endsWith(";base64")) return null;
            byte[] data = Base64.decode(url.substring(comma + 1), Base64.DEFAULT);
            return data.length == 0 ? null : new Image(mime, data);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static Image getImage(String key) {
        return CACHE.getIfPresent(key);
    }

    public record Image(String mime, byte[] data) {
    }

    private static void addHeader(LazyHeaders.Builder builder, String header) {
        Map<String, String> map = Json.toMap(Json.parse(header));
        if (map == null) return;
        for (Map.Entry<String, String> entry : map.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            builder.addHeader(UrlUtil.fixHeader(entry.getKey()), entry.getValue());
        }
    }

    private static Drawable getTextDrawable(String text, boolean vod) {
        TextDrawable.Builder builder = new TextDrawable.Builder();
        text = TextUtils.isEmpty(text) ? "！" : text.substring(0, 1);
        if (vod) builder.buildRect(text, ColorGenerator.get400(text));
        return builder.buildRoundRect(text, ColorGenerator.get400(text), ResUtil.dp2px(4));
    }

    private static RequestListener<Drawable> getListener(String text, String url, ImageView view, boolean vod) {
        return new RequestListener<>() {
            @Override
            public boolean onLoadFailed(@Nullable GlideException e, Object model, @NonNull Target<Drawable> target, boolean isFirstResource) {
                try {
                    view.setImageDrawable(getTextDrawable(text, vod));
                } catch (Throwable ignored) {
                }
                if (failed.size() > 512) failed.clear();
                if (url != null) failed.put(url, System.currentTimeMillis());
                return true;
            }

            @Override
            public boolean onResourceReady(Drawable resource, Object model, Target<Drawable> target, DataSource dataSource, boolean isFirstResource) {
                return false;
            }
        };
    }
}
