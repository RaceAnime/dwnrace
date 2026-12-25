package com.solarized.firedown.manager;

import androidx.annotation.NonNull;

import java.util.Collections;
import java.util.concurrent.TimeUnit;

import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;

/**
 * Shared high-throughput parallel HTTP/1.1 client derived from the app's
 * singleton {@link OkHttpClient}.
 *
 * <p>OkHttp's default client negotiates HTTP/2 (multiplexing every request to a
 * host onto ONE TCP socket) and caps {@code maxRequestsPerHost} at 5. On CDNs
 * or mobile ISPs that cap per-TCP-socket throughput, adding worker threads over
 * HTTP/2 still shares a single pipe. Forcing {@link Protocol#HTTP_1_1} with a
 * larger dispatcher and keep-alive pool lets each worker hold its own real TCP
 * connection (IDM/1DM/aria2 style) while still reusing the exact same DNS
 * resolver (IPv4-first {@code DohDns}) and interceptors ({@code UserAgent},
 * {@code Origin}, {@code Gzip}, {@code TSInterceptor}, {@code RateLimit}).
 */
final class TurboHttp {

    private static volatile OkHttpClient sBaseRef;
    private static volatile OkHttpClient sTurboClient;

    private TurboHttp() {}

    @NonNull
    static OkHttpClient client(@NonNull OkHttpClient base) {
        OkHttpClient cached = sTurboClient;
        if (cached != null && sBaseRef == base) {
            return cached;
        }
        synchronized (TurboHttp.class) {
            if (sTurboClient != null && sBaseRef == base) {
                return sTurboClient;
            }
            Dispatcher dispatcher = new Dispatcher();
            dispatcher.setMaxRequests(64);
            dispatcher.setMaxRequestsPerHost(16);

            OkHttpClient built = base.newBuilder()
                    .protocols(Collections.singletonList(Protocol.HTTP_1_1))
                    .dispatcher(dispatcher)
                    .connectionPool(new ConnectionPool(24, 5, TimeUnit.MINUTES))
                    .retryOnConnectionFailure(true)
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(25, TimeUnit.SECONDS)
                    .writeTimeout(25, TimeUnit.SECONDS)
                    .callTimeout(0, TimeUnit.MILLISECONDS)
                    .build();
            sBaseRef = base;
            sTurboClient = built;
            return built;
        }
    }

    static void evictIdle() {
        OkHttpClient c = sTurboClient;
        if (c != null) {
            c.connectionPool().evictAll();
        }
    }
}
