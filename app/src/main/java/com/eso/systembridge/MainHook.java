package com.eso.systembridge;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import io.github.libxposed.api.XposedModule;

public class MainHook extends XposedModule {

    private static final String TAG = "EsoSystemBridge";
    private static final String TARGET_TERMUX = "com.termux";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        ClassLoader cl = param.getClassLoader();
        if ("com.transsion.XOSLauncher".equals(pkg)) {
            hookXosLauncher(cl);
            hookForceStopProtection(cl, pkg);
        } else if ("com.transsion.batterylab".equals(pkg)) {
            hookBatteryLab(cl);
        } else if ("com.android.systemui".equals(pkg)) {
            hookSystemUiMediaProjection(cl);
        } else if ("com.google.android.permissioncontroller".equals(pkg)
                || "com.android.permissioncontroller".equals(pkg)) {
            hookPermissionController(cl);
        }
    }

    private void hookXosLauncher(ClassLoader cl) {
        try {
            Class<?> deviceStateCls = Class.forName(
                    "com.android.quickstep.src.com.android.quickstep.q5", false, cl);
            for (Method m : deviceStateCls.getDeclaredMethods()) {
                if ("O".equals(m.getName())
                        && m.getParameterCount() == 1
                        && ActivityManager.RunningTaskInfo.class.isAssignableFrom(m.getParameterTypes()[0])
                        && m.getReturnType() == boolean.class) {
                    hook(m).intercept(chain -> {
                        try {
                            if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_QUICK_SWITCH_BLOCK, false)) {
                                return Boolean.TRUE;
                            }
                            List<Object> args = chain.getArgs();
                            if (args != null && !args.isEmpty()
                                    && args.get(0) instanceof ActivityManager.RunningTaskInfo) {
                                ActivityManager.RunningTaskInfo task =
                                        (ActivityManager.RunningTaskInfo) args.get(0);
                                if (task.topActivity != null
                                        && TARGET_TERMUX.equals(task.topActivity.getPackageName())
                                        && BridgePrefs.isEnabled(null, BridgePrefs.KEY_RECENTS_STEALTH, true)) {
                                    return Boolean.TRUE;
                                }
                            }
                        } catch (Throwable t) {
                            log(Log.WARN, TAG, "XOSLauncher O() guard fallback", t);
                        }
                        return chain.proceed();
                    });
                }
            }
            log(Log.INFO, TAG, "Hooked XOSLauncher Recents stealth for com.termux");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook XOSLauncher", t);
        }
    }

    private void hookSystemUiMediaProjection(ClassLoader cl) {
        try {
            Class<?> actCls = Class.forName(
                    "com.android.systemui.media.MediaProjectionPermissionActivity", false, cl);
            Method onCreate = actCls.getDeclaredMethod("onCreate", Bundle.class);
            hook(onCreate).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Activity act = (Activity) chain.getThisObject();
                    if (act == null || act.isFinishing()) {
                        return result;
                    }
                    if (!BridgePrefs.isEnabled(act, BridgePrefs.KEY_AUTO_MEDIA_PROJECTION, true)) {
                        return result;
                    }
                    String callingPkg = act.getCallingPackage();
                    if (!TARGET_TERMUX.equals(callingPkg)) {
                        return result;
                    }
                    Field fDialog = actCls.getField("mDialog");
                    Object dialogObj = fDialog.get(act);
                    if (dialogObj instanceof AlertDialog) {
                        ((AlertDialog) dialogObj).dismiss();
                    }
                    Field fUid = actCls.getField("mUid");
                    int uid = fUid.getInt(act);
                    Method getIntent = actCls.getMethod("getMediaProjectionIntent", int.class, String.class);
                    Intent projIntent = (Intent) getIntent.invoke(act, uid, TARGET_TERMUX);
                    if (projIntent != null) {
                        act.setResult(Activity.RESULT_OK, projIntent);
                        act.finish();
                        log(Log.INFO, TAG, "Auto-allowed MediaProjection for com.termux");
                    }
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "MediaProjection auto-allow fallback", t);
                }
                return result;
            });
            log(Log.INFO, TAG, "Hooked SystemUI MediaProjectionPermissionActivity");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook MediaProjectionPermissionActivity", t);
        }
    }

    private void hookPermissionController(ClassLoader cl) {
        try {
            Class<?> actCls = Class.forName(
                    "com.android.permissioncontroller.permission.ui.GrantPermissionsActivity", false, cl);
            Method onCreate = actCls.getDeclaredMethod("onCreate", Bundle.class);
            hook(onCreate).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Activity act = (Activity) chain.getThisObject();
                    if (act == null || act.isFinishing()) {
                        return result;
                    }
                    if (!BridgePrefs.isEnabled(act, BridgePrefs.KEY_AUTO_PERMISSIONS, true)) {
                        return result;
                    }
                    Field fTarget = actCls.getDeclaredField("mTargetPackage");
                    fTarget.setAccessible(true);
                    Object targetPkg = fTarget.get(act);
                    if (!TARGET_TERMUX.equals(targetPkg)) {
                        return result;
                    }
                    Field fOrig = actCls.getDeclaredField("mOriginalRequestedPermissions");
                    fOrig.setAccessible(true);
                    String[] perms = (String[]) fOrig.get(act);
                    Field fPm = actCls.getDeclaredField("mPackageManager");
                    fPm.setAccessible(true);
                    PackageManager pm = (PackageManager) fPm.get(act);
                    if (pm != null && perms != null && perms.length > 0) {
                        Method grantMethod = pm.getClass().getMethod(
                                "grantRuntimePermission", String.class, String.class, UserHandle.class);
                        UserHandle user = Process.myUserHandle();
                        for (String perm : perms) {
                            if (perm != null && !perm.isEmpty()) {
                                try {
                                    grantMethod.invoke(pm, TARGET_TERMUX, perm, user);
                                } catch (Throwable ignored) {}
                            }
                        }
                        Method setResultAndFinish = actCls.getDeclaredMethod("setResultAndFinish");
                        setResultAndFinish.setAccessible(true);
                        setResultAndFinish.invoke(act);
                        log(Log.INFO, TAG, "Auto-granted " + perms.length + " runtime perms for com.termux");
                    }
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "PermissionController auto-grant fallback", t);
                }
                return result;
            });
            log(Log.INFO, TAG, "Hooked PermissionController GrantPermissionsActivity");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook GrantPermissionsActivity", t);
        }
    }

    private static boolean isProtectedPackage(Object arg) {
        if (!(arg instanceof String)) {
            return false;
        }
        String pkg = (String) arg;
        return TARGET_TERMUX.equals(pkg) || pkg.startsWith("com.eso.");
    }

    private void hookBatteryLab(ClassLoader cl) {
        hookForceStopProtection(cl, "com.transsion.batterylab");
        try {
            Class<?> tranAmCls = Class.forName(
                    "com.transsion.hubsdk.api.app.TranActivityManager", false, cl);
            Method forceStop = tranAmCls.getDeclaredMethod("forceStopPackage", String.class);
            hook(forceStop).intercept(chain -> {
                List<Object> args = chain.getArgs();
                if (args != null && !args.isEmpty()
                        && isProtectedPackage(args.get(0))
                        && BridgePrefs.isEnabled(null, BridgePrefs.KEY_ANTI_KILL, true)) {
                    log(Log.INFO, TAG, "Blocked BatteryLab TranActivityManager.forceStopPackage for " + args.get(0));
                    return null;
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Hooked BatteryLab TranActivityManager anti-kill");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "BatteryLab TranActivityManager hook skipped", t);
        }
    }

    private void hookForceStopProtection(ClassLoader cl, String hostPkg) {
        try {
            for (String methodName : new String[]{"forceStopPackage", "killBackgroundProcesses"}) {
                try {
                    Method m = ActivityManager.class.getDeclaredMethod(methodName, String.class);
                    hook(m).intercept(chain -> {
                        List<Object> args = chain.getArgs();
                        if (args != null && !args.isEmpty()
                                && isProtectedPackage(args.get(0))
                                && BridgePrefs.isEnabled(null, BridgePrefs.KEY_ANTI_KILL, true)) {
                            log(Log.INFO, TAG, "Blocked " + hostPkg + " " + methodName + " for " + args.get(0));
                            return null;
                        }
                        return chain.proceed();
                    });
                } catch (NoSuchMethodException ignored) {}
            }
            log(Log.INFO, TAG, "Hooked ActivityManager anti-kill in " + hostPkg);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed ActivityManager anti-kill in " + hostPkg, t);
        }
    }
}
