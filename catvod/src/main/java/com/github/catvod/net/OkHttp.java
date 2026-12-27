package com.github.catvod.net;

import android.annotation.SuppressLint;

import androidx.collection.ArrayMap;

import com.github.catvod.net.interceptor.AuthInterceptor;
import com.github.catvod.net.interceptor.RequestInterceptor;
import com.github.catvod.net.interceptor.ResponseInterceptor;
import com.github.catvod.utils.Auth;
import com.google.common.net.HttpHeaders;

import java.net.Proxy;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.Dns;
import okhttp3.FormBody;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public class OkHttp {

    private static final long TIMEOUT = TimeUnit.SECONDS.toMillis(30);

    private final ResponseInterceptor responseInterceptor = new ResponseInterceptor();
    private final RequestInterceptor requestInterceptor = new RequestInterceptor();
    private final AuthInterceptor authInterceptor = new AuthInterceptor();
    private final OkDns dns = new OkDns();
    private OkAuthenticator authenticator;
    private OkProxySelector selector;
    private OkHttpClient client;
    private OkHttpClient player;
    // Final scheme/host:port the player client last landed on
    // after redirects (the real CDN edge, not the playlist's raw
    // host). Neighbour-channel warm-up uses it so the pooled
    // connection warm hits the server the next zap will actually
    // connect to.
    private static volatile String lastPlayerScheme;
    private static volatile String lastPlayerHost;
    private static volatile int lastPlayerPort;
    // Marker header on warm-up requests: they must not overwrite
    // the last-landed CDN host above with a neighbour's raw host.
    private static final String WARM_HEADER = "X-FongMi-Warm";

    public static OkHttp get() {
        return Loader.INSTANCE;
    }

    public static OkDns dns() {
        return get().dns;
    }

    public static ResponseInterceptor responseInterceptor() {
        return get().responseInterceptor;
    }

    public static RequestInterceptor requestInterceptor() {
        return get().requestInterceptor;
    }

    public static AuthInterceptor authInterceptor() {
        return get().authInterceptor;
    }

    public static synchronized OkAuthenticator authenticator() {
        if (get().authenticator != null) return get().authenticator;
        return get().authenticator = new OkAuthenticator(selector());
    }

    public static synchronized OkProxySelector selector() {
        if (get().selector != null) return get().selector;
        return get().selector = new OkProxySelector();
    }

    public static synchronized OkHttpClient client() {
        if (get().client != null) return get().client;
        return get().client = getBuilder().build();
    }

    public static synchronized OkHttpClient player() {
        if (get().player != null) return get().player;
        // Playback-only client: the shared 30s connect/read timeouts
        // mean a dead or stalled segment host spins for the full
        // startup timeout (15s) before anything can retry, and a
        // mid-stream stall waits 30s before the load-error policy
        // even sees a failure. 8s to connect and 20s of read
        // inactivity are still generous for segment/manifest loads
        // (read timeout is per-read inactivity, not total transfer),
        // and failures then reach the retry policy sooner. API /
        // spider traffic keeps the shared 30s client.
        //
        // No blanket callTimeout: a progressive TS/FLV live stream
        // is one long call and a total cap would cut a healthy
        // picture. Only HLS manifests (.m3u8/.m3u) get the short
        // startup timeouts -- connect 6s / read 12s / call 12s: a
        // dribbling manifest never trips the read inactivity
        // timeout and otherwise hangs the tune. Scoped to the
        // manifest request only, because this client also carries
        // DASH/DRM/VOD traffic whose segments cannot be told apart
        // from live ones by path; the MPD/DRM path must not change,
        // so its connect/read stay 8s/20s. Plain-live startup is
        // additionally bounded by the player's 5s first-manifest
        // and 8s first-frame watchdogs. Interceptor.Chain has no
        // withCallTimeout in OkHttp 5.5.1, so the 12s manifest
        // call timeout is set on the Call in player(Auth) before
        // execution; connect/read tightening stays here.
        //
        // The dispatcher limits only govern async calls (streaming
        // loads execute synchronously and are unaffected); widen
        // them so async player-client work on one IPTV host does
        // not queue behind the default 5-per-host slot.
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(64);
        dispatcher.setMaxRequestsPerHost(10);
        // Idle pool above the default 5: current manifest/segment
        // hosts, danmaku on this client, and the two warmed
        // neighbour origins (raw host + last CDN edge) already
        // exceed 5 distinct origins, so the warmed connection was
        // evicted before the zap it was warmed for.
        return get().player = isolatedBuilder()
                .connectionPool(new ConnectionPool(12, 5, TimeUnit.MINUTES))
                .dispatcher(dispatcher)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .addInterceptor(chain -> {
                    Response response = isHlsManifest(chain.request())
                            ? chain.withConnectTimeout(6, TimeUnit.SECONDS)
                                    .withReadTimeout(12, TimeUnit.SECONDS)
                                    .proceed(chain.request())
                            : chain.proceed(chain.request());
                    if (chain.request().header(WARM_HEADER) == null) {
                        lastPlayerScheme = response.request().url().scheme();
                        lastPlayerHost = response.request().url().host();
                        lastPlayerPort = response.request().url().port();
                    }
                    return response;
                })
                .build();
    }

    public static String lastPlayerScheme() {
        return lastPlayerScheme;
    }

    public static String lastPlayerHost() {
        return lastPlayerHost;
    }

    public static int lastPlayerPort() {
        return lastPlayerPort;
    }

    /**
     * Warm the player client's connection pool for an origin
     * (scheme://host:port): a short HEAD on the root path, so DNS
     * (through the configured DoH resolver), TCP and TLS are done
     * and the keep-alive connection is pooled for the next zap's
     * manifest/segment request to the same origin. A bare socket
     * connect is not pooled by OkHttp and warmed nothing but the
     * system DNS cache. The stream URL itself is never requested,
     * so single-connection / single-use-token accounts are not
     * disturbed; a 403/404/405 root still leaves a pooled
     * connection when the server keeps it alive.
     */
    public static void warmPlayerConnection(String scheme, String host, int port) {
        if (host == null || port <= 0) return;
        if (!"http".equals(scheme) && !"https".equals(scheme)) return;
        HttpUrl url;
        try {
            url = new HttpUrl.Builder().scheme(scheme).host(host).port(port).build();
        } catch (RuntimeException e) {
            return;
        }
        Request request = new Request.Builder().url(url).head()
                .header(WARM_HEADER, "1").build();
        player().newBuilder()
                .connectTimeout(1_500, TimeUnit.MILLISECONDS)
                .callTimeout(2_500, TimeUnit.MILLISECONDS)
                .build().newCall(request).enqueue(new okhttp3.Callback() {
                    @Override
                    public void onFailure(Call call, java.io.IOException e) {
                    }

                    @Override
                    public void onResponse(Call call, Response response) {
                        response.close();
                    }
                });
    }

    public static Call.Factory player(Auth.Context auth) {
        OkHttpClient client = player();
        return request -> {
            Request effective = auth == null ? request : applyAuth(request, auth);
            Call call = client.newCall(effective);
            // Total manifest budget (see player()): set before
            // execution so the call watchdog is armed with it.
            // Segments and MPD/DRM calls keep no call timeout.
            if (isHlsManifest(effective)) call.timeout().timeout(12, TimeUnit.SECONDS);
            return call;
        };
    }

    private static boolean isHlsManifest(Request request) {
        String path = request.url().encodedPath().toLowerCase(java.util.Locale.ROOT);
        return path.endsWith(".m3u8") || path.endsWith(".m3u");
    }

    static Request applyAuth(Request request, Auth.Context auth) {
        String authorization = request.header(HttpHeaders.AUTHORIZATION);
        Map<String, String> headers = authorization == null ? Map.of() : Map.of(HttpHeaders.AUTHORIZATION, authorization);
        String url = auth.getUrl(request.url().toString(), headers);
        Request.Builder builder = request.newBuilder().url(url).tag(Auth.Context.class, auth);
        auth.getHeaders(url, headers).forEach(builder::header);
        return builder.build();
    }

    public static OkHttpClient client(long timeout) {
        return client().newBuilder().connectTimeout(timeout, TimeUnit.MILLISECONDS).readTimeout(timeout, TimeUnit.MILLISECONDS).writeTimeout(timeout, TimeUnit.MILLISECONDS).build();
    }

    public static OkHttpClient noRedirect() {
        return noRedirect(TIMEOUT);
    }

    public static OkHttpClient noRedirect(long timeout) {
        return noRedirectBuilder().connectTimeout(timeout, TimeUnit.MILLISECONDS).readTimeout(timeout, TimeUnit.MILLISECONDS).writeTimeout(timeout, TimeUnit.MILLISECONDS).build();
    }

    public static OkHttpClient.Builder noRedirectBuilder() {
        return noRedirectBuilder(client().newBuilder());
    }

    static OkHttpClient.Builder noRedirectBuilder(OkHttpClient.Builder builder) {
        builder.followRedirects(false).followSslRedirects(false);
        builder.interceptors().removeIf(item -> item instanceof ProxyRedirectInterceptor);
        builder.networkInterceptors().replaceAll(item -> item instanceof ResponseInterceptor response ? response::interceptWithoutRedirects : item);
        return builder;
    }

    public static OkHttpClient.Builder isolatedBuilder() {
        return client().newBuilder().dispatcher(new Dispatcher()).connectionPool(new ConnectionPool());
    }

    public static OkHttpClient.Builder loopbackBuilder() {
        OkHttpClient.Builder builder = isolatedBuilder().proxy(Proxy.NO_PROXY).dns(Dns.SYSTEM).followRedirects(false).followSslRedirects(false);
        builder.interceptors().clear();
        builder.networkInterceptors().clear();
        return builder;
    }

    public static OkHttpClient client(boolean redirect, long timeout) {
        return redirect ? client(timeout) : noRedirect(timeout);
    }

    public static String string(String url) {
        if (!url.startsWith("http")) return "";
        try (Response res = newCall(url).execute()) {
            return res.body().string();
        } catch (Exception e) {
            e.printStackTrace();
            return "";
        }
    }

    public static String string(String url, Map<String, String> headers) {
        if (!url.startsWith("http")) return "";
        try (Response res = newCall(url, headers).execute()) {
            return res.body().string();
        } catch (Exception e) {
            e.printStackTrace();
            return "";
        }
    }

    public static Call newCall(String url) {
        return client().newCall(new Request.Builder().url(url).build());
    }

    public static Call newCall(String url, String tag) {
        return client().newCall(new Request.Builder().url(url).tag(tag).build());
    }

    public static Call newCall(OkHttpClient client, String url) {
        return client.newCall(new Request.Builder().url(url).build());
    }

    public static Call newCall(OkHttpClient client, String url, String tag) {
        return client.newCall(new Request.Builder().url(url).tag(tag).build());
    }

    public static Call newCall(String url, Map<String, String> headers) {
        return client().newCall(new Request.Builder().url(url).headers(Headers.of(headers)).build());
    }

    public static Call newCall(String url, Map<String, String> headers, Auth.Context auth) {
        return client().newCall(new Request.Builder().url(url).headers(Headers.of(headers)).tag(Auth.Context.class, auth).build());
    }

    public static Call newCall(String url, Map<String, String> headers, ArrayMap<String, String> params) {
        return client().newCall(new Request.Builder().url(buildUrl(url, params)).headers(Headers.of(headers)).build());
    }

    public static Call newCall(String url, Map<String, String> headers, RequestBody body) {
        return client().newCall(new Request.Builder().url(url).headers(Headers.of(headers)).post(body).build());
    }

    public static Call newCall(String url, RequestBody body, String tag) {
        return client().newCall(new Request.Builder().url(url).post(body).tag(tag).build());
    }

    public static Call newCall(OkHttpClient client, String url, RequestBody body) {
        return client.newCall(new Request.Builder().url(url).post(body).build());
    }

    public static void cancel(String tag) {
        cancel(client(), tag);
    }

    public static void cancel(OkHttpClient client, String tag) {
        for (Call call : client.dispatcher().queuedCalls()) if (tag.equals(call.request().tag())) call.cancel();
        for (Call call : client.dispatcher().runningCalls()) if (tag.equals(call.request().tag())) call.cancel();
    }

    public static void cancelAll() {
        cancelAll(client());
    }

    public static void cancelAll(OkHttpClient client) {
        client.dispatcher().cancelAll();
    }

    public static FormBody toBody(ArrayMap<String, String> params) {
        FormBody.Builder body = new FormBody.Builder();
        for (Map.Entry<String, String> entry : params.entrySet()) body.add(entry.getKey(), entry.getValue());
        return body.build();
    }

    private static HttpUrl buildUrl(String url, ArrayMap<String, String> params) {
        HttpUrl.Builder builder = Objects.requireNonNull(HttpUrl.parse(url)).newBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) builder.addQueryParameter(entry.getKey(), entry.getValue());
        return builder.build();
    }

    private static OkHttpClient.Builder getBuilder() {
        OkProxySelector selector = selector();
        ResponseInterceptor response = responseInterceptor();
        X509TrustManager trustManager = trustAllCertificates();
        return new OkHttpClient.Builder()
                // Default pool keeps only 5 idle connections; the
                // shared client serves API, EPG and (via Glide)
                // posters/logos from many hosts, so idle TLS
                // connections were constantly evicted and re-handshaken.
                .connectionPool(new ConnectionPool(16, 5, TimeUnit.MINUTES))
                .addInterceptor(requestInterceptor())
                .addInterceptor(authInterceptor())
                .addInterceptor(new ProxyRedirectInterceptor(selector))
                .addInterceptor(response::interceptWebSocket)
                .addNetworkInterceptor(response)
                .connectTimeout(TIMEOUT, TimeUnit.MILLISECONDS)
                .readTimeout(TIMEOUT, TimeUnit.MILLISECONDS)
                .writeTimeout(TIMEOUT, TimeUnit.MILLISECONDS)
                .dns(dns())
                .proxySelector(selector)
                .proxyAuthenticator(authenticator())
                .hostnameVerifier((hostname, session) -> true)
                .sslSocketFactory(createSslSocketFactory(trustManager), trustManager)
                .followRedirects(false);
    }

    private static SSLSocketFactory createSslSocketFactory(X509TrustManager trustManager) {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{trustManager}, new SecureRandom());
            return context.getSocketFactory();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to initialize TLS", e);
        }
    }

    @SuppressLint({"TrustAllX509TrustManager", "CustomX509TrustManager"})
    private static X509TrustManager trustAllCertificates() {
        return new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
    }

    public void clear() {
        cancelAll();
        dns().clear();
        selector().clear();
        authInterceptor().clear();
        requestInterceptor().clear();
        responseInterceptor().clear();
    }

    private static class Loader {
        static final OkHttp INSTANCE = new OkHttp();
    }
}
