package com.mqltv;

import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;

import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public class LoginActivity extends FragmentActivity {
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private EditText baseUrlInput;
    private EditText usernameInput;
    private EditText passwordInput;
    private Button loginBtn;
    private TextView status;

    public static final String EXTRA_AFTER_LOGIN_DEST = "afterLoginDest";
    public static final String EXTRA_AUTH_CHANGED = "authChanged";
    public static final String DEST_LIVE_TV = "live_tv";

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        normalizeTvDensity();
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_login);

        ImageView wpView = findViewById(R.id.bg_wallpaper);
        if (wpView != null) {
            Bitmap cached = LauncherWallpaper.getCachedBitmap();
            if (cached != null) {
                wpView.setImageBitmap(cached);
            } else {
                final android.content.Context appCtx = getApplicationContext();
                executor.execute(() -> {
                    final Bitmap loaded = LauncherWallpaper.tryLoad(appCtx);
                    if (loaded != null) {
                        mainHandler.post(() -> {
                            if (!isFinishing()) {
                                wpView.setImageBitmap(loaded);
                            }
                        });
                    }
                });
            }
        }

        baseUrlInput = findViewById(R.id.login_base_url);
        usernameInput = findViewById(R.id.login_username);
        passwordInput = findViewById(R.id.login_password);
        loginBtn = findViewById(R.id.login_button);
        status = findViewById(R.id.login_status);

        baseUrlInput.setText(AuthPrefs.getBaseUrl(this));
        usernameInput.setText(AuthPrefs.getUsername(this));
        passwordInput.setText(AuthPrefs.getPassword(this));

        if (loginBtn != null) {
            loginBtn.setOnClickListener(v -> doLogin());
        }

        // Focus on login button if username & password are pre-filled (TV-friendly),
        // otherwise focus on empty field.
        String u = AuthPrefs.getUsername(this);
        String p = AuthPrefs.getPassword(this);
        if (!u.isEmpty() && !p.isEmpty() && loginBtn != null) {
            loginBtn.requestFocus();
        } else if (!u.isEmpty() && passwordInput != null) {
            passwordInput.requestFocus();
        } else if (usernameInput != null) {
            usernameInput.requestFocus();
        }
    }

    @Override
    public void onBackPressed() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(i);
        finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    private void normalizeTvDensity() {
        try {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int sh = Math.min(dm.widthPixels, dm.heightPixels);
            if (sh > 0) {
                float targetDensity = sh / 540f;
                if (Math.abs(dm.density - targetDensity) > 0.05f) {
                    float scaleFactor = dm.scaledDensity / dm.density;
                    dm.density = targetDensity;
                    dm.scaledDensity = targetDensity * (scaleFactor > 0 ? scaleFactor : 1f);
                    dm.densityDpi = Math.round(targetDensity * 160f);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void setBusy(boolean busy) {
        if (loginBtn != null) loginBtn.setEnabled(!busy);
        if (baseUrlInput != null) baseUrlInput.setEnabled(!busy);
        if (usernameInput != null) usernameInput.setEnabled(!busy);
        if (passwordInput != null) passwordInput.setEnabled(!busy);
        if (status != null) status.setVisibility(View.VISIBLE);
    }

    private void setStatus(String s) {
        if (status != null) {
            status.setText(s == null ? "" : s);
            status.setVisibility(View.VISIBLE);
        }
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

    private static String normalizeBaseUrl(String input) {
        if (input == null) return "";
        String s = input.trim();
        if (s.isEmpty()) return "";

        // Enforce a URL that looks like: http(s)://host[:port]
        // This avoids common mistakes like using http://host:8088/api (which becomes /api/public/login -> 404)
        Uri u = Uri.parse(s);
        String scheme = u.getScheme();
        String host = u.getHost();
        int port = u.getPort();

        if (scheme == null || host == null) {
            // Keep original to let validation show a clear message.
            return s;
        }

        String out = scheme + "://" + host;
        if (port != -1) {
            out += ":" + port;
        } else {
            // Our backend default is 8088; without a port Android will hit :80 and often return Apache 404.
            // Only auto-append for HTTP. For HTTPS, we assume standard 443 (no port suffix).
            if ("http".equalsIgnoreCase(scheme)) {
                out += ":8088";
            }
        }
        return out;
    }

    private static boolean looksLikeValidBaseUrl(String baseUrl) {
        try {
            Uri u = Uri.parse(baseUrl);
            return u.getScheme() != null && u.getHost() != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isLocalhostBaseUrl(String baseUrl) {
        try {
            Uri u = Uri.parse(baseUrl);
            String host = u.getHost();
            if (host == null) return false;
            host = host.trim();
            return "127.0.0.1".equals(host)
                    || "localhost".equalsIgnoreCase(host)
                    || "::1".equals(host)
                    || "0.0.0.0".equals(host);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String humanizeLoginError(Throwable e, String baseUrl) {
        if (e instanceof IOException) {
            if (isLocalhostBaseUrl(baseUrl)) {
                return "Gagal konek ke server. Jangan pakai 127.0.0.1/localhost/0.0.0.0 di emulator/device. " +
                        "Pakai IP komputer server (contoh http://192.168.x.x:8088), " +
                        "atau 10.0.2.2:8088 (Android Emulator), atau 10.0.3.2:8088 (Genymotion).";
            }
            String msg = e.getMessage();
            return (msg == null || msg.trim().isEmpty()) ? "Gagal konek ke server" : msg;
        }
        String msg = e.getMessage();
        return (msg == null || msg.trim().isEmpty()) ? "Login gagal" : msg;
    }

    private void doLogin() {
        String baseUrlRaw = baseUrlInput != null ? String.valueOf(baseUrlInput.getText()).trim() : "";
        if (baseUrlRaw.isEmpty()) {
            baseUrlRaw = AuthPrefs.getBaseUrl(this);
        }
        final String baseUrl = normalizeBaseUrl(baseUrlRaw);
        final String username = usernameInput != null ? String.valueOf(usernameInput.getText()).trim() : "";
        final String password = passwordInput != null ? String.valueOf(passwordInput.getText()).trim() : "";

        if (username.isEmpty() || password.isEmpty()) {
            setStatus("Username dan password wajib diisi");
            return;
        }

        if (baseUrl.isEmpty() || !looksLikeValidBaseUrl(baseUrl)) {
            setStatus("Server Base URL tidak valid");
            return;
        }

        if (baseUrlInput != null && !baseUrl.equals(baseUrlRaw)) {
            baseUrlInput.setText(baseUrl);
        }

        AuthPrefs.setBaseUrl(this, baseUrl);
        setBusy(true);
        setStatus("Logging in...");

        executor.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("email", username);
                payload.put("password", password);

                String url = joinUrl(baseUrl, "/api/auth/login");
                Request req = new Request.Builder()
                        .url(url)
                    .post(RequestBody.create(JSON, payload.toString()))
                        .header("Accept", "application/json")
                        .header("User-Agent", "MQLTV/1.0")
                        .build();

                try (Response resp = NetworkClient.getClient().newCall(req).execute()) {
                    String body = resp.body() != null ? resp.body().string() : "";
                    if (!resp.isSuccessful()) {
                        String extra = "";
                        if (resp.code() == 404) {
                            extra = " - endpoint tidak ditemukan. Pastikan Base URL hanya host:port (tanpa /api atau /public).";
                        }
                        throw new RuntimeException("Login gagal (" + resp.code() + ")" + extra + "\nURL: " + url + (body.isEmpty() ? "" : ("\n" + body)));
                    }

                    JSONObject json = new JSONObject(body);
                    String token = json.optString("token", "");
                    String refreshToken = json.optString("refreshToken", "");

                    String serverTime = json.optString("serverTime", "");
                    long serverMs = SubscriptionGuard.parseRfc3339ToMillis(serverTime);
                    if (serverMs > 0) {
                        TimeSync.updateServerTime(serverMs);
                    }

                    JSONObject userObj = json.optJSONObject("user");
                    String displayName = userObj != null ? userObj.optString("name", "") : "";
                    String plan = userObj != null ? userObj.optString("plan", "") : "";
                    String expiresAt = (userObj != null && !userObj.isNull("expiresAt")) ? userObj.optString("expiresAt", "") : "";
                    Boolean subActive = (userObj != null && userObj.has("subscriptionActive") && !userObj.isNull("subscriptionActive"))
                            ? userObj.optBoolean("subscriptionActive", true) : null;
                    String packagesRaw = "";

                    if (token.trim().isEmpty()) {
                        throw new RuntimeException("Response login tidak valid (token kosong)");
                    }

                    android.content.Context appCtx = getApplicationContext();
                    String prevUser = AuthPrefs.getUsername(appCtx);
                    boolean switchedAccount = prevUser != null && !prevUser.trim().isEmpty()
                            && !prevUser.trim().equalsIgnoreCase(username);
                    PlaylistRepository.invalidateAll(appCtx, true);
                    if (switchedAccount) {
                        RecentChannelsStore.clear(appCtx);
                        try {
                            appCtx.getSharedPreferences(LiveTvFragment.PREFS_LIVETV_SYNC, MODE_PRIVATE)
                                    .edit().clear().apply();
                        } catch (Exception ignored) {}
                    }

                    AuthPrefs.setLogin(appCtx, username, password, displayName, token, refreshToken, plan, packagesRaw, expiresAt);
                    if (subActive != null) {
                        AuthPrefs.setSubscriptionActive(appCtx, subActive);
                    }
                    PlaylistRepository.warmUpAsync(appCtx);
                }

                mainHandler.post(() -> {
                    setStatus("Login berhasil");

                    Intent i = new Intent(LoginActivity.this, MainActivity.class);
                    i.putExtra(EXTRA_AUTH_CHANGED, true);
                    // If caller asked to go somewhere after login, keep that intent.
                    String dest = getIntent() != null ? getIntent().getStringExtra(EXTRA_AFTER_LOGIN_DEST) : null;
                    if (dest != null && !dest.trim().isEmpty()) {
                        i.putExtra(EXTRA_AFTER_LOGIN_DEST, dest);
                    }
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    startActivity(i);
                    finish();
                });
            } catch (Throwable e) {
                mainHandler.post(() -> {
                    setBusy(false);
                    setStatus(humanizeLoginError(e, baseUrl));
                });
            }
        });
    }
}
