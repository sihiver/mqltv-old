package com.mqltv;

import android.os.Build;

import java.util.Locale;

public final class DeviceQuirks {
    private DeviceQuirks() {}

    public static boolean isHuaweiEc6108v8() {
        final String model = Build.MODEL != null ? Build.MODEL.toUpperCase(Locale.US) : "";
        final String device = Build.DEVICE != null ? Build.DEVICE.toUpperCase(Locale.US) : "";
        return model.contains("EC6108V8") || device.contains("HI3719");
    }

    public static boolean isHuaweiEc6108v9() {
        if (isHuaweiEc6108v8()) return false;

        String model = Build.MODEL;
        String manufacturer = Build.MANUFACTURER;

        if (model == null) return false;

        String m = model.toUpperCase(Locale.US);
        boolean modelMatch = m.contains("EC6108V9") || m.contains("EC6108");
        if (!modelMatch) return false;

        if (manufacturer == null) return true;
        return manufacturer.toLowerCase(Locale.US).contains("huawei");
    }

    public static boolean isZteB760H() {
        final String manufacturer = android.os.Build.MANUFACTURER;
        final String model = android.os.Build.MODEL;
        final String device = android.os.Build.DEVICE;

        final String m = manufacturer != null ? manufacturer.toUpperCase(java.util.Locale.US) : "";
        final String mo = model != null ? model.toUpperCase(java.util.Locale.US) : "";
        final String d = device != null ? device.toUpperCase(java.util.Locale.US) : "";

        if (!m.contains("ZTE")) return false;
        return mo.contains("B760") || d.contains("B760");
    }

    /**
     * KitKat (API <= 19) TV devices include legacy window/Leanback top insets.
     */
    public static boolean hasLegacyTopInset() {
        return Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT;
    }
}
