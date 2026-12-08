package com.eso.systembridge;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.provider.Settings;

import java.lang.reflect.Method;

public final class BridgePrefs {

    public static final String KEY_RECENTS_STEALTH = "eso_recents_stealth";
    public static final String KEY_QUICK_SWITCH_BLOCK = "eso_quick_switch_block";
    public static final String KEY_AUTO_MEDIA_PROJECTION = "eso_auto_mediaprojection";
    public static final String KEY_AUTO_PERMISSIONS = "eso_auto_permissions";
    public static final String KEY_ANTI_KILL = "eso_anti_kill";
    public static final String KEY_ONDEMAND_UNLOCK = "eso_ondemand_unlock";
    public static final String KEY_WIFI_UNLOCK = "eso_wifi_unlock";
    public static final String KEY_TRUSTED_WIFI_SSIDS = "eso_trusted_wifi_ssids";
    public static final String KEY_AUTO_HOME_BOOT = "eso_auto_home_boot";
    public static final String KEY_BG_CLIPBOARD = "eso_bg_clipboard";
    public static final String KEY_BG_ACTIVITY_START = "eso_bg_activity_start";
    public static final String KEY_PHANTOM_IMMUNITY = "eso_phantom_immunity";
    public static final String KEY_A11Y_SELF_HEAL = "eso_a11y_self_heal";
    public static final String KEY_NOTIF_STREAM = "eso_notif_stream";
    public static final String KEY_VD_TRUSTED_AUDIO = "eso_vd_trusted_audio";

    private BridgePrefs() {}

    public static Context resolveAppContext() {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Method currentApp = atCls.getDeclaredMethod("currentApplication");
            Object app = currentApp.invoke(null);
            if (app instanceof Context) {
                return (Context) app;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static boolean isEnabled(Context ctx, String key, boolean defaultValue) {
        Context target = ctx != null ? ctx : resolveAppContext();
        if (target == null) {
            return defaultValue;
        }
        try {
            int def = defaultValue ? 1 : 0;
            return Settings.Global.getInt(target.getContentResolver(), key, def) == 1;
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    public static boolean setEnabled(Context ctx, String key, boolean enabled) {
        int val = enabled ? 1 : 0;
        if (ctx != null) {
            try {
                if (Settings.Global.putInt(ctx.getContentResolver(), key, val)) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        try {
            Process p = Runtime.getRuntime().exec(
                    new String[]{"su", "-c", "settings put global " + key + " " + val});
            return p.waitFor() == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String getString(Context ctx, String key, String defaultValue) {
        Context target = ctx != null ? ctx : resolveAppContext();
        if (target == null) {
            return defaultValue;
        }
        try {
            String val = Settings.Global.getString(target.getContentResolver(), key);
            return val != null ? val : defaultValue;
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    public static boolean setString(Context ctx, String key, String value) {
        String safe = value != null ? value.trim() : "";
        if (ctx != null) {
            try {
                if (Settings.Global.putString(ctx.getContentResolver(), key, safe)) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        try {
            String escaped = safe.replace("'", "'\\''");
            Process p = Runtime.getRuntime().exec(
                    new String[]{"su", "-c", "settings put global " + key + " '" + escaped + "'"});
            return p.waitFor() == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String getCurrentWifiSsid(Context ctx) {
        Context target = ctx != null ? ctx : resolveAppContext();
        if (target == null) {
            return "";
        }
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) target.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        Object ti = caps.getTransportInfo();
                        if (ti instanceof WifiInfo) {
                            String s = cleanSsid(((WifiInfo) ti).getSSID());
                            if (!s.isEmpty()) {
                                return s;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            WifiManager wm = (WifiManager) target.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                @SuppressWarnings("deprecation")
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    return cleanSsid(info.getSSID());
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String cleanSsid(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
            s = s.substring(1, s.length() - 1);
        }
        if ("<unknown ssid>".equalsIgnoreCase(s)) {
            return "";
        }
        return s;
    }

    public static boolean isTrustedWifiConnected(Context ctx) {
        String configured = getString(ctx, KEY_TRUSTED_WIFI_SSIDS, "");
        if (configured.isEmpty()) {
            return false;
        }
        String current = getCurrentWifiSsid(ctx);
        if (current.isEmpty()) {
            return false;
        }
        for (String part : configured.split(",")) {
            String candidate = part.trim();
            if (!candidate.isEmpty() && candidate.equals(current)) {
                return true;
            }
        }
        return false;
    }
}
