package com.example.dahuacheckin;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 可选开机自启：仅当在 LSPosed 里额外勾选「系统框架」作用域时才会加载本类。
 * 开机后静默拉起一次目标 APP 进程，使其重新注册 AlarmManager 定时任务；
 * 目标进程的 Hook 会立即 finish 该 Activity，用户无感知。
 */
public final class BootHook {

    private static final String TAG = "[DahuaAutoCheckin] ";

    private BootHook() {
    }

    static void hook(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> ams = XposedHelpers.findClass(
                    "com.android.server.am.ActivityManagerService", lpparam.classLoader);
            XposedBridge.hookAllMethods(ams, "systemReady", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    final Object amsObj = param.thisObject;
                    new Handler(Looper.getMainLooper()).postDelayed(() -> {
                        try {
                            Context ctx = (Context) XposedHelpers.getObjectField(amsObj, "mContext");
                            if (ctx == null) {
                                XposedBridge.log(TAG + "boot init: mContext unavailable");
                                return;
                            }
                            Intent launch = ctx.getPackageManager()
                                    .getLaunchIntentForPackage(BackgroundScheduler.TARGET_PKG);
                            if (launch == null) {
                                return;
                            }
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
                            launch.putExtra(BackgroundScheduler.EXTRA_BOOT, true);
                            ctx.startActivity(launch);
                            XposedBridge.log(TAG + "boot init launched target process");
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "boot init failed: " + t);
                        }
                    }, 15_000L);
                }
            });
            XposedBridge.log(TAG + "boot hook installed (system_server)");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "boot hook skipped: " + t);
        }
    }
}
