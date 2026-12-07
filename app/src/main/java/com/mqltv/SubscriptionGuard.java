package com.mqltv;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Client-side subscription expiry guard backed by server `subscriptionActive` flag
 * and NTP/HTTP-synced server clock ({@link TimeSync}).
 * Also remembers the channel the user attempted to watch so {@link ExpiredActivity}
 * can automatically play it as soon as the subscription is renewed.
 */
public final class SubscriptionGuard {
    public static final String EXTRA_RESUME_CHANNEL_ID = "extra_resume_channel_id";
    public static final String EXTRA_RESUME_CHANNEL_TITLE = "extra_resume_channel_title";
    public static final String EXTRA_RESUME_CHANNEL_GROUP = "extra_resume_channel_group";
    public static final String EXTRA_RESUME_CHANNEL_LOGO = "extra_resume_channel_logo";

    @Nullable
    private static volatile Channel sPendingChannel;
    @Nullable
    private static volatile Channel sLastLaunchedChannel;

    private SubscriptionGuard() {}

    public static void rememberLastLaunchedChannel(@Nullable Channel channel) {
        if (channel != null && channel.getId() > 0) {
            sLastLaunchedChannel = channel;
        }
    }

    public static void clearPendingChannel() {
        sPendingChannel = null;
    }

    @Nullable
    public static Channel consumePendingChannel(@Nullable Intent intent) {
        Channel pending = sPendingChannel;
        sPendingChannel = null;
        if (pending != null && pending.getId() > 0) {
            return pending;
        }
        if (intent != null) {
            int id = intent.getIntExtra(EXTRA_RESUME_CHANNEL_ID, 0);
            if (id > 0) {
                String title = intent.getStringExtra(EXTRA_RESUME_CHANNEL_TITLE);
                String group = intent.getStringExtra(EXTRA_RESUME_CHANNEL_GROUP);
                String logo = intent.getStringExtra(EXTRA_RESUME_CHANNEL_LOGO);
                return new Channel(
                        id,
                        title != null ? title : "",
                        group != null ? group : "",
                        logo != null ? logo : "",
                        true,
                        0
                );
            }
        }
        return null;
    }

    public static boolean isExpired(Context context) {
        if (context == null) return false;

        Boolean subActive = AuthPrefs.getSubscriptionActive(context);
        if (Boolean.FALSE.equals(subActive)) {
            return true;
        }

        String expiresAt = AuthPrefs.getExpiresAt(context);
        if (expiresAt == null) return false;
        expiresAt = expiresAt.trim();
        if (expiresAt.isEmpty() || "null".equalsIgnoreCase(expiresAt)) {
            return false;
        }

        long expMs = parseRfc3339ToMillis(expiresAt);
        if (expMs <= 0) return false;
        return TimeSync.currentTimeMillis() > expMs;
    }

    public static boolean ensureNotExpired(Context context) {
        return ensureNotExpired(context, null);
    }

    /**
     * Returns true if user can proceed. If expired, remembers {@code targetChannel},
     * navigates to ExpiredActivity, and returns false.
     */
    public static boolean ensureNotExpired(Context context, @Nullable Channel targetChannel) {
        if (!isExpired(context)) return true;
        showExpired(context, targetChannel);
        return false;
    }

    public static void showExpired(Context context) {
        showExpired(context, sLastLaunchedChannel);
    }

    public static void showExpired(Context context, @Nullable Channel targetChannel) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final Channel channelToResume = (targetChannel != null && targetChannel.getId() > 0)
                ? targetChannel
                : sLastLaunchedChannel;
        if (channelToResume != null && channelToResume.getId() > 0) {
            sPendingChannel = channelToResume;
        }

        AuthPrefs.setSubscriptionActive(app, Boolean.FALSE);
        new Handler(Looper.getMainLooper()).post(() -> {
            Intent i = new Intent(app, ExpiredActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (channelToResume != null && channelToResume.getId() > 0) {
                i.putExtra(EXTRA_RESUME_CHANNEL_ID, channelToResume.getId());
                i.putExtra(EXTRA_RESUME_CHANNEL_TITLE, channelToResume.getTitle());
                i.putExtra(EXTRA_RESUME_CHANNEL_GROUP, channelToResume.getGroupTitle());
                i.putExtra(EXTRA_RESUME_CHANNEL_LOGO, channelToResume.getLogoUrl());
            }
            app.startActivity(i);
        });
    }

    static long parseRfc3339ToMillis(String input) {
        if (input == null) return -1;
        String s = input.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return -1;

        if (s.endsWith("Z")) {
            s = s.substring(0, s.length() - 1) + "+0000";
        } else {
            int len = s.length();
            if (len >= 6) {
                char sign = s.charAt(len - 6);
                if ((sign == '+' || sign == '-') && s.charAt(len - 3) == ':') {
                    s = s.substring(0, len - 3) + s.substring(len - 2);
                }
            }
        }

        Date d = tryParse(s, "yyyy-MM-dd'T'HH:mm:ss.SSSZ");
        if (d == null) d = tryParse(s, "yyyy-MM-dd'T'HH:mm:ssZ");
        return d != null ? d.getTime() : -1;
    }

    private static Date tryParse(String s, String pattern) {
        try {
            SimpleDateFormat fmt = new SimpleDateFormat(pattern, Locale.US);
            fmt.setLenient(false);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            return fmt.parse(s);
        } catch (ParseException ignored) {
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
