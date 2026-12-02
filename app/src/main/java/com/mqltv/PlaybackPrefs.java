package com.mqltv;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

public final class PlaybackPrefs {
    private PlaybackPrefs() {}

    // External player (MX Player)
    public static final String PREFS_EXTERNAL_PLAYER = "mqltv_settings";
    public static final String PREF_USE_MX_PLAYER = "use_mx_player";

    public static final String PREF_PLAYER_MODE = "pref_player_mode";
    public static final int PLAYER_MODE_AUTO = 0;
    // Media3 ExoPlayer
    public static final int PLAYER_MODE_EXO = 1;
    public static final int PLAYER_MODE_VLC = 2;
    // Native Android MediaPlayer (Stagefright/OMX on older devices)
    public static final int PLAYER_MODE_NATIVE = 4;

    public static final String PREF_VLC_USE_TEXTURE = "pref_vlc_use_texture";
    public static final String PREF_VLC_HW_DECODER = "pref_vlc_hw_decoder"; // 0=auto, 1=on, 2=off, 3=hw+
    public static final String PREF_VLC_VOUT = "pref_vlc_vout"; // 0=auto, 1=android_display, 2=android_surface, 3=gles2
    public static final int VLC_HW_AUTO = 0;
    public static final int VLC_HW_ON = 1;
    public static final int VLC_HW_OFF = 2;
    public static final int VLC_HW_PLUS = 3;

    public static final int VLC_VOUT_AUTO = 0;
    public static final int VLC_VOUT_ANDROID_DISPLAY = 1;
    public static final int VLC_VOUT_ANDROID_SURFACE = 2;
    public static final int VLC_VOUT_GLES2 = 3;

    public static final String PREF_EXO_LIMIT_480P = "pref_exo_limit_480p";
    /** Vision+ adaptive video cap (see {@link PlayerQualityHelper}). */
    public static final String PREF_VISION_VIDEO_QUALITY = "pref_vision_video_quality";
    public static final String PREF_VLC_NETWORK_CACHING = "pref_vlc_network_caching"; // in ms: 1500/3000/5000/10000
    public static final String PREF_VLC_DEINTERLACE = "pref_vlc_deinterlace";
    public static final String PREF_EXO_DEINTERLACE = "pref_exo_deinterlace";
    public static final int EXO_DEINTERLACE_AUTO = 0;
    public static final int EXO_DEINTERLACE_ADAPTIVE = 1;
    public static final int EXO_DEINTERLACE_FULL = 2;
    public static final int EXO_DEINTERLACE_OFF = 3;
    public static final String PREF_VLC_HW_IMPL = "pref_vlc_hw_impl"; // 0=auto, 1=mediacodec, 2=mediacodec_ndk
    public static final String PREF_VLC_HW_FORCE_ONLY = "pref_vlc_hw_force_only";

    /** Video scale on TV (Fit / Fill / Zoom / forced aspect). */
    public static final String PREF_VIDEO_DISPLAY = "pref_video_display";
    public static final int VIDEO_DISPLAY_FIT = 0;
    public static final int VIDEO_DISPLAY_FILL = 1;
    public static final int VIDEO_DISPLAY_ZOOM = 2;
    public static final int VIDEO_DISPLAY_16_9 = 3;
    public static final int VIDEO_DISPLAY_4_3 = 4;

    private static SharedPreferences sp(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
    }

    private static SharedPreferences spExternalPlayer(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_EXTERNAL_PLAYER, Context.MODE_PRIVATE);
    }

    public static boolean isUseMxPlayer(Context context) {
        return spExternalPlayer(context).getBoolean(PREF_USE_MX_PLAYER, false);
    }

    public static void setUseMxPlayer(Context context, boolean enabled) {
        spExternalPlayer(context).edit().putBoolean(PREF_USE_MX_PLAYER, enabled).apply();
    }

    public static int getPlayerMode(Context context) {
        int mode = sp(context).getInt(PREF_PLAYER_MODE, PLAYER_MODE_AUTO);
        // Former "Exo legacy" mode (3) — removed; treat as Auto.
        if (mode == 3) return PLAYER_MODE_AUTO;
        return mode;
    }

    public static void setPlayerMode(Context context, int mode) {
        sp(context).edit().putInt(PREF_PLAYER_MODE, mode).apply();
    }

    public static boolean isVlcUseTexture(Context context) {
        return sp(context).getBoolean(PREF_VLC_USE_TEXTURE, false);
    }

    public static void setVlcUseTexture(Context context, boolean useTexture) {
        sp(context).edit().putBoolean(PREF_VLC_USE_TEXTURE, useTexture).apply();
    }

    public static int getVlcHwDecoderMode(Context context) {
        return sp(context).getInt(PREF_VLC_HW_DECODER, VLC_HW_ON);
    }

    public static void setVlcHwDecoderMode(Context context, int mode) {
        sp(context).edit().putInt(PREF_VLC_HW_DECODER, mode).apply();
    }

    public static int getVlcVout(Context context) {
        return sp(context).getInt(PREF_VLC_VOUT, VLC_VOUT_AUTO);
    }

    public static void setVlcVout(Context context, int vout) {
        sp(context).edit().putInt(PREF_VLC_VOUT, vout).apply();
    }

    public static boolean isExoLimit480p(Context context) {
        return sp(context).getBoolean(PREF_EXO_LIMIT_480P, android.os.Build.VERSION.SDK_INT <= 19);
    }

    public static void setExoLimit480p(Context context, boolean enabled) {
        sp(context).edit().putBoolean(PREF_EXO_LIMIT_480P, enabled).apply();
    }

    public static int getVisionVideoQuality(Context context) {
        int def = android.os.Build.VERSION.SDK_INT <= 19
                ? PlayerQualityHelper.QUALITY_480
                : PlayerQualityHelper.QUALITY_AUTO;
        return sp(context).getInt(PREF_VISION_VIDEO_QUALITY, def);
    }

    public static void setVisionVideoQuality(Context context, int quality) {
        sp(context).edit().putInt(PREF_VISION_VIDEO_QUALITY, quality).apply();
    }

    public static boolean hasCustomVlcNetworkCaching(Context context) {
        return sp(context).contains(PREF_VLC_NETWORK_CACHING);
    }

    public static int getVlcNetworkCaching(Context context) {
        return sp(context).getInt(PREF_VLC_NETWORK_CACHING, 1500);
    }

    public static void setVlcNetworkCaching(Context context, int cachingMs) {
        sp(context).edit().putInt(PREF_VLC_NETWORK_CACHING, cachingMs).apply();
    }

    public static void resetVlcNetworkCaching(Context context) {
        sp(context).edit().remove(PREF_VLC_NETWORK_CACHING).apply();
    }

    public static boolean isVlcDeinterlaceEnabled(Context context) {
        // EC6108V8 (Hi3719C, Android 4.2) already enables 5-field hardware VPSS DEI in OMX;
        // B760H with PPFramework (disableppfw=0) also deinterlaces natively in OMX + HWC 0x103.
        boolean def = DeviceQuirks.isHuaweiEc6108v9()
                || (DeviceQuirks.isZteB760H() && !DeviceQuirks.hasMtkHardwareDeinterlace());
        return sp(context).getBoolean(PREF_VLC_DEINTERLACE, def);
    }

    public static void setVlcDeinterlaceEnabled(Context context, boolean enabled) {
        sp(context).edit().putBoolean(PREF_VLC_DEINTERLACE, enabled).apply();
    }

    public static void resetVlcDeinterlace(Context context) {
        sp(context).edit().remove(PREF_VLC_DEINTERLACE).apply();
    }

    public static int getExoDeinterlaceMode(Context context) {
        return sp(context).getInt(PREF_EXO_DEINTERLACE, EXO_DEINTERLACE_AUTO);
    }

    public static void setExoDeinterlaceMode(Context context, int mode) {
        sp(context).edit().putInt(PREF_EXO_DEINTERLACE, mode).apply();
    }

    public static boolean shouldUseExoGpuDeinterlace(Context context, boolean isWidevineDrm) {
        if (isWidevineDrm) return false;
        int mode = getExoDeinterlaceMode(context);
        if (mode == EXO_DEINTERLACE_OFF) return false;
        if (mode == EXO_DEINTERLACE_ADAPTIVE || mode == EXO_DEINTERLACE_FULL) return true;
        // EC6108V8 (Hi3719C / Android 4.2 API 17 / Mali-400 without HWC) already routes OMX through
        // hardware VPSS0000 5-field DEI; extra GL pass overloads Mali-400. Keep AUTO off on API <= 17 / V8.
        if (DeviceQuirks.isHuaweiEc6108v8() || android.os.Build.VERSION.SDK_INT <= 17) {
            return false;
        }
        // B760H with PPFramework enabled (mtk.omxvdec.disableppfw=0) already runs
        // 3-field motion-adaptive deinterlacing in OMX and renders via HWC 0x103 overlay.
        if (DeviceQuirks.hasMtkHardwareDeinterlace()) {
            return false;
        }
        // AUTO: enable on Android 4.3-4.4 (e.g. EC6108V9 / B760H) whose MediaCodec OMX bypasses VPSS DEI
        return android.os.Build.VERSION.SDK_INT <= 19
                || DeviceQuirks.isHuaweiEc6108v9()
                || DeviceQuirks.isZteB760H();
    }

    public static final int VLC_HW_IMPL_AUTO = 0;
    public static final int VLC_HW_IMPL_MEDIACODEC = 1;
    public static final int VLC_HW_IMPL_MEDIACODEC_NDK = 2;

    public static int getVlcHwDecoderImpl(Context context) {
        return sp(context).getInt(PREF_VLC_HW_IMPL, VLC_HW_IMPL_AUTO);
    }

    public static void setVlcHwDecoderImpl(Context context, int impl) {
        sp(context).edit().putInt(PREF_VLC_HW_IMPL, impl).apply();
    }

    public static boolean isVlcHwForceOnly(Context context) {
        return sp(context).getBoolean(PREF_VLC_HW_FORCE_ONLY, false);
    }

    public static void setVlcHwForceOnly(Context context, boolean forceOnly) {
        sp(context).edit().putBoolean(PREF_VLC_HW_FORCE_ONLY, forceOnly).apply();
    }

    public static int getVideoDisplayMode(Context context) {
        return sp(context).getInt(PREF_VIDEO_DISPLAY, VIDEO_DISPLAY_FIT);
    }

    public static void setVideoDisplayMode(Context context, int mode) {
        sp(context).edit().putInt(PREF_VIDEO_DISPLAY, mode).apply();
    }

    public static final String PREF_AUDIO_CHANNEL_MODE = "pref_audio_channel_mode";

    // Linux input-event-codes.h raw scancodes for STB L/R / Audio / Language buttons
    private static final int SCANCODE_KEY_LANGUAGE = 368;
    private static final int SCANCODE_KEY_AUDIO = 392;

    // Vendor STB keycodes (Huawei HiSilicon EC6108V8/V9 & ZTE B760H/B860H IPTV L/R keys)
    private static final int KEYCODE_HUAWEI_SOUND_CHANNEL = 1108;
    private static final int KEYCODE_HUAWEI_AUDIO_TRACK = 1109;
    private static final int KEYCODE_ZTE_LR = 1187;

    public static int getAudioChannelMode(Context context) {
        return sp(context).getInt(PREF_AUDIO_CHANNEL_MODE, ChannelMixerAudioProcessor.MODE_STEREO);
    }

    public static void setAudioChannelMode(Context context, int mode) {
        sp(context).edit().putInt(PREF_AUDIO_CHANNEL_MODE, mode).apply();
    }

    public static int nextAudioChannelMode(int currentMode) {
        if (currentMode == ChannelMixerAudioProcessor.MODE_STEREO) {
            return ChannelMixerAudioProcessor.MODE_LEFT_ONLY;
        }
        if (currentMode == ChannelMixerAudioProcessor.MODE_LEFT_ONLY) {
            return ChannelMixerAudioProcessor.MODE_RIGHT_ONLY;
        }
        return ChannelMixerAudioProcessor.MODE_STEREO;
    }

    public static String getAudioChannelModeLabel(int mode) {
        if (mode == ChannelMixerAudioProcessor.MODE_LEFT_ONLY) {
            return "Audio: Kiri (Bahasa Indonesia)";
        }
        if (mode == ChannelMixerAudioProcessor.MODE_RIGHT_ONLY) {
            return "Audio: Kanan (Bahasa Inggris / Original)";
        }
        return "Audio: Stereo (Semua Bunyi)";
    }

    /**
     * Detects the physical "L/R" (Left/Right Audio / Audio Track) button across Android TV,
     * ZTE B760H/B860H (aml_keypad.kl / fb04), Huawei EC6108V8/V9, and Fiberhome STB remotes.
     */
    public static boolean isAudioLrKey(android.view.KeyEvent event) {
        if (event == null) return false;
        int scanCode = event.getScanCode();
        if (scanCode == SCANCODE_KEY_AUDIO || scanCode == SCANCODE_KEY_LANGUAGE) {
            return true;
        }
        switch (event.getKeyCode()) {
            case android.view.KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK:
            case android.view.KeyEvent.KEYCODE_TV_AUDIO_DESCRIPTION:
            case android.view.KeyEvent.KEYCODE_LANGUAGE_SWITCH:
            case android.view.KeyEvent.KEYCODE_SWITCH_CHARSET:
            case android.view.KeyEvent.KEYCODE_MUSIC:
            case android.view.KeyEvent.KEYCODE_F9:
            case android.view.KeyEvent.KEYCODE_F10:
            case android.view.KeyEvent.KEYCODE_PROG_RED:
            case android.view.KeyEvent.KEYCODE_MENU:
            case KEYCODE_HUAWEI_SOUND_CHANNEL:
            case KEYCODE_HUAWEI_AUDIO_TRACK:
            case KEYCODE_ZTE_LR:
                return true;
            default:
                return false;
        }
    }

    public static final String PREF_IDLE_TIMEOUT_HOURS = "pref_idle_timeout_hours";
    public static final int IDLE_TIMEOUT_OFF = 0;
    public static final int IDLE_TIMEOUT_1_MIN = -1; // 1 Minute (testing)
    public static final int IDLE_TIMEOUT_1_HOUR = 1;
    public static final int IDLE_TIMEOUT_2_HOURS = 2; // Default
    public static final int IDLE_TIMEOUT_3_HOURS = 3;
    public static final int IDLE_TIMEOUT_4_HOURS = 4;

    public static int getIdleTimeoutHours(Context context) {
        return sp(context).getInt(PREF_IDLE_TIMEOUT_HOURS, IDLE_TIMEOUT_2_HOURS);
    }

    public static void setIdleTimeoutHours(Context context, int hours) {
        sp(context).edit().putInt(PREF_IDLE_TIMEOUT_HOURS, hours).apply();
    }

    public static long getIdleTimeoutMillis(Context context) {
        int val = getIdleTimeoutHours(context);
        if (val == IDLE_TIMEOUT_OFF) return 0;
        if (val == IDLE_TIMEOUT_1_MIN) return 60_000L; // 60 seconds
        return val * 3_600_000L;
    }

    public static boolean isIdleTimeoutEnabled(Context context) {
        return getIdleTimeoutHours(context) != IDLE_TIMEOUT_OFF;
    }
}
