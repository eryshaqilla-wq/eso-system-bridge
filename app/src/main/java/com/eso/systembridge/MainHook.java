package com.eso.systembridge;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;

import org.json.JSONObject;

import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;

public class MainHook extends XposedModule {

    private static final String TAG = "EsoSystemBridge";
    private static final String TARGET_TERMUX = "com.termux";
    private static final String ACTION_UNLOCK = "com.eso.systembridge.ACTION_UNLOCK";
    private static final String NOTIF_STREAM_SOCKET = "eso_notif_stream";
    private static final int VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 << 10;
    private static volatile WeakReference<Object> sMediatorRef = new WeakReference<>(null);
    private static final AtomicBoolean sUnlockReceiverRegistered = new AtomicBoolean(false);
    private static final ExecutorService sNotifExecutor = Executors.newSingleThreadExecutor();
    private static volatile String sLastNotifDedup = "";
    private static volatile long sLastNotifAt = 0L;
    private static final Set<ComponentName> sProtectedA11yComponents =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<String> sHeadlessVdNames =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<Integer> sHeadlessVdUids =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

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

        hookPhantomAndFreezerImmunity(cl);
        hookAccessibilitySelfHealing(cl);
        hookNotificationStream(cl);
        hookVirtualDisplayAndAudio(cl);
    }

    private static String extractProcessOrPkgName(Object record) {
        if (record == null) {
            return null;
        }
        if (record instanceof String) {
            return (String) record;
        }
        Class<?> cls = record.getClass();
        for (String fieldName : new String[]{"processName", "mPackageName", "packageName"}) {
            try {
                Field f = cls.getDeclaredField(fieldName);
                f.setAccessible(true);
                Object v = f.get(record);
                if (v instanceof String) {
                    return (String) v;
                }
            } catch (Throwable ignored) {}
        }
        try {
            Field fInfo = cls.getDeclaredField("info");
            fInfo.setAccessible(true);
            Object info = fInfo.get(record);
            if (info != null) {
                Field fPkg = info.getClass().getField("packageName");
                Object v = fPkg.get(info);
                if (v instanceof String) {
                    return (String) v;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isProtectedProcessOrPkg(Object obj) {
        String name = extractProcessOrPkgName(obj);
        if (name == null) {
            return false;
        }
        return name.equals(TARGET_TERMUX)
                || name.startsWith(TARGET_TERMUX + ":")
                || name.startsWith("com.eso.");
    }

    private void hookPhantomAndFreezerImmunity(ClassLoader cl) {
        // 1. PhantomProcessList (Android 12+)
        try {
            Class<?> pplCls = Class.forName(
                    "com.android.server.am.PhantomProcessList", false, cl);
            for (Method m : pplCls.getDeclaredMethods()) {
                String name = m.getName();
                if ("killPhantomProcessGroupLocked".equals(name)
                        && m.getParameterCount() >= 1) {
                    hook(m).intercept(chain -> {
                        try {
                            List<Object> args = chain.getArgs();
                            if (args != null && !args.isEmpty()
                                    && BridgePrefs.isEnabled(null, BridgePrefs.KEY_PHANTOM_IMMUNITY, true)) {
                                for (Object arg : args) {
                                    if (isProtectedProcessOrPkg(arg)) {
                                        Log.i(TAG, "Blocked PhantomProcess kill for protected process");
                                        return null;
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    });
                }
            }
            Log.i(TAG, "Hooked system_server PhantomProcessList");
        } catch (Throwable t) {
            Log.w(TAG, "PhantomProcessList hook skipped", t);
        }

        // 2. CachedAppOptimizer (cgroup freezer)
        try {
            Class<?> optCls = Class.forName(
                    "com.android.server.am.CachedAppOptimizer", false, cl);
            for (Method m : optCls.getDeclaredMethods()) {
                String name = m.getName();
                if ((name.startsWith("freezeAppAsync") || "freezeAppLocked".equals(name))
                        && m.getParameterCount() >= 1) {
                    hook(m).intercept(chain -> {
                        try {
                            List<Object> args = chain.getArgs();
                            if (args != null && !args.isEmpty()
                                    && isProtectedProcessOrPkg(args.get(0))
                                    && BridgePrefs.isEnabled(null, BridgePrefs.KEY_PHANTOM_IMMUNITY, true)) {
                                return null;
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    });
                }
            }
            Log.i(TAG, "Hooked system_server CachedAppOptimizer");
        } catch (Throwable t) {
            Log.w(TAG, "CachedAppOptimizer hook skipped", t);
        }

        // 3. AppStandbyController
        try {
            Class<?> standbyCls = Class.forName(
                    "com.android.server.usage.AppStandbyController", false, cl);
            for (Method m : standbyCls.getDeclaredMethods()) {
                if ("getAppStandbyBucket".equals(m.getName())
                        && m.getParameterCount() >= 1
                        && String.class.equals(m.getParameterTypes()[0])
                        && int.class.equals(m.getReturnType())) {
                    hook(m).intercept(chain -> {
                        try {
                            List<Object> args = chain.getArgs();
                            if (args != null && !args.isEmpty()
                                    && isProtectedPackage(args.get(0))
                                    && BridgePrefs.isEnabled(null, BridgePrefs.KEY_PHANTOM_IMMUNITY, true)) {
                                return UsageStatsManager.STANDBY_BUCKET_ACTIVE;
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    });
                } else if ("setAppStandbyBucket".equals(m.getName())
                        && m.getParameterCount() >= 3
                        && String.class.equals(m.getParameterTypes()[0])) {
                    hook(m).intercept(chain -> {
                        try {
                            List<Object> args = chain.getArgs();
                            if (args != null && args.size() > 2
                                    && isProtectedPackage(args.get(0))
                                    && args.get(2) instanceof Integer
                                    && (Integer) args.get(2) > UsageStatsManager.STANDBY_BUCKET_ACTIVE
                                    && BridgePrefs.isEnabled(null, BridgePrefs.KEY_PHANTOM_IMMUNITY, true)) {
                                return null;
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    });
                }
            }
            Log.i(TAG, "Hooked system_server AppStandbyController");
        } catch (Throwable t) {
            Log.w(TAG, "AppStandbyController hook skipped", t);
        }
    }

    private void hookAccessibilitySelfHealing(ClassLoader cl) {
        try {
            Class<?> a11yCls = Class.forName(
                    "com.android.server.accessibility.AccessibilityManagerService", false, cl);
            for (Method m : a11yCls.getDeclaredMethods()) {
                if ("persistComponentNamesToSettingLocked".equals(m.getName())
                        && m.getParameterCount() >= 2
                        && String.class.equals(m.getParameterTypes()[0])
                        && Set.class.isAssignableFrom(m.getParameterTypes()[1])) {
                    hook(m).intercept(chain -> {
                        try {
                            List<Object> args = chain.getArgs();
                            if (args != null && args.size() >= 2
                                    && Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES.equals(args.get(0))
                                    && args.get(1) instanceof Set
                                    && BridgePrefs.isEnabled(null, BridgePrefs.KEY_A11Y_SELF_HEAL, true)) {
                                @SuppressWarnings("unchecked")
                                Set<ComponentName> current = (Set<ComponentName>) args.get(1);
                                for (ComponentName cn : current) {
                                    if (cn != null && isProtectedPackage(cn.getPackageName())) {
                                        sProtectedA11yComponents.add(cn);
                                    }
                                }
                                // Only self-heal when system internal (SYSTEM_UID) drops it silently
                                if (Binder.getCallingUid() == Process.SYSTEM_UID
                                        && !sProtectedA11yComponents.isEmpty()) {
                                    for (ComponentName saved : sProtectedA11yComponents) {
                                        if (!current.contains(saved)) {
                                            current.add(saved);
                                            Log.i(TAG, "Self-healed accessibility service: " + saved.flattenToShortString());
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    });
                    Log.i(TAG, "Hooked system_server AccessibilityManagerService");
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "AccessibilityManagerService hook skipped", t);
        }
    }

    private void hookNotificationStream(ClassLoader cl) {
        try {
            Class<?> nmsCls = Class.forName(
                    "com.android.server.notification.NotificationManagerService", false, cl);
            int hookedCount = 0;
            for (Method m : nmsCls.getDeclaredMethods()) {
                if ("enqueueNotificationInternal".equals(m.getName())
                        && m.getParameterCount() >= 7) {
                    hook(m).intercept(chain -> {
                        try {
                            if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_NOTIF_STREAM, true)) {
                                List<Object> args = chain.getArgs();
                                String pkg = args.get(0) instanceof String ? (String) args.get(0) : "";
                                String tag = "";
                                int id = 0;
                                Notification notif = null;
                                for (int i = 0; i < args.size(); i++) {
                                    Object arg = args.get(i);
                                    if (arg instanceof Notification) {
                                        notif = (Notification) arg;
                                    } else if (i >= 3 && i <= 5 && arg instanceof String && tag.isEmpty()) {
                                        tag = (String) arg;
                                    } else if (i >= 4 && i <= 6 && arg instanceof Integer && id == 0) {
                                        id = (Integer) arg;
                                    }
                                }
                                if (notif != null) {
                                    emitNotificationAsync(pkg, tag, id, notif);
                                }
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    });
                    hookedCount++;
                }
            }
            Log.i(TAG, "Hooked system_server NotificationManagerService overloads=" + hookedCount);
        } catch (Throwable t) {
            Log.w(TAG, "NotificationManagerService hook skipped", t);
        }
    }

    private static void emitNotificationAsync(String pkg, String tag, int id, Notification notif) {
        final Bundle extras = notif.extras;
        final String title = extras != null && extras.getCharSequence(Notification.EXTRA_TITLE) != null
                ? extras.getCharSequence(Notification.EXTRA_TITLE).toString() : "";
        final String text = extras != null && extras.getCharSequence(Notification.EXTRA_TEXT) != null
                ? extras.getCharSequence(Notification.EXTRA_TEXT).toString() : "";
        final String bigText = extras != null && extras.getCharSequence(Notification.EXTRA_BIG_TEXT) != null
                ? extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString() : "";
        final long when = notif.when > 0 ? notif.when : System.currentTimeMillis();

        final String dedupKey = pkg + "|" + id + "|" + title + "|" + text;
        final long now = System.currentTimeMillis();
        if (dedupKey.equals(sLastNotifDedup) && (now - sLastNotifAt) < 80L) {
            return;
        }
        sLastNotifDedup = dedupKey;
        sLastNotifAt = now;

        sNotifExecutor.execute(() -> {
            try (LocalSocket sock = new LocalSocket()) {
                sock.connect(new LocalSocketAddress(NOTIF_STREAM_SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
                sock.setSoTimeout(150);
                JSONObject obj = new JSONObject();
                obj.put("pkg", pkg);
                obj.put("tag", tag);
                obj.put("id", id);
                obj.put("title", title);
                obj.put("text", text);
                obj.put("big_text", bigText);
                obj.put("when", when);
                byte[] bytes = (obj.toString() + "\n").getBytes(StandardCharsets.UTF_8);
                OutputStream os = sock.getOutputStream();
                os.write(bytes);
                os.flush();
            } catch (Throwable t) {
                String msg = t.getMessage();
                if (msg != null && !msg.contains("Connection refused") && !msg.contains("ECONNREFUSED")) {
                    Log.w(TAG, "notif stream connect err: " + msg);
                }
            }
        });
    }

    private void hookVirtualDisplayAndAudio(ClassLoader cl) {
        try {
            Class<?> vdaCls = Class.forName(
                    "com.android.server.display.VirtualDisplayAdapter", false, cl);
            for (Method m : vdaCls.getDeclaredMethods()) {
                if ("createVirtualDisplayLocked".equals(m.getName())) {
                    hook(m).intercept(chain -> {
                        try {
                            if (BridgePrefs.isEnabled(null, BridgePrefs.KEY_VD_TRUSTED_AUDIO, true)) {
                                List<Object> args = chain.getArgs();
                                if (args != null) {
                                    int ownerUid = -1;
                                    String pkg = null;
                                    String vdName = null;
                                    for (int i = 0; i < args.size(); i++) {
                                        Object a = args.get(i);
                                        if (a instanceof Integer && ownerUid == -1 && (Integer) a > 1000) {
                                            ownerUid = (Integer) a;
                                        } else if (a instanceof String) {
                                            String s = (String) a;
                                            if (pkg == null) {
                                                pkg = s;
                                            } else if (vdName == null) {
                                                vdName = s;
                                            }
                                        } else if (a != null && "android.hardware.display.VirtualDisplayConfig".equals(a.getClass().getName())) {
                                            try {
                                                Method getName = a.getClass().getMethod("getName");
                                                vdName = (String) getName.invoke(a);
                                                Field fFlags = a.getClass().getDeclaredField("mFlags");
                                                fFlags.setAccessible(true);
                                                int flags = fFlags.getInt(a);
                                                if (isEsoVirtualDisplay(vdName, pkg)) {
                                                    fFlags.setInt(a, flags | VIRTUAL_DISPLAY_FLAG_TRUSTED);
                                                    trackHeadlessVd(vdName, ownerUid);
                                                }
                                            } catch (Throwable ignored) {}
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                        return chain.proceed();
                    });
                    Log.i(TAG, "Hooked system_server VirtualDisplayAdapter");
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "VirtualDisplayAdapter hook skipped", t);
        }

        try {
            Class<?> pamCls = Class.forName(
                    "com.android.server.audio.PlaybackActivityMonitor", false, cl);
            for (Method m : pamCls.getDeclaredMethods()) {
                if ("playerEvent".equals(m.getName()) && m.getParameterCount() >= 4) {
                    hook(m).intercept(chain -> {
                        Object res = chain.proceed();
                        try {
                            if (!sHeadlessVdUids.isEmpty()
                                    && BridgePrefs.isEnabled(null, BridgePrefs.KEY_VD_TRUSTED_AUDIO, true)) {
                                List<Object> args = chain.getArgs();
                                int piid = args.get(0) instanceof Integer ? (Integer) args.get(0) : -1;
                                int binderUid = args.get(2) instanceof Integer ? (Integer) args.get(2) : -1;
                                if (piid > 0 && sHeadlessVdUids.contains(binderUid)) {
                                    mutePlayerByPiid(chain.getThisObject(), piid);
                                }
                            }
                        } catch (Throwable ignored) {}
                        return res;
                    });
                    Log.i(TAG, "Hooked system_server PlaybackActivityMonitor");
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "PlaybackActivityMonitor hook skipped", t);
        }
    }

    private static boolean isEsoVirtualDisplay(String vdName, String ownerPkg) {
        if (vdName == null) {
            return false;
        }
        if (vdName.startsWith("FusionVD_") || vdName.startsWith("EsoVD_")) {
            return true;
        }
        return isProtectedPackage(ownerPkg) && vdName.toLowerCase().contains("fusion");
    }

    private static void trackHeadlessVd(String vdName, int ownerUid) {
        if (vdName != null && vdName.toLowerCase().contains("headless")) {
            sHeadlessVdNames.add(vdName);
            if (ownerUid > 0) {
                sHeadlessVdUids.add(ownerUid);
            }
        }
    }

    private static void mutePlayerByPiid(Object pam, int piid) {
        try {
            Field fPlayers = pam.getClass().getDeclaredField("mPlayers");
            fPlayers.setAccessible(true);
            Object mapObj = fPlayers.get(pam);
            if (mapObj instanceof java.util.Map) {
                Object apc = ((java.util.Map<?, ?>) mapObj).get(piid);
                if (apc != null) {
                    Method getPlayerProxy = apc.getClass().getMethod("getPlayerProxy");
                    Object proxy = getPlayerProxy.invoke(apc);
                    if (proxy != null) {
                        Method setVolume = proxy.getClass().getMethod("setVolume", float.class);
                        setVolume.invoke(proxy, 0.0f);
                    }
                }
            }
        } catch (Throwable ignored) {}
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
