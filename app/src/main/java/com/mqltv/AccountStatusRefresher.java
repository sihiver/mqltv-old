package com.mqltv;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;

import okhttp3.Request;
import okhttp3.Response;

/**
 * Refreshes account status (plan/packages/expiresAt) from backend using appKey.
 * This fixes the case where admin renews subscription but client still has cached old expiresAt.
 */
public final class AccountStatusRefresher {
    private static final long MIN_REFRESH_INTERVAL_MS = 30_000L;

    private AccountStatusRefresher() {}

    public static void refreshIfDue(Context context) {
        refreshIfDue(context, null);
    }

    public static void refreshIfDue(Context context, Runnable onDone) {
        if (context == null) return;
        if (!AuthPrefs.isLoggedIn(context)) return;

        long last = AuthPrefs.getLastStatusRefreshMs(context);
        long now = System.currentTimeMillis();
        if (last > 0 && (now - last) < MIN_REFRESH_INTERVAL_MS) return;
        refresh(context, onDone);
    }

    public static void refresh(Context context, Runnable onDone) {
        if (context == null) {
            if (onDone != null) onDone.run();
            return;
        }
        final Context app = context.getApplicationContext();
        if (!AuthPrefs.isLoggedIn(app)) {
            if (onDone != null) onDone.run();
            return;
        }

        final String baseUrl = AuthPrefs.getBaseUrl(app);
        final String appKey = AuthPrefs.getAccessToken(app);
        if (baseUrl == null || baseUrl.trim().isEmpty() || appKey.trim().isEmpty()) {
            if (onDone != null) onDone.run();
            return;
        }

        final String url = normalizeBaseUrl(baseUrl) + "/api/auth/me";

        new Thread(() -> {
            try {
                Request req = new Request.Builder()
                        .url(url)
                        .get()
                        .build();
                try (Response resp = NetworkClient.getClient().newCall(req).execute()) {
                    if (resp.body() == null) return;
                    String body = resp.body().string();
                    if (!resp.isSuccessful()) return;

                    JSONObject json = new JSONObject(body);
                    JSONObject user = json.optJSONObject("user");
                    if (user == null) {
                        user = json; // MQLTV2 returns flat object
                    }

                    String serverTime = user.optString("serverTime", json.optString("serverTime", ""));
                    long serverMs = SubscriptionGuard.parseRfc3339ToMillis(serverTime);
                    if (serverMs > 0) {
                        TimeSync.updateServerTime(serverMs);
                    }

                    String expiresAt = user.isNull("expiresAt") ? "" : user.optString("expiresAt", "");
                    String plan = user.optString("plan", "");
                    String displayName = user.optString("displayName", user.optString("name", ""));
                    Boolean subActive = null;
                    if (user.has("subscriptionActive") && !user.isNull("subscriptionActive")) {
                        subActive = user.optBoolean("subscriptionActive", true);
                    } else if (json.has("subscriptionActive") && !json.isNull("subscriptionActive")) {
                        subActive = json.optBoolean("subscriptionActive", true);
                    }

                    String packagesRaw = "";
                    JSONArray pkgs = user.optJSONArray("packages");
                    if (pkgs != null && pkgs.length() > 0) {
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < pkgs.length(); i++) {
                            String p = pkgs.optString(i, "");
                            if (p == null) p = "";
                            p = p.trim();
                            if (p.isEmpty()) continue;
                            if (sb.length() > 0) sb.append("||");
                            sb.append(p);
                        }
                        packagesRaw = sb.toString();
                    }

                    String oldPlan = AuthPrefs.getPlan(app);
                    String oldPackages = AuthPrefs.getPackagesRaw(app);
                    String oldExpiresAt = AuthPrefs.getExpiresAt(app);
                    Boolean oldSubActive = AuthPrefs.getSubscriptionActive(app);

                    AuthPrefs.updateAccountStatus(app, displayName, plan, packagesRaw, expiresAt);
                    if (subActive != null) {
                        AuthPrefs.setSubscriptionActive(app, subActive);
                    }
                    AuthPrefs.setLastStatusRefreshMs(app, System.currentTimeMillis());

                    boolean subActiveChanged = (subActive != null && !subActive.equals(oldSubActive));
                    boolean entitlementChanged = subActiveChanged
                            || !oldPlan.equals(plan.trim())
                            || !oldPackages.equals(packagesRaw.trim())
                            || !oldExpiresAt.equals(expiresAt.trim());
                    if (entitlementChanged) {
                        PlaylistRepository.forceRefreshAsync(app, null);
                    }
                }
            } catch (IOException ignored) {
            } catch (Throwable ignored) {
            } finally {
                if (onDone != null) {
                    new Handler(Looper.getMainLooper()).post(onDone);
                }
            }
        }).start();
    }

    private static String normalizeBaseUrl(String baseUrl) {
        String b = baseUrl == null ? "" : baseUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }
}
