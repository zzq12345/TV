package com.fongmi.android.tv.utils;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.bumptech.glide.Glide;
import com.bumptech.glide.GlideBuilder;
import com.bumptech.glide.Registry;
import com.bumptech.glide.annotation.GlideModule;
import com.bumptech.glide.integration.okhttp3.OkHttpUrlLoader;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.module.AppGlideModule;
import com.github.catvod.net.OkHttp;

import java.io.InputStream;
import java.util.concurrent.TimeUnit;

@GlideModule
public class OkGlideModule extends AppGlideModule {

    @Override
    public void applyOptions(@NonNull Context context, @NonNull GlideBuilder builder) {
        builder.setLogLevel(Log.ERROR);
    }

    @Override
    public void registerComponents(@NonNull Context context, @NonNull Glide glide, Registry registry) {
        // Derived client (shared pool/interceptors) with
        // image-appropriate timeouts: a dead poster host used to hold
        // one of Glide's few source threads for the shared client's
        // 30s connect + 30s read, stalling the whole poster grid
        // behind it. 10s/15s still covers slow image CDNs.
        // Own dispatcher, capped: Glide loads are async calls, and
        // on the shared dispatcher a poster/logo burst could fill
        // the 64 slots (5 per host) and queue the async danmaku /
        // subtitle lookups that share that client behind images.
        okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
        dispatcher.setMaxRequests(24);
        dispatcher.setMaxRequestsPerHost(6);
        registry.replace(GlideUrl.class, InputStream.class, new OkHttpUrlLoader.Factory(
                OkHttp.client().newBuilder()
                        .dispatcher(dispatcher)
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(15, TimeUnit.SECONDS)
                        .build()));
    }
}