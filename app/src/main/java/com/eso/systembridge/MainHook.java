package com.eso.systembridge;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.util.Log;
import android.view.MotionEvent;

import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;

public class MainHook extends XposedModule {

    private static final String TAG = "EsoSystemBridge";
    private static final String TARGET_TERMUX = "com.termux";
    private static final String ACTION_UNLOCK = "com.eso.systembridge.ACTION_UNLOCK";
    private static volatile WeakReference<Object> sMediatorRef = new WeakReference<>(null);
    private static final AtomicBoolean sUnlockReceiverRegistered = new AtomicBoolean(false);

    public MainHook() {
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        Log.i(TAG, "Module loaded in process: " + param.getProcessName());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage()) {
            return;
        }
        String pkg = param.getPackageName();
        ClassLoader cl = param.getClassLoader();
        Log.i(TAG, "onPackageReady: " + pkg);
        if ("android".equals(pkg)) {
            hookSystemServer(cl);
        } else if ("com.transsion.XOSLauncher".equals(pkg)) {
            hookXosLauncher(cl);
            hookQuickSwitchOnly(cl);
            hookForceStopProtection(cl, pkg);
        } else if ("com.transsion.batterylab".equals(pkg)) {
            hookBatteryLab(cl);
        } else if ("com.android.systemui".equals(pkg)) {
            hookSystemUiMediaProjection(cl);
            hookSystemUiKeyguard(cl);
        } else if ("com.google.android.permissioncontroller".equals(pkg)
                || "com.android.permissioncontroller".equals(pkg)) {
            hookPermissionController(cl);
        } else if ("com.android.vpndialogs".equals(pkg)) {
            hookVpnDialogs(cl);
        }
    }

    private static Field findFieldByType(Class<?> cls, Class<?> fieldType) {
        for (Field f : cls.getDeclaredFields()) {
            if (fieldType.equals(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private void hookXosLauncher(ClassLoader cl) {
        try {
            Class<?> m1Cls = Class.forName(
                    "com.android.quickstep.src.com.android.quickstep.util.m1", false, cl);
            Class<?> cbCls = Class.forName(
                    "com.android.quickstep.src.com.android.quickstep.util.m1$c", false, cl);
            Method buildParams = m1Cls.getDeclaredMethod("b", cbCls);

            Class<?> a6Cls = Class.forName(
                    "com.android.quickstep.src.com.android.quickstep.a6", false, cl);
            Field fTargetSet = findFieldByType(m1Cls, a6Cls);

            Class<?> targetCls = Class.forName(
                    "com.android.systemui.shared.system.RemoteAnimationTargetCompat", false, cl);
            Class<?> targetArrCls = Array.newInstance(targetCls, 0).getClass();
            Field fApps = findFieldByType(a6Cls, targetArrCls);

            if (fTargetSet == null || fApps == null) {
                Log.w(TAG, "Missing m1/a6 fields: targetSet=" + fTargetSet + " apps=" + fApps);
                return;
            }

            Field fActivityType = targetCls.getField("activityType");
            Field fTaskInfo = targetCls.getField("taskInfo");
            Field fTaskId = targetCls.getField("taskId");
            Field fIsNotInRecents = targetCls.getField("isNotInRecents");

            Class<?> spCls = Class.forName(
                    "com.android.systemui.shared.system.SyncRtSurfaceTransactionApplierCompat$SurfaceParams",
                    false, cl);
            Field fAlpha = spCls.getField("alpha");
            fAlpha.setAccessible(true);
            Field fVisible = spCls.getField("visible");
            fVisible.setAccessible(true);
            Field fFlags = spCls.getDeclaredField("flags");
            fFlags.setAccessible(true);

            hook(buildParams).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    if (result == null || !result.getClass().isArray()) {
                        return result;
                    }
                    if (!BridgePrefs.isEnabled(null, BridgePrefs.KEY_RECENTS_STEALTH, true)) {
                        return result;
                    }
                    Object self = chain.getThisObject();
                    if (self == null) {
                        return result;
                    }
                    Object a6Obj = fTargetSet.get(self);
                    if (a6Obj == null) {
                        return result;
                    }
                    Object appsArr = fApps.get(a6Obj);
                    if (appsArr == null || !appsArr.getClass().isArray()) {
                        return result;
                    }
                    int count = Math.min(Array.getLength(appsArr), Array.getLength(result));
                    int termuxTaskId = -1;
                    boolean termuxOnTop = false;
                    for (int i = 0; i < count; i++) {
                        Object target = Array.get(appsArr, i);
                        if (target == null) {
                            continue;
                        }
                        int actType = fActivityType.getInt(target);
                        if (actType == 3) {
                            continue;
                        }
                        boolean isTermux = false;
                        Object taskObj = fTaskInfo.get(target);
                        int tid = fTaskId.getInt(target);
                        boolean notInRecents = fIsNotInRecents.getBoolean(target);
                        if (taskObj instanceof ActivityManager.RunningTaskInfo) {
                            ActivityManager.RunningTaskInfo info =
                                    (ActivityManager.RunningTaskInfo) taskObj;
                            isTermux = (info.topActivity != null
                                    && TARGET_TERMUX.equals(info.topActivity.getPackageName()))
                                    || (info.baseActivity != null
                                    && TARGET_TERMUX.equals(info.baseActivity.getPackageName()));
                        } else {
                            if (termuxTaskId == -1) {
                                termuxTaskId = findTermuxTaskId();
                                termuxOnTop = termuxTaskId >= 0;
                            }
                            if (termuxOnTop && (tid == termuxTaskId || notInRecents)) {
                                isTermux = true;
                            }
                        }
                        if (isTermux) {
                            Object sp = Array.get(result, i);
                            if (sp != null) {
                                fAlpha.setFloat(sp, 0.0f);
                                fVisible.setBoolean(sp, false);
                                fFlags.setInt(sp, fFlags.getInt(sp) | 65);
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "XOSLauncher m1.b preview stealth fallback", t);
                }
                return result;
            });
            Log.i(TAG, "Hooked XOSLauncher m1.b Recents preview stealth for com.termux");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook XOSLauncher m1.b", t);
        }
    }

    private static int findTermuxTaskId() {
        try {
            Context ctx = BridgePrefs.resolveAppContext();
            if (ctx == null) {
                return -2;
            }
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return -2;
            }
            @SuppressWarnings("deprecation")
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(3);
            if (tasks != null) {
                for (ActivityManager.RunningTaskInfo t : tasks) {
                    if (t != null && ((t.topActivity != null && TARGET_TERMUX.equals(t.topActivity.getPackageName()))
                            || (t.baseActivity != null && TARGET_TERMUX.equals(t.baseActivity.getPackageName())))) {
                        return t.taskId;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return -2;
    }

    private void hookQuickSwitchOnly(ClassLoader cl) {
        try {
            Class<?> q5Cls = Class.forName(
                    "com.android.quickstep.src.com.android.quickstep.q5", false, cl);
            Method disableHoriz = q5Cls.getDeclaredMethod("W", MotionEvent.class);
            hook(disableHoriz).intercept(chain -> {
                try {
                    if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_QUICK_SWITCH_BLOCK, false)) {
                        return Boolean.TRUE;
                    }
                } catch (Throwable ignored) {}
                return chain.proceed();
            });
            Log.i(TAG, "Hooked XOSLauncher q5.W horizontal Quick-Switch toggle");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook XOSLauncher q5.W", t);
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

    private void hookSystemUiKeyguard(ClassLoader cl) {
        try {
            Class<?> kvmCls = Class.forName(
                    "com.android.systemui.keyguard.KeyguardViewMediator", false, cl);
            Method doKeyguard = kvmCls.getDeclaredMethod("doKeyguardLocked", Bundle.class);
            Method tryKeyguardDone = kvmCls.getDeclaredMethod("tryKeyguardDone");

            for (Method m : kvmCls.getDeclaredMethods()) {
                String mn = m.getName();
                if ("onStartedWakingUp".equals(mn) || mn.contains("StartedWakingUp") || "handleNotifyWakingUp".equals(mn)) {
                    hook(m).intercept(chain -> {
                        Object res = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            Context c = BridgePrefs.resolveAppContext();
                            if (self != null && c != null
                                    && BridgePrefs.isEnabled(c, BridgePrefs.KEY_WIFI_UNLOCK, false)) {
                                UserManager um = c.getSystemService(UserManager.class);
                                if (um != null && um.isUserUnlocked()
                                        && BridgePrefs.isTrustedWifiConnected(c)) {
                                    new Handler(Looper.getMainLooper()).post(() -> {
                                        try {
                                            tryKeyguardDone.invoke(self);
                                            Log.i(TAG, "WakingUp Trusted Wi-Fi unlock triggered");
                                        } catch (Throwable ignored) {}
                                    });
                                }
                            }
                        } catch (Throwable ignored) {}
                        return res;
                    });
                }
            }

            hook(doKeyguard).intercept(chain -> {
                try {
                    Object self = chain.getThisObject();
                    if (self != null) {
                        sMediatorRef = new WeakReference<>(self);
                        if (sUnlockReceiverRegistered.compareAndSet(false, true)) {
                            Context ctx = BridgePrefs.resolveAppContext();
                            if (ctx != null) {
                                Handler mainHandler = new Handler(Looper.getMainLooper());
                                BroadcastReceiver rx = new BroadcastReceiver() {
                                    @Override
                                    public void onReceive(Context c, Intent intent) {
                                        try {
                                            if (!BridgePrefs.isEnabled(c, BridgePrefs.KEY_ONDEMAND_UNLOCK, true)) {
                                                return;
                                            }
                                            Object med = sMediatorRef.get();
                                            if (med == null) {
                                                return;
                                            }
                                            mainHandler.post(() -> {
                                                try {
                                                    tryKeyguardDone.invoke(med);
                                                    Log.i(TAG, "On-demand tryKeyguardDone triggered");
                                                } catch (Throwable t) {
                                                    Log.w(TAG, "tryKeyguardDone failed", t);
                                                }
                                            });
                                        } catch (Throwable t) {
                                            Log.w(TAG, "Unlock receiver error", t);
                                        }
                                    }
                                };
                                ctx.registerReceiver(rx, new IntentFilter(ACTION_UNLOCK),
                                        "android.permission.WRITE_SECURE_SETTINGS", mainHandler,
                                        Context.RECEIVER_EXPORTED);

                                BroadcastReceiver screenOnRx = new BroadcastReceiver() {
                                    @Override
                                    public void onReceive(Context c, Intent intent) {
                                        try {
                                            if (!BridgePrefs.isEnabled(c, BridgePrefs.KEY_WIFI_UNLOCK, false)) {
                                                return;
                                            }
                                            UserManager um = c.getSystemService(UserManager.class);
                                            if (um == null || !um.isUserUnlocked()) {
                                                return;
                                            }
                                            if (!BridgePrefs.isTrustedWifiConnected(c)) {
                                                return;
                                            }
                                            Object med = sMediatorRef.get();
                                            if (med != null) {
                                                mainHandler.post(() -> {
                                                    try {
                                                        tryKeyguardDone.invoke(med);
                                                        Log.i(TAG, "Trusted Wi-Fi auto-unlock triggered");
                                                    } catch (Throwable t) {
                                                        Log.w(TAG, "Trusted Wi-Fi unlock failed", t);
                                                    }
                                                });
                                            }
                                        } catch (Throwable t) {
                                            Log.w(TAG, "ScreenOn receiver error", t);
                                        }
                                    }
                                };
                                ctx.registerReceiver(screenOnRx, new IntentFilter(Intent.ACTION_SCREEN_ON),
                                        null, mainHandler, Context.RECEIVER_EXPORTED);

                                BroadcastReceiver userUnlockedRx = new BroadcastReceiver() {
                                    @Override
                                    public void onReceive(Context c, Intent intent) {
                                        try {
                                            if (!BridgePrefs.isEnabled(c, BridgePrefs.KEY_AUTO_HOME_BOOT, true)) {
                                                return;
                                            }
                                            mainHandler.postDelayed(() -> {
                                                try {
                                                    Intent home = new Intent(Intent.ACTION_MAIN);
                                                    home.addCategory(Intent.CATEGORY_HOME);
                                                    home.setPackage(TARGET_TERMUX);
                                                    home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                                            | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                                                    c.startActivity(home);
                                                    Log.i(TAG, "Auto-Home to Eso:Launcher triggered after user unlock");
                                                } catch (Throwable t) {
                                                    Log.w(TAG, "Auto-Home startActivity failed", t);
                                                }
                                            }, 400L);
                                        } catch (Throwable t) {
                                            Log.w(TAG, "UserUnlocked receiver error", t);
                                        }
                                    }
                                };
                                ctx.registerReceiver(userUnlockedRx, new IntentFilter(Intent.ACTION_USER_UNLOCKED),
                                        null, mainHandler, Context.RECEIVER_EXPORTED);
                                Log.i(TAG, "Registered On-Demand + Trusted Wi-Fi + Auto-Home receivers");
                            }
                        }
                        Context c = BridgePrefs.resolveAppContext();
                        if (c != null && BridgePrefs.isEnabled(c, BridgePrefs.KEY_WIFI_UNLOCK, false)) {
                            PowerManager pm = c.getSystemService(PowerManager.class);
                            UserManager um = c.getSystemService(UserManager.class);
                            if (pm != null && pm.isInteractive() && um != null && um.isUserUnlocked()
                                    && BridgePrefs.isTrustedWifiConnected(c)) {
                                new Handler(Looper.getMainLooper()).post(() -> {
                                    try {
                                        tryKeyguardDone.invoke(self);
                                        Log.i(TAG, "Trusted Wi-Fi interactive auto-unlock triggered");
                                    } catch (Throwable ignored) {}
                                });
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Keyguard doKeyguardLocked hook fallback", t);
                }
                return chain.proceed();
            });
            Log.i(TAG, "Hooked SystemUI KeyguardViewMediator");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook KeyguardViewMediator", t);
        }
    }

    private void hookSystemServer(ClassLoader cl) {
        try {
            Class<?> clipCls = Class.forName(
                    "com.android.server.clipboard.ClipboardService", false, cl);
            Method clipAllowed = clipCls.getDeclaredMethod(
                    "clipboardAccessAllowed",
                    int.class, String.class, int.class, int.class, boolean.class);
            hook(clipAllowed).intercept(chain -> {
                try {
                    List<Object> args = chain.getArgs();
                    if (args != null && args.size() > 1 && isProtectedPackage(args.get(1))) {
                        if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_BG_CLIPBOARD, false)) {
                            return Boolean.TRUE;
                        }
                    }
                } catch (Throwable ignored) {}
                return chain.proceed();
            });
            Log.i(TAG, "Hooked system_server ClipboardService");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook ClipboardService", t);
        }

        try {
            Class<?> starterCls = Class.forName(
                    "com.android.server.wm.ActivityStarter", false, cl);
            for (Method m : starterCls.getDeclaredMethods()) {
                if ("shouldAbortBackgroundActivityStart".equals(m.getName())
                        && m.getParameterCount() >= 3
                        && String.class.equals(m.getParameterTypes()[2])
                        && boolean.class.equals(m.getReturnType())) {
                    hook(m).intercept(chain -> {
                        try {
                            List<Object> args = chain.getArgs();
                            if (args != null && args.size() > 2 && isProtectedPackage(args.get(2))) {
                                if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_BG_ACTIVITY_START, false)) {
                                    return Boolean.FALSE;
                                }
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    });
                    Log.i(TAG, "Hooked system_server ActivityStarter BAL");
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook ActivityStarter", t);
        }

        try {
            Class<?> activeSvcCls = Class.forName(
                    "com.android.server.am.ActiveServices", false, cl);
            Method canStartFgs = activeSvcCls.getDeclaredMethod(
                    "canStartForegroundServiceLocked",
                    int.class, int.class, String.class);
            hook(canStartFgs).intercept(chain -> {
                try {
                    List<Object> args = chain.getArgs();
                    if (args != null && args.size() > 2 && isProtectedPackage(args.get(2))) {
                        if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_BG_ACTIVITY_START, false)) {
                            return Boolean.TRUE;
                        }
                    }
                } catch (Throwable ignored) {}
                return chain.proceed();
            });
            for (Method m : activeSvcCls.getDeclaredMethods()) {
                if ("shouldAllowFgsStartForegroundNoBindingCheckLocked".equals(m.getName())
                        && m.getParameterCount() >= 4
                        && String.class.equals(m.getParameterTypes()[3])
                        && int.class.equals(m.getReturnType())) {
                    hook(m).intercept(chain -> {
                        try {
                            List<Object> args = chain.getArgs();
                            if (args != null && args.size() > 3 && isProtectedPackage(args.get(3))) {
                                if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_BG_ACTIVITY_START, false)) {
                                    return 0;
                                }
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    });
                    break;
                }
            }
            Log.i(TAG, "Hooked system_server ActiveServices FGS");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook ActiveServices", t);
        }

        try {
            Class<?> standbyCls = Class.forName(
                    "com.android.server.usage.AppStandbyController", false, cl);
            Method getBucket = standbyCls.getDeclaredMethod(
                    "getAppStandbyBucket",
                    String.class, int.class, long.class, boolean.class);
            hook(getBucket).intercept(chain -> {
                try {
                    List<Object> args = chain.getArgs();
                    if (args != null && !args.isEmpty() && isProtectedPackage(args.get(0))) {
                        if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_STANDBY_ACTIVE, true)) {
                            return 10;
                        }
                    }
                } catch (Throwable ignored) {}
                return chain.proceed();
            });
            Method isIdle = standbyCls.getDeclaredMethod(
                    "isAppIdleFiltered",
                    String.class, int.class, long.class, boolean.class);
            hook(isIdle).intercept(chain -> {
                try {
                    List<Object> args = chain.getArgs();
                    if (args != null && !args.isEmpty() && isProtectedPackage(args.get(0))) {
                        if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_STANDBY_ACTIVE, true)) {
                            return Boolean.FALSE;
                        }
                    }
                } catch (Throwable ignored) {}
                return chain.proceed();
            });
            Log.i(TAG, "Hooked system_server AppStandbyController");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook AppStandbyController", t);
        }

        try {
            Class<?> a11yCls = Class.forName(
                    "com.android.server.accessibility.AccessibilityManagerService", false, cl);
            Method getEnabled = a11yCls.getDeclaredMethod(
                    "getEnabledAccessibilityServiceList", int.class, int.class);
            hook(getEnabled).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    int callingUid = Binder.getCallingUid();
                    if (callingUid < Process.FIRST_APPLICATION_UID) {
                        return result;
                    }
                    Context ctx = BridgePrefs.resolveAppContext();
                    if (ctx == null || !BridgePrefs.isEnabled(ctx, BridgePrefs.KEY_HIDE_ACCESSIBILITY, false)) {
                        return result;
                    }
                    PackageManager pm = ctx.getPackageManager();
                    if (pm != null) {
                        String[] pkgs = pm.getPackagesForUid(callingUid);
                        if (pkgs != null) {
                            for (String p : pkgs) {
                                if (p != null && (TARGET_TERMUX.equals(p)
                                        || p.startsWith("com.eso.")
                                        || p.startsWith("com.android.")
                                        || p.startsWith("com.transsion."))) {
                                    return result;
                                }
                            }
                        }
                    }
                    if (result instanceof List<?>) {
                        List<?> orig = (List<?>) result;
                        List<Object> filtered = new ArrayList<>(orig.size());
                        for (Object item : orig) {
                            if (item instanceof AccessibilityServiceInfo) {
                                String id = ((AccessibilityServiceInfo) item).getId();
                                if (id != null && id.startsWith(TARGET_TERMUX + "/")) {
                                    continue;
                                }
                            }
                            filtered.add(item);
                        }
                        return filtered;
                    }
                } catch (Throwable ignored) {}
                return result;
            });
            Log.i(TAG, "Hooked system_server AccessibilityManagerService");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook AccessibilityManagerService", t);
        }
    }

    private void hookVpnDialogs(ClassLoader cl) {
        try {
            Class<?> actCls = Class.forName("com.android.vpndialogs.ConfirmDialog", false, cl);
            Method onCreate = actCls.getDeclaredMethod("onCreate", Bundle.class);
            hook(onCreate).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Activity act = (Activity) chain.getThisObject();
                    if (act == null || act.isFinishing()) {
                        return result;
                    }
                    if (!BridgePrefs.isEnabled(act, BridgePrefs.KEY_AUTO_VPN_DIALOG, false)) {
                        return result;
                    }
                    if (act instanceof DialogInterface.OnClickListener) {
                        ((DialogInterface.OnClickListener) act).onClick(
                                null, DialogInterface.BUTTON_POSITIVE);
                        if (!act.isFinishing()) {
                            act.finish();
                        }
                        Log.i(TAG, "Auto-allowed VpnDialogs ConfirmDialog");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "VpnDialogs auto-allow fallback", t);
                }
                return result;
            });
            Log.i(TAG, "Hooked VpnDialogs ConfirmDialog");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to hook VpnDialogs", t);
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
