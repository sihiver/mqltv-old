package com.mqltv;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.text.TextUtils;

import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Call;

public final class PlayerIntents {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    @Nullable private static volatile Call activeLaunchCall = null;

    private PlayerIntents() {}

    public static final int PLAYER_MODE_AUTO = PlaybackPrefs.PLAYER_MODE_AUTO;
    public static final int PLAYER_MODE_EXO = PlaybackPrefs.PLAYER_MODE_EXO;
    public static final int PLAYER_MODE_VLC = PlaybackPrefs.PLAYER_MODE_VLC;
    public static final int PLAYER_MODE_NATIVE = PlaybackPrefs.PLAYER_MODE_NATIVE;

    public static void launchPlayer(Context context, Channel channel) {
        launchPlayer(context, channel, null);
    }

    public static void launchPlayer(Context context, Channel channel, Runnable onLaunched) {
        launchPlayer(context, channel, onLaunched, null);
    }

    public static void launchPlayer(Context context, Channel channel,
                                    @Nullable Runnable onLaunched, @Nullable Runnable onFailed) {
        if (channel == null || context == null) {
            if (onFailed != null) MAIN_HANDLER.post(onFailed);
            return;
        }
        SubscriptionGuard.rememberLastLaunchedChannel(channel);

        StreamInfoCache.Entry cached = StreamInfoCache.get(channel.getId());
        if (cached != null) {
            if (DrmCapabilities.isDashClearKeyUnsupportedOnThisDevice(cached.meta, cached.streamUrl)) {
                MAIN_HANDLER.post(() -> {
                    Toast.makeText(context, DrmCapabilities.getDashClearKeyUnsupportedMessage(), Toast.LENGTH_LONG).show();
                    if (onFailed != null) onFailed.run();
                });
                return;
            }
            MAIN_HANDLER.post(() -> dispatchPlayIntent(context, channel, cached.streamUrl, cached.meta, onLaunched));
            return;
        }

        Call prev = activeLaunchCall;
        if (prev != null) {
            try { prev.cancel(); } catch (Exception ignored) {}
        }

        EXECUTOR.execute(() -> {
            Call call = ChannelStreamResolver.newStreamCall(context, channel.getId());
            activeLaunchCall = call;
            ChannelStreamResolver.Result result = ChannelStreamResolver.executeStreamCall(channel.getId(), call);
            if (result.canceled) {
                if (onFailed != null) MAIN_HANDLER.post(onFailed);
                return;
            }
            if (!result.success) {
                if (result.subscriptionExpired) {
                    MAIN_HANDLER.post(() -> {
                        SubscriptionGuard.showExpired(context, channel);
                        if (onFailed != null) onFailed.run();
                    });
                } else {
                    MAIN_HANDLER.post(() -> {
                        Toast.makeText(context, result.errorMessage, Toast.LENGTH_LONG).show();
                        if (onFailed != null) onFailed.run();
                    });
                }
                return;
            }

            if (DrmCapabilities.isDashClearKeyUnsupportedOnThisDevice(result.meta, result.streamUrl)) {
                MAIN_HANDLER.post(() -> {
                    Toast.makeText(context, DrmCapabilities.getDashClearKeyUnsupportedMessage(), Toast.LENGTH_LONG).show();
                    if (onFailed != null) onFailed.run();
                });
                return;
            }

            MAIN_HANDLER.post(() -> dispatchPlayIntent(context, channel, result.streamUrl, result.meta, onLaunched));
        });
    }

    public static boolean isRadioChannel(@Nullable Channel channel) {
        return channel != null
                && channel.getGroupTitle() != null
                && channel.getGroupTitle().toLowerCase(java.util.Locale.US).contains("radio");
    }

    public static Intent createRadioPlayIntent(Context context, Channel channel, String streamUrl,
                                               @Nullable ChannelPlaybackMeta meta) {
        Intent intent = new Intent(context, RadioPlayerActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (channel != null) {
            intent.putExtra(Constants.EXTRA_CHANNEL_ID, channel.getId());
            intent.putExtra(Constants.EXTRA_TITLE, channel.getTitle());
            intent.putExtra(Constants.EXTRA_LOGO, channel.getLogoUrl());
        }
        intent.putExtra(Constants.EXTRA_URL, streamUrl);
        ChannelPlaybackMeta.putOrClearInIntent(intent, meta);
        return intent;
    }

    private static void dispatchPlayIntent(Context context, Channel channel, String streamUrl,
                                           @Nullable ChannelPlaybackMeta meta, @Nullable Runnable onLaunched) {
        Intent intent;
        if (isRadioChannel(channel)) {
            intent = createRadioPlayIntent(context, channel, streamUrl, meta);
        } else {
            intent = createPreferredPlayIntent(context, channel.getId(), channel.getTitle(), streamUrl, meta);
        }

        intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        boolean isInternal = intent.getComponent() != null
                && context.getPackageName().equals(intent.getComponent().getPackageName());
        if (!isInternal) {
            PresenceReporter.startExternalPlayback(context, channel.getTitle(), streamUrl);
        }
        context.startActivity(intent);
        if (context instanceof Activity) {
            ((Activity) context).overridePendingTransition(0, 0);
        }
        if (onLaunched != null) onLaunched.run();
    }

    public static Intent createPlayIntent(Context context, int id, String title, String url) {
        return createPlayIntent(context, id, title, url, null);
    }

    public static Intent createPlayIntent(Context context, int id, String title, String url,
                                          ChannelPlaybackMeta meta) {
        Class<?> target = getTargetPlayerActivity(context, meta, url);
        Intent intent = new Intent(context, target);
        intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        intent.putExtra(Constants.EXTRA_CHANNEL_ID, id);
        intent.putExtra(Constants.EXTRA_TITLE, title);
        intent.putExtra(Constants.EXTRA_URL, url);
        if (meta != null) {
            meta.putInIntent(intent);
        }
        return intent;
    }

    // Removed createPreferredPlayIntent(Context, Channel) to force usage of launchPlayer

    /**
     * Creates a play intent that respects the "Putar di MX Player" setting.
     * Falls back to the internal player if MX Player isn't installed.
     */
    public static Intent createPreferredPlayIntent(Context context, int id, String title, String url,
                                                   @Nullable ChannelPlaybackMeta meta) {
        if (PlaybackPrefs.isUseMxPlayer(context)) {
            // DRM channels (ClearKey / Widevine) cannot be decrypted by external players like MX Player
            if (meta != null && meta.requiresExoDrm()) {
                MAIN_HANDLER.post(() -> Toast.makeText(context,
                        "Channel terenkripsi DRM, otomatis diputar di player internal",
                        Toast.LENGTH_SHORT).show());
                return createPlayIntent(context, id, title, url, meta);
            }
            Intent mx = createMxPlayIntent(context, title, url, meta);
            if (mx != null) return mx;
        }
        return createPlayIntent(context, id, title, url, meta);
    }

    @SuppressLint("QueryPermissionsNeeded")
    private static Intent createMxPlayIntent(Context context, String title, String url,
                                             @Nullable ChannelPlaybackMeta meta) {
        if (url == null) return null;

        String mime = "video/*";
        String u = url.toLowerCase();
        if (u.contains(".m3u8")) mime = "application/x-mpegURL";
        else if (u.contains(".mpd")) mime = "application/dash+xml";

        Intent base = new Intent(Intent.ACTION_VIEW);
        base.setDataAndType(Uri.parse(url), mime);
        base.putExtra(Intent.EXTRA_TITLE, title);
        base.putExtra("title", title);

        // Pass headers to external player (MX Player supports "headers" string array)
        if (meta != null && !TextUtils.isEmpty(meta.getHeaderIptvJson())) {
            Map<String, String> headersMap = VisionPlusPlayback.parseHeaderJson(meta.getHeaderIptvJson());
            if (headersMap != null && !headersMap.isEmpty()) {
                List<String> hList = new ArrayList<>();
                for (Map.Entry<String, String> entry : headersMap.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        hList.add(entry.getKey());
                        hList.add(entry.getValue());
                        if ("User-Agent".equalsIgnoreCase(entry.getKey())) {
                            base.putExtra("user_agent", entry.getValue());
                            base.putExtra("User-Agent", entry.getValue());
                        } else if ("Referer".equalsIgnoreCase(entry.getKey())) {
                            base.putExtra("referer", entry.getValue());
                            base.putExtra("Referer", entry.getValue());
                        }
                    }
                }
                base.putExtra("headers", hList.toArray(new String[0]));
            }
        }

        if (!(context instanceof Activity)) {
            base.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }

        PackageManager pm = context.getPackageManager();
        String[] packages = new String[] {
                "com.mxtech.videoplayer.ad",
                "com.mxtech.videoplayer.pro",
                "com.mxtech.videoplayer.tv",
                "com.mxtech.videoplayer",
                "org.videolan.vlc",
                "com.brouken.player",
        };

        for (String pkg : packages) {
            Intent i = new Intent(base);
            i.setPackage(pkg);
            if (i.resolveActivity(pm) != null) return i;
        }

        // Generic fallback to any installed external player except MQLTV
        Intent generic = new Intent(base);
        List<ResolveInfo> resolves = pm.queryIntentActivities(generic, 0);
        if (resolves != null) {
            for (ResolveInfo ri : resolves) {
                if (ri.activityInfo != null && !context.getPackageName().equals(ri.activityInfo.packageName)) {
                    generic.setClassName(ri.activityInfo.packageName, ri.activityInfo.name);
                    return generic;
                }
            }
        }

        return null;
    }

    public static Class<?> getTargetPlayerActivity(Context context) {
        return getTargetPlayerActivity(context, null);
    }

    public static Class<?> getTargetPlayerActivity(Context context, ChannelPlaybackMeta meta) {
        return getTargetPlayerActivity(context, meta, null);
    }

    public static Class<?> getTargetPlayerActivity(Context context,
                                                   @Nullable ChannelPlaybackMeta meta,
                                                   @Nullable String streamUrl) {
        // Vision+ JSON: DRM requires Media3.
        if (meta != null && meta.requiresExoDrm()) {
            return PlayerActivity.class;
        }

        boolean isDash = (meta != null && meta.preferDashSource(streamUrl))
                || (streamUrl != null && streamUrl.toLowerCase(java.util.Locale.US).contains(".mpd"));

        int mode = PlaybackPrefs.getPlayerMode(context);
        if (mode == PlaybackPrefs.PLAYER_MODE_VLC) return VlcPlayerActivity.class;
        if (mode == PlaybackPrefs.PLAYER_MODE_EXO) return PlayerActivity.class;
        if (mode == PlaybackPrefs.PLAYER_MODE_NATIVE) {
            return isDash ? PlayerActivity.class : NativePlayerActivity.class;
        }

        // AUTO mode on legacy STBs where hardware Stagefright/HiMediaPlayer outperforms Media3 PAFF TS:
        // HTTPS & WiFi streams are transparently tunnelled via LocalStreamProxy (OkHttp + Conscrypt)
        // so EC6108V8 / B760H keep smooth Native hardware decoding without ExoPlayer frame drops.
        if (!isDash && android.os.Build.VERSION.SDK_INT <= 19
                && (DeviceQuirks.isHuaweiEc6108v8() || DeviceQuirks.isZteB760H())) {
            return NativePlayerActivity.class;
        }

        return PlayerActivity.class;
    }

    public static int getPlayerMode(Context context) {
        return PlaybackPrefs.getPlayerMode(context);
    }

    public static void setPlayerMode(Context context, int mode) {
        PlaybackPrefs.setPlayerMode(context, mode);
    }
}
