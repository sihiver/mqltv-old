package com.mqltv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.InputStream;
import java.security.KeyStore;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Date;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import okhttp3.ConnectionSpec;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.TlsVersion;

import org.conscrypt.Conscrypt;

public final class NetworkClient {
    private static final String TAG = "NetworkClient";
    private static volatile OkHttpClient CLIENT;
    @SuppressLint("StaticFieldLeak")
    private static volatile Context APP_CONTEXT;

    private NetworkClient() {
    }

    public static void init(Context context) {
        if (context != null) {
            APP_CONTEXT = context.getApplicationContext();
        }
        Log.d(TAG, "init: context=" + (APP_CONTEXT != null));
        installLegacyHttpTlsDefaults(APP_CONTEXT);
        CLIENT = buildClient();
    }

    /** Media3 DefaultHttpDataSource uses HttpURLConnection; enable TLS 1.2 + modern CAs on API 25 and below. */
    private static void installLegacyHttpTlsDefaults(Context context) {
        if (Build.VERSION.SDK_INT > 25) return;
        try {
            SSLContext sslContext = createLegacySslContext(context);
            if (sslContext != null) {
                if (Build.VERSION.SDK_INT <= 19) {
                    HttpsURLConnection.setDefaultSSLSocketFactory(new Tls12SocketFactory(sslContext.getSocketFactory()));
                } else {
                    HttpsURLConnection.setDefaultSSLSocketFactory(sslContext.getSocketFactory());
                }
                Log.d(TAG, "HttpsURLConnection TLS defaults installed" + (Build.VERSION.SDK_INT <= 19 ? " (Conscrypt)" : " (System)"));
            }
        } catch (Exception e) {
            Log.w(TAG, "HttpsURLConnection TLS setup failed", e);
        }
    }

    @Nullable
    private static SSLContext createLegacySslContext(Context context) {
        if (Build.VERSION.SDK_INT <= 19) {
            try {
                java.security.Provider provider = Conscrypt.newProvider();
                X509TrustManager trustManager = getTrustManager(provider, context);
                if (trustManager != null) {
                    SSLContext sslContext = SSLContext.getInstance("TLS", provider);
                    sslContext.init(null, new TrustManager[] { trustManager }, null);
                    return sslContext;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            X509TrustManager trustManager = getTrustManager(null, context);
            SSLContext sslContext = SSLContext.getInstance("TLS");
            if (trustManager != null) {
                sslContext.init(null, new TrustManager[] { trustManager }, null);
            } else {
                sslContext.init(null, null, null);
            }
            return sslContext;
        } catch (Exception e) {
            return null;
        }
    }

    public static OkHttpClient getClient() {
        if (CLIENT == null) {
            CLIENT = buildClient();
        }
        return CLIENT;
    }

    /**
     * Client for external media streams & DRM license requests using Conscrypt + bundled CAs,
     * without attaching MQL-TV backend Authorization headers or auth-refresh interceptors.
     */
    public static OkHttpClient getStreamClient() {
        return getRawClient();
    }

    /**
     * Client for downloading channel logos using Conscrypt + bundled modern CA certificates.
     */
    public static OkHttpClient getLogoClient(String ignoredHost) {
        return getRawClient();
    }

    /**
     * Client for public wallpaper downloads (Bing daily / CDNs) using Conscrypt + bundled CAs.
     */
    public static OkHttpClient getWallpaperClient() {
        return getRawClient();
    }

    private static volatile OkHttpClient RAW_CLIENT;

    private static OkHttpClient getRawClient() {
        if (RAW_CLIENT == null) {
            synchronized (NetworkClient.class) {
                if (RAW_CLIENT == null) {
                    OkHttpClient.Builder builder = new OkHttpClient.Builder()
                            .connectTimeout(8, TimeUnit.SECONDS)
                            .readTimeout(15, TimeUnit.SECONDS)
                            .writeTimeout(15, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(true);
                    if (Build.VERSION.SDK_INT <= 25) {
                        enableTls12(builder, APP_CONTEXT);
                    }
                    RAW_CLIENT = builder.build();
                }
            }
        }
        return RAW_CLIENT;
    }

    private static OkHttpClient buildClient() {
        if (Build.VERSION.SDK_INT <= 19) {
            try {
                Security.insertProviderAt(Conscrypt.newProvider(), 1);
            } catch (Exception ignored) {
            }
        }

        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true);

        builder.addInterceptor(chain -> {
            okhttp3.Request original = chain.request();
            okhttp3.Request request = original;
            if (APP_CONTEXT != null) {
                String token = AuthPrefs.getAccessToken(APP_CONTEXT);
                if (!token.trim().isEmpty()) {
                    // Jangan timpa header Authorization jika request sudah memilikinya (misalnya saat request stream info dengan token tersendiri)
                    if (original.header("Authorization") == null) {
                        request = original.newBuilder()
                                .header("Authorization", "Bearer " + token)
                                .build();
                    }
                }
            }
            Response response = chain.proceed(request);
            try {
                String dateHdr = response.header("Date");
                if (dateHdr != null && !dateHdr.trim().isEmpty()) {
                    Date d = okhttp3.internal.http.HttpDate.parse(dateHdr.trim());
                    if (d != null && d.getTime() > 0) {
                        TimeSync.updateServerTime(d.getTime());
                    }
                }
            } catch (Throwable ignored) {
            }
            return response;
        });

        builder.authenticator((route, response) -> {
            if (responseCount(response) >= 3) {
                return null;
            }

            if (APP_CONTEXT == null) return null;
            if (!AuthPrefs.isLoggedIn(APP_CONTEXT)) return null;

            String baseUrl = AuthPrefs.getBaseUrl(APP_CONTEXT);
            if (baseUrl.trim().isEmpty()) return null;

            synchronized (NetworkClient.class) {
                if (!AuthPrefs.isLoggedIn(APP_CONTEXT)) return null;

                String currentToken = AuthPrefs.getAccessToken(APP_CONTEXT);
                String reqAuth = response.request().header("Authorization");
                if (reqAuth != null && reqAuth.startsWith("Bearer ")) {
                    String tokenInReq = reqAuth.substring(7).trim();
                    if (!tokenInReq.equals(currentToken) && !currentToken.isEmpty()) {
                        return response.request().newBuilder()
                                .header("Authorization", "Bearer " + currentToken)
                                .build();
                    }
                }

                String refreshToken = AuthPrefs.getRefreshToken(APP_CONTEXT);
                String username = AuthPrefs.getUsername(APP_CONTEXT);
                String password = AuthPrefs.getPassword(APP_CONTEXT);

                // Inspect triggering 401 body safely (without consuming caller's ResponseBody)
                BackendAuthError triggerError = BackendAuthError.NONE;
                try {
                    String peeked = response.peekBody(4096).string();
                    triggerError = classifyBackendAuthError(response.code(), peeked);
                } catch (Throwable ignored) {
                }

                // 1. Try refreshing with refresh token
                BackendAuthError refreshError = BackendAuthError.NONE;
                boolean shouldFallbackToLogin = false;

                if (!refreshToken.trim().isEmpty()) {
                    try {
                        org.json.JSONObject payload = new org.json.JSONObject();
                        payload.put("refreshToken", refreshToken);

                        String refreshUrl = joinUrl(baseUrl, "/api/auth/refresh");
                        okhttp3.Request refreshReq = new okhttp3.Request.Builder()
                                .url(refreshUrl)
                                .post(okhttp3.RequestBody.create(okhttp3.MediaType.parse("application/json; charset=utf-8"), payload.toString()))
                                .header("Accept", "application/json")
                                .header("User-Agent", "MQLTV/1.0")
                                .build();

                        try (Response refreshResp = getRawClient().newCall(refreshReq).execute()) {
                            String bodyStr = refreshResp.body() != null ? refreshResp.body().string() : "";
                            if (refreshResp.isSuccessful() && !bodyStr.isEmpty()) {
                                org.json.JSONObject json = new org.json.JSONObject(bodyStr);
                                String newToken = json.optString("token", "");
                                String newRefreshToken = json.optString("refreshToken", json.optString("refresh_token", ""));

                                if (!newToken.trim().isEmpty()) {
                                    AuthPrefs.updateTokens(APP_CONTEXT, newToken, newRefreshToken);
                                    if (json.has("subscriptionActive") && !json.isNull("subscriptionActive")) {
                                        AuthPrefs.setSubscriptionActive(APP_CONTEXT, json.optBoolean("subscriptionActive", true));
                                    }
                                    if (json.has("expiresAt")) {
                                        AuthPrefs.setExpiresAt(APP_CONTEXT, json.isNull("expiresAt") ? "" : json.optString("expiresAt", ""));
                                    }
                                    return response.request().newBuilder()
                                            .header("Authorization", "Bearer " + newToken)
                                            .build();
                                }
                            } else {
                                refreshError = classifyBackendAuthError(refreshResp.code(), bodyStr);
                                if (refreshError == BackendAuthError.SESSION_REVOKED
                                        || refreshError == BackendAuthError.ACCOUNT_BANNED) {
                                    // Sesi diakhiri manual (Logout Paksa / Ganti Password / Ban di backend):
                                    // JANGAN auto-relogin menggunakan password tersimpan!
                                    Log.w(TAG, "Session manually revoked/banned by backend (" + refreshError + "). Logging out.");
                                    clearAndNavigateToLogin(APP_CONTEXT);
                                    return null;
                                }
                                if (refreshError == BackendAuthError.REFRESH_INVALID) {
                                    // Hanya fallback ke auto-relogin bila tanda tangan refresh token tidak valid
                                    // (bukan karena proxy/WAF HTML 403 atau gangguan jaringan).
                                    shouldFallbackToLogin = true;
                                }
                            }
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Automatic token refresh failed (transient): " + e.getMessage());
                    }
                } else {
                    // Tidak ada refreshToken tersimpan (sesi versi lama)
                    if (triggerError == BackendAuthError.SESSION_REVOKED
                            || triggerError == BackendAuthError.ACCOUNT_BANNED) {
                        Log.w(TAG, "Session without refreshToken revoked/banned (" + triggerError + "). Logging out.");
                        clearAndNavigateToLogin(APP_CONTEXT);
                        return null;
                    }
                    shouldFallbackToLogin = true;
                }

                // 2. Fallback: Auto-relogin hanya bila diperlukan & bukan hasil force-logout/ban
                if (shouldFallbackToLogin) {
                    if (!username.trim().isEmpty() && !password.isEmpty()) {
                        try {
                            org.json.JSONObject loginPayload = new org.json.JSONObject();
                            loginPayload.put("email", username.trim());
                            loginPayload.put("password", password);

                            String loginUrl = joinUrl(baseUrl, "/api/auth/login");
                            okhttp3.Request loginReq = new okhttp3.Request.Builder()
                                    .url(loginUrl)
                                    .post(okhttp3.RequestBody.create(okhttp3.MediaType.parse("application/json; charset=utf-8"), loginPayload.toString()))
                                    .header("Accept", "application/json")
                                    .header("User-Agent", "MQLTV/1.0")
                                    .build();

                            try (Response loginResp = getRawClient().newCall(loginReq).execute()) {
                                String bodyStr = loginResp.body() != null ? loginResp.body().string() : "";
                                if (loginResp.isSuccessful() && !bodyStr.isEmpty()) {
                                    org.json.JSONObject json = new org.json.JSONObject(bodyStr);
                                    String newToken = json.optString("token", "");
                                    String newRefreshToken = json.optString("refreshToken", json.optString("refresh_token", ""));
                                    org.json.JSONObject userObj = json.optJSONObject("user");
                                    String displayName = userObj != null ? userObj.optString("name", "") : "";
                                    String plan = userObj != null ? userObj.optString("plan", "") : "";
                                    String expiresAt = (userObj != null && !userObj.isNull("expiresAt")) ? userObj.optString("expiresAt", "") : "";
                                    Boolean subActive = (userObj != null && userObj.has("subscriptionActive") && !userObj.isNull("subscriptionActive"))
                                            ? userObj.optBoolean("subscriptionActive", true) : null;
                                    String existingPackages = AuthPrefs.getPackagesRaw(APP_CONTEXT);

                                    if (!newToken.trim().isEmpty()) {
                                        AuthPrefs.setLogin(APP_CONTEXT, username, password, displayName, newToken, newRefreshToken, plan, existingPackages, expiresAt);
                                        if (subActive != null) {
                                            AuthPrefs.setSubscriptionActive(APP_CONTEXT, subActive);
                                        }
                                        return response.request().newBuilder()
                                                .header("Authorization", "Bearer " + newToken)
                                                .build();
                                    }
                                } else {
                                    BackendAuthError loginError = classifyBackendAuthError(loginResp.code(), bodyStr);
                                    if (loginError == BackendAuthError.INVALID_CREDENTIALS
                                            || loginError == BackendAuthError.ACCOUNT_BANNED) {
                                        Log.e(TAG, "Credentials explicitly rejected by backend (" + loginError + "). Logging out.");
                                        clearAndNavigateToLogin(APP_CONTEXT);
                                    }
                                }
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "Auto-relogin fallback failed (transient): " + e.getMessage());
                        }
                    } else if (refreshError == BackendAuthError.REFRESH_INVALID) {
                        // Refresh token tidak valid dari backend MQL-TV dan password tidak tersimpan
                        Log.e(TAG, "Refresh token invalid and no stored password available. Logging out.");
                        clearAndNavigateToLogin(APP_CONTEXT);
                    }
                }
            }
            return null;
        });

        if (Build.VERSION.SDK_INT <= 25) {
            enableTls12(builder, APP_CONTEXT);
        }

        return builder.build();
    }

    private enum BackendAuthError {
        NONE,
        SESSION_REVOKED,
        ACCOUNT_BANNED,
        REFRESH_INVALID,
        INVALID_CREDENTIALS
    }

    /**
     * Membedakan penolakan autentikasi asli dari backend MQL-TV vs respons HTML/proxy/captive portal/WAF
     * agar STB tidak pernah logout sendiri akibat halaman isolir ISP atau error jaringan sementara.
     */
    private static BackendAuthError classifyBackendAuthError(int httpCode, @Nullable String bodyStr) {
        if (httpCode != 401 && httpCode != 403) {
            return BackendAuthError.NONE;
        }
        if (bodyStr == null) return BackendAuthError.NONE;
        String trimmed = bodyStr.trim();
        if (!trimmed.startsWith("{")) {
            return BackendAuthError.NONE;
        }
        try {
            org.json.JSONObject json = new org.json.JSONObject(trimmed);
            String code = json.optString("code", "").trim().toUpperCase(java.util.Locale.US);
            String err = json.optString("error", "").trim().toLowerCase(java.util.Locale.US);

            if ("SESSION_REVOKED".equals(code)
                    || err.contains("sesi telah diakhiri")
                    || err.contains("sesi telah berakhir")) {
                return BackendAuthError.SESSION_REVOKED;
            }
            if ("ACCOUNT_BANNED".equals(code)
                    || err.contains("akun ini telah diblokir")) {
                return BackendAuthError.ACCOUNT_BANNED;
            }
            if ("INVALID_CREDENTIALS".equals(code)
                    || err.contains("email atau password salah")) {
                return BackendAuthError.INVALID_CREDENTIALS;
            }
            if ("REFRESH_INVALID".equals(code)
                    || err.contains("refresh token tidak valid")) {
                return BackendAuthError.REFRESH_INVALID;
            }
        } catch (Throwable ignored) {
        }
        return BackendAuthError.NONE;
    }

    private static void clearAndNavigateToLogin(Context context) {
        if (context == null) return;
        PresenceReporter.clearSessionAndStop(context);
        AuthPrefs.clear(context);
        LoginGuard.forceLogoutToLogin(context);
    }

    private static int responseCount(Response response) {
        int result = 1;
        while ((response = response.priorResponse()) != null) {
            result++;
        }
        return result;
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

    private static void enableTls12(OkHttpClient.Builder builder, Context context) {
        try {
            SSLContext sslContext = createLegacySslContext(context);
            X509TrustManager trustManager = null;
            if (Build.VERSION.SDK_INT <= 19) {
                try {
                    trustManager = getTrustManager(Conscrypt.newProvider(), context);
                } catch (Throwable ignored) {
                }
            }
            if (trustManager == null) {
                trustManager = getTrustManager(null, context);
            }
            if (sslContext != null && trustManager != null) {
                if (Build.VERSION.SDK_INT <= 19) {
                    builder.sslSocketFactory(new Tls12SocketFactory(sslContext.getSocketFactory()), trustManager);
                } else {
                    builder.sslSocketFactory(sslContext.getSocketFactory(), trustManager);
                }
            }

            if (Build.VERSION.SDK_INT <= 19) {
                ConnectionSpec tls12 = new ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                        .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0)
                        .build();

                builder.connectionSpecs(Arrays.asList(tls12, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT));
            }
        } catch (Exception ignored) {
            // If TLS 1.2 setup fails, fall back to default behavior.
        }
    }

    private static X509TrustManager getTrustManager(java.security.Provider provider, Context context) {
        try {
            TrustManagerFactory tmf = provider == null
                    ? TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    : TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm(), provider);
            tmf.init((KeyStore) null);
            X509TrustManager systemTm = null;
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager) {
                    systemTm = (X509TrustManager) tm;
                    break;
                }
            }

            X509TrustManager extraTm = buildExtraTrustManager(provider, context);
            X509TrustManager androidCaTm = buildAndroidCaStoreTrustManager(provider);
            if (systemTm != null && extraTm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    return Api24TrustManager.wrap(systemTm, androidCaTm, extraTm);
                }
                return new CompositeTrustManager(systemTm, androidCaTm, extraTm);
            }
            if (systemTm != null) return systemTm;
            if (androidCaTm != null) return androidCaTm;
            if (extraTm != null) return extraTm;
        } catch (Exception ignored) {
        }
        return null;
    }

    @Nullable
    private static X509TrustManager buildAndroidCaStoreTrustManager(@Nullable java.security.Provider provider) {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidCAStore");
            ks.load(null, null);
            TrustManagerFactory tmf = provider == null
                    ? TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    : TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm(), provider);
            tmf.init(ks);
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager) {
                    return (X509TrustManager) tm;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static X509TrustManager buildExtraTrustManager(java.security.Provider provider, Context context) {
        if (context == null) return null;
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);

            int index = 0;
            index = loadExtraCaFromRaw(context, cf, ks, R.raw.digicert_indihome_ca, index);
            index = loadExtraCaFromRaw(context, cf, ks, R.raw.digicert_global_root_g2, index);
            index = loadExtraCaFromRaw(context, cf, ks, R.raw.digicert_global_root_g3, index);
            index = loadExtraCaFromRaw(context, cf, ks, R.raw.isrg_root_x1, index);
            index = loadExtraCaFromRaw(context, cf, ks, R.raw.amazon_root_ca_1, index);
            index = loadExtraCaFromRaw(context, cf, ks, R.raw.starfield_services_root_g2, index);
            Log.d(TAG, "extra CA loaded count=" + index);

            TrustManagerFactory tmf = provider == null
                    ? TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    : TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm(), provider);
            tmf.init(ks);

            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager) {
                    return (X509TrustManager) tm;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "extra CA load failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return null;
    }

    private static int loadExtraCaFromRaw(Context context, CertificateFactory cf, KeyStore ks, int resId, int index) {
        if (context == null || cf == null || ks == null) return index;
        try (InputStream is = context.getResources().openRawResource(resId)) {
            for (Certificate ca : cf.generateCertificates(is)) {
                ks.setCertificateEntry("extra_ca_" + index, ca);
                index++;
            }
        } catch (Exception e) {
            Log.w(TAG, "extra CA raw=" + resId + " load failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return index;
    }

    private static X509Certificate[] mergeIssuers(X509TrustManager... managers) {
        int total = 0;
        X509Certificate[][] lists = new X509Certificate[managers.length][];
        for (int i = 0; i < managers.length; i++) {
            lists[i] = managers[i] != null ? managers[i].getAcceptedIssuers() : new X509Certificate[0];
            total += lists[i].length;
        }
        X509Certificate[] out = new X509Certificate[total];
        int offset = 0;
        for (X509Certificate[] list : lists) {
            System.arraycopy(list, 0, out, offset, list.length);
            offset += list.length;
        }
        return out;
    }

    @SuppressLint("CustomX509TrustManager")
    private static final class CompositeTrustManager implements X509TrustManager {
        private final X509TrustManager primary;
        @Nullable private final X509TrustManager fallbackSystem;
        private final X509TrustManager secondary;

        private CompositeTrustManager(X509TrustManager primary,
                                      @Nullable X509TrustManager fallbackSystem,
                                      X509TrustManager secondary) {
            this.primary = primary;
            this.fallbackSystem = fallbackSystem;
            this.secondary = secondary;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            try {
                primary.checkClientTrusted(chain, authType);
            } catch (CertificateException e) {
                if (fallbackSystem != null) {
                    try {
                        fallbackSystem.checkClientTrusted(chain, authType);
                        return;
                    } catch (CertificateException ignored) {
                    }
                }
                secondary.checkClientTrusted(chain, authType);
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            try {
                primary.checkServerTrusted(chain, authType);
            } catch (CertificateException e) {
                if (fallbackSystem != null) {
                    try {
                        fallbackSystem.checkServerTrusted(chain, authType);
                        return;
                    } catch (CertificateException ignored) {
                    }
                }
                secondary.checkServerTrusted(chain, authType);
            }
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return mergeIssuers(primary, fallbackSystem, secondary);
        }
    }

    @androidx.annotation.RequiresApi(api = Build.VERSION_CODES.N)
    private static final class Api24TrustManager {
        static X509TrustManager wrap(X509TrustManager primary,
                                     @Nullable X509TrustManager fallbackSystem,
                                     X509TrustManager secondary) {
            return new ExtendedCompositeTrustManager(primary, fallbackSystem, secondary);
        }

        @SuppressLint("CustomX509TrustManager")
        private static final class ExtendedCompositeTrustManager extends javax.net.ssl.X509ExtendedTrustManager {
            private final X509TrustManager primary;
            @Nullable private final X509TrustManager fallbackSystem;
            private final X509TrustManager secondary;

            private ExtendedCompositeTrustManager(X509TrustManager primary,
                                                  @Nullable X509TrustManager fallbackSystem,
                                                  X509TrustManager secondary) {
                this.primary = primary;
                this.fallbackSystem = fallbackSystem;
                this.secondary = secondary;
            }

            private static void checkServer(@Nullable X509TrustManager tm,
                                            X509Certificate[] chain, String authType,
                                            @Nullable java.net.Socket socket,
                                            @Nullable javax.net.ssl.SSLEngine engine) throws CertificateException {
                if (tm == null) throw new CertificateException("missing trust manager");
                if (tm instanceof javax.net.ssl.X509ExtendedTrustManager) {
                    javax.net.ssl.X509ExtendedTrustManager ext = (javax.net.ssl.X509ExtendedTrustManager) tm;
                    if (socket != null) {
                        ext.checkServerTrusted(chain, authType, socket);
                        return;
                    }
                    if (engine != null) {
                        ext.checkServerTrusted(chain, authType, engine);
                        return;
                    }
                }
                tm.checkServerTrusted(chain, authType);
            }

            private static void checkClient(@Nullable X509TrustManager tm,
                                            X509Certificate[] chain, String authType,
                                            @Nullable java.net.Socket socket,
                                            @Nullable javax.net.ssl.SSLEngine engine) throws CertificateException {
                if (tm == null) throw new CertificateException("missing trust manager");
                if (tm instanceof javax.net.ssl.X509ExtendedTrustManager) {
                    javax.net.ssl.X509ExtendedTrustManager ext = (javax.net.ssl.X509ExtendedTrustManager) tm;
                    if (socket != null) {
                        ext.checkClientTrusted(chain, authType, socket);
                        return;
                    }
                    if (engine != null) {
                        ext.checkClientTrusted(chain, authType, engine);
                        return;
                    }
                }
                tm.checkClientTrusted(chain, authType);
            }

            private void verifyServer(X509Certificate[] chain, String authType,
                                      @Nullable java.net.Socket socket,
                                      @Nullable javax.net.ssl.SSLEngine engine) throws CertificateException {
                try {
                    checkServer(primary, chain, authType, socket, engine);
                } catch (CertificateException e) {
                    if (fallbackSystem != null) {
                        try {
                            checkServer(fallbackSystem, chain, authType, socket, engine);
                            return;
                        } catch (CertificateException ignored) {
                        }
                    }
                    checkServer(secondary, chain, authType, socket, engine);
                }
            }

            private void verifyClient(X509Certificate[] chain, String authType,
                                      @Nullable java.net.Socket socket,
                                      @Nullable javax.net.ssl.SSLEngine engine) throws CertificateException {
                try {
                    checkClient(primary, chain, authType, socket, engine);
                } catch (CertificateException e) {
                    if (fallbackSystem != null) {
                        try {
                            checkClient(fallbackSystem, chain, authType, socket, engine);
                            return;
                        } catch (CertificateException ignored) {
                        }
                    }
                    checkClient(secondary, chain, authType, socket, engine);
                }
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                verifyClient(chain, authType, null, null);
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, java.net.Socket socket) throws CertificateException {
                verifyClient(chain, authType, socket, null);
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, javax.net.ssl.SSLEngine engine) throws CertificateException {
                verifyClient(chain, authType, null, engine);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                verifyServer(chain, authType, null, null);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, java.net.Socket socket) throws CertificateException {
                verifyServer(chain, authType, socket, null);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, javax.net.ssl.SSLEngine engine) throws CertificateException {
                verifyServer(chain, authType, null, engine);
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return mergeIssuers(primary, fallbackSystem, secondary);
            }
        }
    }
}
