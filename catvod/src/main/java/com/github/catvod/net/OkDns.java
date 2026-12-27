package com.github.catvod.net;

import androidx.annotation.NonNull;

import com.github.catvod.bean.Doh;
import com.github.catvod.utils.Util;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;

public class OkDns implements Dns {

    // DnsOverHttps has no cache of its own: with DoH enabled every
    // new connection (each zap, each CDN host switch) paid a full
    // HTTPS round trip before TCP could even start, while system
    // DNS answers come from the OS cache. Cache positive DoH
    // answers briefly; the whole address list is kept so OkHttp
    // can still fail over within it, and 60s bounds how long a
    // rotated/dead edge can be pinned. System-DNS results are not
    // cached here (the OS already caches and flushes them on
    // network changes).
    private static final long CACHE_TTL_MS = 60_000;
    private static final int CACHE_MAX = 256;

    private final ConcurrentHashMap<String, String> map;
    private final ConcurrentHashMap<String, Cached> cache;
    // One client for every DoH configuration: setDoh used to build
    // a fresh OkHttpClient per switch, abandoning the old one's
    // pool/dispatcher threads and its pooled DoH connection.
    // Short timeouts too: the defaults (10s connect + 10s read)
    // meant a dead DoH server stalled every lookup -- and thus
    // every zap -- for that long before failing.
    private final OkHttpClient dohClient = new OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build();
    private volatile Supplier<Doh> supplier;
    private volatile DnsOverHttps doh;

    private record Cached(List<InetAddress> addresses, long atMs) {
    }

    public OkDns() {
        this.map = new ConcurrentHashMap<>();
        this.cache = new ConcurrentHashMap<>();
    }

    public synchronized void setDoh(Doh item) {
        HttpUrl url = HttpUrl.parse(item.getUrl());
        this.doh = url == null ? null : new DnsOverHttps.Builder().client(dohClient).url(url).bootstrapDnsHosts(item.getHosts()).build();
        this.supplier = null;
        cache.clear();
    }

    public synchronized void setDoh(Supplier<Doh> supplier) {
        this.supplier = supplier;
        cache.clear();
    }

    public void clear() {
        map.clear();
        cache.clear();
    }

    public void addAll(List<String> hosts) {
        map.putAll(hosts.stream().filter(Objects::nonNull).map(host -> host.split("=", 2)).filter(splits -> splits.length == 2).collect(Collectors.toMap(s -> s[0].trim(), s -> s[1].trim(), (oldHost, newHost) -> newHost)));
        cache.clear();
    }

    private String get(String hostname) {
        String target = map.get(hostname);
        if (target != null) return target;
        for (Map.Entry<String, String> entry : map.entrySet()) if (Util.containOrMatch(hostname, entry.getKey())) return entry.getValue();
        return hostname;
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) return false;
        }
        return host.indexOf('.') > 0;
    }

    @NonNull
    @Override
    public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
        String target = get(hostname);
        // IP-literal stream hosts are common in IPTV lists; never
        // send them to DoH as a query name.
        if (isIpLiteral(target)) return List.of(InetAddress.getByName(target));
        Supplier<Doh> supplier = this.supplier;
        if (supplier != null) initDoh(supplier);
        DnsOverHttps doh = this.doh;
        if (doh == null) return Dns.SYSTEM.lookup(target);
        long now = System.currentTimeMillis();
        Cached cached = cache.get(target);
        if (cached != null && now - cached.atMs() < CACHE_TTL_MS) return cached.addresses();
        List<InetAddress> addresses = doh.lookup(target);
        if (!addresses.isEmpty()) {
            if (cache.size() > CACHE_MAX) cache.clear();
            cache.put(target, new Cached(List.copyOf(addresses), now));
        }
        return addresses;
    }

    private synchronized void initDoh(Supplier<Doh> supplier) {
        if (supplier != this.supplier) return;
        setDoh(supplier.get());
    }
}
