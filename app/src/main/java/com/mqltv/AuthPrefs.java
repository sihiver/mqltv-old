package com.mqltv;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

public final class AuthPrefs {
    private AuthPrefs() {}

    private static final String KEY_BASE_URL = "auth_base_url";
    private static final String KEY_USERNAME = "auth_username";
    private static final String KEY_DISPLAY_NAME = "auth_display_name";
    private static final String KEY_ACCESS_TOKEN = "auth_access_token";
    private static final String KEY_REFRESH_TOKEN = "auth_refresh_token";
    private static final String KEY_PASSWORD = "auth_password";
    private static final String KEY_PLAN = "auth_plan";
    private static final String KEY_PACKAGES = "auth_packages";
    private static final String KEY_EXPIRES_AT = "auth_expires_at";
    private static final String KEY_SUBSCRIPTION_ACTIVE = "auth_subscription_active";
    private static final String KEY_LAST_STATUS_REFRESH = "auth_last_status_refresh";

    // Default backend endpoint; user can override in login screen.
    private static final String DEFAULT_BASE_URL = "https://tv.mqlspot.my.id";

    private static SharedPreferences sp(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
    }

    public static boolean isLoggedIn(Context context) {
        String token = getAccessToken(context);
        return !token.trim().isEmpty();
    }

    public static String getBaseUrl(Context context) {
        String v = sp(context).getString(KEY_BASE_URL, DEFAULT_BASE_URL);
        v = v.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1).trim();
        }
        return v.isEmpty() ? DEFAULT_BASE_URL : v;
    }

    public static void setBaseUrl(Context context, String baseUrl) {
        if (baseUrl == null) baseUrl = "";
        baseUrl = baseUrl.trim();
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1).trim();
        }
        sp(context).edit().putString(KEY_BASE_URL, baseUrl).apply();
    }

    public static String getUsername(Context context) {
        return sp(context).getString(KEY_USERNAME, "");
    }

    public static String getPassword(Context context) {
        return sp(context).getString(KEY_PASSWORD, "");
    }

    public static String getDisplayName(Context context) {
        return sp(context).getString(KEY_DISPLAY_NAME, "");
    }

    public static String getPackagesRaw(Context context) {
        return sp(context).getString(KEY_PACKAGES, "");
    }

    public static String getPlan(Context context) {
        return sp(context).getString(KEY_PLAN, "");
    }

    public static String getPackagesDisplay(Context context) {
        String raw = getPackagesRaw(context);
        raw = raw.trim();
        if (raw.isEmpty()) return "-";
        // Stored as "name||name2" (mirrors backend join).
        return raw.replace("||", ", ");
    }

    public static String getAccessToken(Context context) {
        return sp(context).getString(KEY_ACCESS_TOKEN, "");
    }

    public static String getRefreshToken(Context context) {
        return sp(context).getString(KEY_REFRESH_TOKEN, "");
    }

    public static String getExpiresAt(Context context) {
        return sp(context).getString(KEY_EXPIRES_AT, "");
    }

    /**
     * Returns explicit server subscriptionActive state if known (Boolean.TRUE / Boolean.FALSE),
     * or null if not yet synced from backend.
     */
    public static Boolean getSubscriptionActive(Context context) {
        String v = sp(context).getString(KEY_SUBSCRIPTION_ACTIVE, "");
        if ("true".equalsIgnoreCase(v)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(v)) return Boolean.FALSE;
        return null;
    }

    public static void setSubscriptionActive(Context context, Boolean active) {
        SharedPreferences.Editor editor = sp(context).edit();
        if (active == null) {
            editor.remove(KEY_SUBSCRIPTION_ACTIVE);
        } else {
            editor.putString(KEY_SUBSCRIPTION_ACTIVE, active ? "true" : "false");
        }
        editor.apply();
    }

    public static void setExpiresAt(Context context, String expiresAt) {
        sp(context).edit().putString(KEY_EXPIRES_AT, expiresAt == null ? "" : expiresAt.trim()).apply();
    }

    public static void setLogin(Context context, String username, String displayName, String token, String refreshToken, String plan, String packagesRaw, String expiresAt) {
        setLogin(context, username, "", displayName, token, refreshToken, plan, packagesRaw, expiresAt);
    }

    public static void setLogin(Context context, String username, String password, String displayName, String token, String refreshToken, String plan, String packagesRaw, String expiresAt) {
        if (username == null) username = "";
        if (password == null) password = "";
        if (displayName == null) displayName = "";
        if (token == null) token = "";
        if (refreshToken == null) refreshToken = "";
        if (plan == null) plan = "";
        if (packagesRaw == null) packagesRaw = "";
        if (expiresAt == null) expiresAt = "";
        SharedPreferences.Editor editor = sp(context).edit()
                .putString(KEY_USERNAME, username.trim())
                .putString(KEY_DISPLAY_NAME, displayName.trim())
                .putString(KEY_ACCESS_TOKEN, token.trim())
                .putString(KEY_REFRESH_TOKEN, refreshToken.trim())
                .putString(KEY_PLAN, plan.trim())
                .putString(KEY_PACKAGES, packagesRaw.trim())
                .putString(KEY_EXPIRES_AT, expiresAt.trim());
        if (!password.isEmpty()) {
            editor.putString(KEY_PASSWORD, password);
        }
        editor.apply();
    }

    public static long getLastStatusRefreshMs(Context context) {
        return sp(context).getLong(KEY_LAST_STATUS_REFRESH, 0L);
    }

    public static void setLastStatusRefreshMs(Context context, long ms) {
        sp(context).edit().putLong(KEY_LAST_STATUS_REFRESH, ms).apply();
    }

    /**
     * Update only account-related fields without overwriting appKey/playlist url.
     */
    public static void updateAccountStatus(Context context, String displayName, String plan, String packagesRaw, String expiresAt) {
        if (displayName == null) displayName = "";
        if (plan == null) plan = "";
        if (packagesRaw == null) packagesRaw = "";
        if (expiresAt == null) expiresAt = "";
        sp(context).edit()
                .putString(KEY_DISPLAY_NAME, displayName.trim())
                .putString(KEY_PLAN, plan.trim())
                .putString(KEY_PACKAGES, packagesRaw.trim())
                .putString(KEY_EXPIRES_AT, expiresAt.trim())
                .apply();
    }

    public static void updateTokens(Context context, String accessToken, String refreshToken) {
        if (accessToken == null) accessToken = "";
        SharedPreferences.Editor editor = sp(context).edit().putString(KEY_ACCESS_TOKEN, accessToken.trim());
        if (refreshToken != null && !refreshToken.trim().isEmpty()) {
            editor.putString(KEY_REFRESH_TOKEN, refreshToken.trim());
        }
        editor.apply();
    }

    public static void clear(Context context) {
        if (context != null) {
            Context appCtx = context.getApplicationContext();
            PlaylistRepository.invalidateAll(appCtx, true);
            RecentChannelsStore.clear(appCtx);
            try {
                appCtx.getSharedPreferences(LiveTvFragment.PREFS_LIVETV_SYNC, Context.MODE_PRIVATE)
                        .edit().clear().apply();
            } catch (Exception ignored) {}
        }
        sp(context).edit()
                .remove(KEY_DISPLAY_NAME)
                .remove(KEY_ACCESS_TOKEN)
                .remove(KEY_REFRESH_TOKEN)
                .remove(KEY_PLAN)
                .remove(KEY_PACKAGES)
                .remove(KEY_EXPIRES_AT)
                .remove(KEY_SUBSCRIPTION_ACTIVE)
                .remove(KEY_LAST_STATUS_REFRESH)
                .apply();
    }
}
