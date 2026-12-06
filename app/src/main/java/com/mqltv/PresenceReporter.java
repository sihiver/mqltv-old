package com.mqltv;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.IOException;
import java.lang.ref.WeakReference;

import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Sends "what channel is being watched" + online/offline status to the backend.
 *
 * Endpoint: POST {baseUrl}/public/presence
 * Body: { appKey, status, channelTitle, channelUrl }
 *
 * Uses explicit owner tracking (Activity instance or EXTERNAL_OWNER) instead of time-window guesses
 * so that:
 * 1) Pressing HOME (onStop without isFinishing) immediately stops heartbeat and sends "offline".
 * 2) Pressing BACK quickly (< 3s) immediately stops heartbeat and sends "offline".
 * 3) Failed stream resolution never leaves a background heartbeat running.
 * 4) Player-to-player handoff (e.g. Exo -> VLC) never clobbers the new player's active session.
 */
public final class PresenceReporter {
    private PresenceReporter() {}

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private static final long HEARTBEAT_MS = 30_000L;
    private static final int SEND_RETRY_COUNT = 2;
    private static final long RETRY_BACKOFF_MS = 500L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    private static final Object EXTERNAL_OWNER = new Object();

    private static WeakReference<Object> activeOwnerRef = null;
    private static volatile boolean externalActive = false;
    private static volatile String hbTitle;
    private static volatile String hbUrl;
    private static volatile long lastOnlineAtMs;

    private static final Runnable HEARTBEAT = new Runnable() {
        @Override
        public void run() {
            final String title;
            final String url;
            synchronized (LOCK) {
                Object owner = activeOwnerRef != null ? activeOwnerRef.get() : null;
                if (!externalActive && owner == null) {
                    hbTitle = null;
                    hbUrl = null;
                    return;
                }
                if (hbTitle == null && hbUrl == null) return;
                title = hbTitle;
                url = hbUrl;
            }
            Context ctx = AppContextHolder.get();
            if (ctx != null) {
                send(ctx, "heartbeat", title, url);
                MAIN.postDelayed(this, HEARTBEAT_MS);
            }
        }
    };

    /** Call only when an external player (e.g. MX Player) is actually launched. */
    public static void startExternalPlayback(Context context, String channelTitle, String channelUrl) {
        if (context == null) return;
        AppContextHolder.init(context);

        synchronized (LOCK) {
            activeOwnerRef = null;
            externalActive = true;
            hbTitle = channelTitle;
            hbUrl = channelUrl;
            lastOnlineAtMs = SystemClock.elapsedRealtime();
        }

        MAIN.removeCallbacks(HEARTBEAT);
        send(context.getApplicationContext(), "online", channelTitle, channelUrl);
        MAIN.postDelayed(HEARTBEAT, HEARTBEAT_MS);
    }

    /** Stops external player presence when user returns to MQLTV UI (Home / Live TV grid). */
    public static void stopExternalPlaybackIfActive(Context context) {
        if (context == null) return;
        AppContextHolder.init(context);

        synchronized (LOCK) {
            if (!externalActive) return;
            externalActive = false;
            hbTitle = null;
            hbUrl = null;
            lastOnlineAtMs = 0L;
        }
        MAIN.removeCallbacks(HEARTBEAT);
        send(context.getApplicationContext(), "offline", null, null);
    }

    /** Backward-compatible overload without explicit owner. */
    public static void startPlayback(Context context, String channelTitle, String channelUrl) {
        startPlayback(context, null, channelTitle, channelUrl);
    }

    /** Call from internal player onStart/onResume/channel-switch (starts heartbeat tied to owner). */
    public static void startPlayback(Context context, Object owner, String channelTitle, String channelUrl) {
        if (context == null) return;
        AppContextHolder.init(context);

        boolean shouldSendOnline = true;
        long now = SystemClock.elapsedRealtime();
        synchronized (LOCK) {
            Object prevOwner = activeOwnerRef != null ? activeOwnerRef.get() : null;
            boolean sameOwner = (owner != null && owner == prevOwner);
            boolean sameChannel = safeEquals(hbTitle, channelTitle) && safeEquals(hbUrl, channelUrl);
            if (sameOwner && sameChannel && (now - lastOnlineAtMs) < 1500L) {
                shouldSendOnline = false;
            }
            activeOwnerRef = owner != null ? new WeakReference<>(owner) : new WeakReference<>(EXTERNAL_OWNER);
            externalActive = false;
            hbTitle = channelTitle;
            hbUrl = channelUrl;
            if (shouldSendOnline) {
                lastOnlineAtMs = now;
            }
        }

        if (shouldSendOnline) {
            send(context.getApplicationContext(), "online", channelTitle, channelUrl);
        }

        MAIN.removeCallbacks(HEARTBEAT);
        MAIN.postDelayed(HEARTBEAT, HEARTBEAT_MS);
    }

    /** Backward-compatible overload without explicit owner. */
    public static void stopPlayback(Context context) {
        stopPlayback(context, null);
    }

    /**
     * Call from internal player onStop (both HOME and BACK/finish).
     * Only stops & sends offline if no newer player Activity has already taken ownership.
     */
    public static void stopPlayback(Context context, Object owner) {
        if (context == null) return;
        AppContextHolder.init(context);

        synchronized (LOCK) {
            if (externalActive) {
                return;
            }
            Object currentOwner = activeOwnerRef != null ? activeOwnerRef.get() : null;
            if (currentOwner == null && hbTitle == null && hbUrl == null) {
                // Already stopped; avoid duplicate offline calls (e.g. onStop followed by onDestroy).
                return;
            }
            if (owner != null && currentOwner != null && currentOwner != EXTERNAL_OWNER && currentOwner != owner) {
                // Another player Activity already took over (handoff); do not clobber it!
                return;
            }
            activeOwnerRef = null;
            hbTitle = null;
            hbUrl = null;
            lastOnlineAtMs = 0L;
        }

        MAIN.removeCallbacks(HEARTBEAT);
        send(context.getApplicationContext(), "offline", null, null);
    }

    /**
     * Immediately stops periodic heartbeat timers when session is logged out or revoked.
     */
    public static void clearSessionAndStop(Context context) {
        if (context != null) {
            AppContextHolder.init(context);
        }
        synchronized (LOCK) {
            activeOwnerRef = null;
            externalActive = false;
            hbTitle = null;
            hbUrl = null;
            lastOnlineAtMs = 0L;
        }
        MAIN.removeCallbacks(HEARTBEAT);
    }

    /**
     * Best-effort fire-and-forget offline signal using a captured token prior to AuthPrefs.clear().
     */
    public static void sendOfflineWithToken(Context context, String baseUrl, String accessToken) {
        clearSessionAndStop(context);
        if (baseUrl == null || baseUrl.trim().isEmpty()) return;
        if (accessToken == null || accessToken.trim().isEmpty()) return;

        final String endpoint = joinUrl(baseUrl, "/public/presence").trim();
        if (endpoint.isEmpty()) return;
        final String token = accessToken.trim();

        NetworkExecutors.io().execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("appKey", token);
                payload.put("status", "offline");

                Request req = new Request.Builder()
                        .url(endpoint)
                        .post(RequestBody.create(JSON, payload.toString()))
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "application/json")
                        .build();
                try (Response ignored = NetworkClient.getStreamClient().newCall(req).execute()) {
                    // Best-effort
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private static boolean safeEquals(String a, String b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.equals(b);
    }

    private static boolean sleepBeforeRetry(int attempt) {
        if (attempt >= SEND_RETRY_COUNT) return false;
        try {
            Thread.sleep(RETRY_BACKOFF_MS);
            return true;
        } catch (InterruptedException ignored) {
            return false;
        }
    }

    private static void send(Context context, String status, String channelTitle, String channelUrl) {
        if (context == null) return;

        String appKey = AuthPrefs.getAccessToken(context);
        if (appKey == null || appKey.trim().isEmpty()) return;

        String baseUrl = AuthPrefs.getBaseUrl(context);
        if (baseUrl == null) return;

        String endpoint = joinUrl(baseUrl, "/public/presence").trim();
        if (endpoint.isEmpty()) return;

        NetworkExecutors.io().execute(() -> {
            int attempt = 0;
            while (attempt < SEND_RETRY_COUNT) {
                attempt++;
                try {
                    String currentKey = AuthPrefs.getAccessToken(context);
                    if (currentKey == null || currentKey.trim().isEmpty()) return;

                    JSONObject payload = new JSONObject();
                    payload.put("appKey", currentKey);
                    payload.put("status", status);
                    if (channelTitle != null) payload.put("channelTitle", channelTitle);
                    if (channelUrl != null) payload.put("channelUrl", channelUrl);

                    Request req = new Request.Builder()
                            .url(endpoint)
                            .post(RequestBody.create(JSON, payload.toString()))
                            .header("Accept", "application/json")
                            .build();

                    try (Response resp = NetworkClient.getClient().newCall(req).execute()) {
                        if (resp.isSuccessful()) {
                            return;
                        }

                        if (resp.code() == 403 && !"offline".equals(status)) {
                            String bodyStr = "";
                            if (resp.body() != null) {
                                try { bodyStr = resp.body().string(); } catch (Exception ignored) {}
                            }
                            if (bodyStr.toLowerCase().contains("subscription tidak aktif") || SubscriptionGuard.isExpired(context)) {
                                MAIN.post(() -> {
                                    clearSessionAndStop(context);
                                    SubscriptionGuard.showExpired(context);
                                });
                                return;
                            }
                        }

                        if (resp.code() == 401) {
                            return;
                        }

                        if (!sleepBeforeRetry(attempt)) return;
                    }
                } catch (IOException e) {
                    if (!sleepBeforeRetry(attempt)) return;
                } catch (Throwable ignored) {
                    if (!sleepBeforeRetry(attempt)) return;
                }
            }
        });
    }

    private static String joinUrl(String base, String path) {
        if (base == null) base = "";
        if (path == null) path = "";
        base = base.trim();
        path = path.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!path.startsWith("/")) path = "/" + path;
        return base + path;
    }

    private static final class AppContextHolder {
        private static volatile Context app;

        static void init(Context ctx) {
            if (ctx == null) return;
            if (app == null) {
                app = ctx.getApplicationContext();
            }
        }

        static Context get() {
            return app;
        }
    }

    private static final class NetworkExecutors {
        private static volatile java.util.concurrent.ExecutorService io;

        static java.util.concurrent.ExecutorService io() {
            if (io == null) {
                synchronized (NetworkExecutors.class) {
                    if (io == null) {
                        io = java.util.concurrent.Executors.newSingleThreadExecutor();
                    }
                }
            }
            return io;
        }
    }
}
