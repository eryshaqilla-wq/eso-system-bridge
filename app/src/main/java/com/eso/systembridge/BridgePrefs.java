package com.eso.systembridge;

import android.content.Context;
import android.provider.Settings;

import java.lang.reflect.Method;

public final class BridgePrefs {

    public static final String KEY_RECENTS_STEALTH = "eso_recents_stealth";
    public static final String KEY_QUICK_SWITCH_BLOCK = "eso_quick_switch_block";
    public static final String KEY_AUTO_MEDIA_PROJECTION = "eso_auto_mediaprojection";
    public static final String KEY_AUTO_PERMISSIONS = "eso_auto_permissions";
    public static final String KEY_ANTI_KILL = "eso_anti_kill";
    public static final String KEY_ONDEMAND_UNLOCK = "eso_ondemand_unlock";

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
}
