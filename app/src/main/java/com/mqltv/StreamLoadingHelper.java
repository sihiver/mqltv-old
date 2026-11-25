package com.mqltv;

import android.net.Uri;
import android.os.Handler;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Controls the player buffering spinner so internet streams show loading feedback
 * while local/LAN streams preserve instant satellite-style playback without a spinner.
 */
public final class StreamLoadingHelper {

    public static final long DEFAULT_SHOW_DELAY_MS = 400L;

    private final Handler handler;
    @Nullable private final View loadingView;
    private boolean internetStream;

    private final Runnable showRunnable = new Runnable() {
        @Override
        public void run() {
            if (loadingView != null && internetStream) {
                loadingView.setVisibility(View.VISIBLE);
            }
        }
    };

    public StreamLoadingHelper(@NonNull Handler handler, @Nullable View loadingView) {
        this.handler = handler;
        this.loadingView = loadingView;
    }

    public void setStreamUrl(@Nullable String url) {
        this.internetStream = !isLocalUrl(url);
        if (!this.internetStream) {
            hideNow();
        }
    }

    public boolean isInternetStream() {
        return internetStream;
    }

    public void scheduleShow() {
        scheduleShow(DEFAULT_SHOW_DELAY_MS);
    }

    public void scheduleShow(long delayMs) {
        if (loadingView == null || !internetStream) {
            hideNow();
            return;
        }
        if (loadingView.getVisibility() == View.VISIBLE) {
            return;
        }
        handler.removeCallbacks(showRunnable);
        if (delayMs <= 0L) {
            loadingView.setVisibility(View.VISIBLE);
        } else {
            handler.postDelayed(showRunnable, delayMs);
        }
    }

    public void hideNow() {
        handler.removeCallbacks(showRunnable);
        if (loadingView != null && loadingView.getVisibility() != View.GONE) {
            loadingView.setVisibility(View.GONE);
        }
    }

    /** Returns true for file/local/LAN URLs and false for public internet stream URLs. */
    public static boolean isLocalUrl(@Nullable String rawUrl) {
        if (TextUtils.isEmpty(rawUrl)) return true;
        Uri uri;
        try {
            uri = Uri.parse(rawUrl.trim());
        } catch (Exception e) {
            return false;
        }

        String scheme = uri.getScheme();
        if (scheme != null) {
            String s = scheme.toLowerCase(Locale.US);
            if ("file".equals(s) || "content".equals(s) || "android.resource".equals(s)) {
                return true;
            }
        }

        String host = uri.getHost();
        if (TextUtils.isEmpty(host)) {
            return true;
        }
        String h = host.trim().toLowerCase(Locale.US);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if ("localhost".equals(h) || "::1".equals(h) || "127.0.0.1".equals(h)
                || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home")
                || h.endsWith(".internal") || !h.contains(".")) {
            return true;
        }

        return isPrivateIpv4(h);
    }

    private static boolean isPrivateIpv4(String host) {
        String[] parts = host.split("\\.");
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) return false;
            try {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return false;
                octets[i] = v;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        int a = octets[0];
        int b = octets[1];
        return a == 10
                || a == 127
                || (a == 192 && b == 168)
                || (a == 169 && b == 254)
                || (a == 172 && b >= 16 && b <= 31);
    }
}

