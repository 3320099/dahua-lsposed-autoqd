package com.example.dahuacheckin;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Process;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed 入口类，路径必须与 assets/xposed_init 中声明的一致。
 *
 * 加载条件：
 *   1. AndroidManifest.xml 含 xposedmodule / xposeddescription / xposedminversion
 *   2. assets/xposed_init 写本类全名
 *   3. LSPosed 管理器启用模块，作用域勾选「大华云联 com.bocai.dahuatech」
 *   4. （可选开机自启）额外勾选「系统框架」
 *
 * 后台自动签到链路：
 *   - 用户打开一次积分商城 H5 → 极简 JS 只回传 token / identifycode 到 APP 私有目录
 *   - APP 进程每次启动 → 注册每天 09:10~09:30 的随机 Alarm
 *   - 到点 → PendingIntent 静默拉起进程 → 拦截 Activity.onCreate 立即 finish →
 *     后台查询当天签到状态：已签跳过，未签才提交签到
 */
public class HookEntry implements IXposedHookLoadPackage {

    private static final String TAG = "[DahuaAutoCheckin] ";
    private static final String HOST = "mall.dahuatech.com";
    private static final long INJECT_INTERVAL_MS = 30_000L;

    private final Map<String, Long> injected = new ConcurrentHashMap<>();

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        // 仅当勾选了「系统框架」作用域时加载开机自启 Hook
        if ("android".equals(lpparam.packageName)) {
            BootHook.hook(lpparam);
            return;
        }
        if (!BackgroundScheduler.TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + "target loaded, pid=" + Process.myPid());

        hookLifecycle();
        hookWebView();
    }

    private void hookLifecycle() {
        // Application 创建时注册/刷新每日定时
        try {
            XposedHelpers.findAndHookMethod(Instrumentation.class, "callApplicationOnCreate",
                    Application.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Application app = (Application) param.args[0];
                            BackgroundScheduler.schedule(app);
                        }
                    });
            XposedBridge.log(TAG + "hook callApplicationOnCreate ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook callApplicationOnCreate failed: " + t);
        }

        // 定时/开机拉起时静默结束界面，并立即执行后台签到
        try {
            XposedHelpers.findAndHookMethod(Instrumentation.class, "callActivityOnCreate",
                    Activity.class, Bundle.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Activity act = (Activity) param.args[0];
                            Intent intent = act.getIntent();
                            if (intent == null) {
                                return;
                            }
                            boolean boot = intent.getBooleanExtra(BackgroundScheduler.EXTRA_BOOT, false);
                            boolean alarm = intent.getBooleanExtra(BackgroundScheduler.EXTRA_ALARM, false);
                            if (!boot && !alarm) {
                                return;
                            }
                            act.finish();
                            Context app = act.getApplicationContext();
                            if (boot) {
                                BackgroundScheduler.schedule(app);
                            }
                            BackgroundScheduler.runBackgroundCheckin(app);
                            XposedBridge.log(TAG + "silent launch handled (boot=" + boot + ", alarm=" + alarm + ")");
                        }
                    });
            XposedBridge.log(TAG + "hook callActivityOnCreate ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook callActivityOnCreate failed: " + t);
        }
    }

    private void hookWebView() {
        // Hook 点 1：页面加载完成，拿到 WebView 实例
        try {
            XposedHelpers.findAndHookMethod(WebViewClient.class, "onPageFinished",
                    WebView.class, String.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            inject((WebView) param.args[0], (String) param.args[1]);
                        }
                    });
            XposedBridge.log(TAG + "hook WebViewClient.onPageFinished ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook WebViewClient.onPageFinished failed: " + t);
        }

        // Hook 点 2：loadUrl 兜底，应对子类 override onPageFinished 且未调用 super 的情况
        try {
            XposedHelpers.findAndHookMethod(WebView.class, "loadUrl", String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            final WebView wv = (WebView) param.thisObject;
                            final String url = (String) param.args[0];
                            wv.postDelayed(() -> inject(wv, url), 2500L);
                        }
                    });
            XposedBridge.log(TAG + "hook WebView.loadUrl ok");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook WebView.loadUrl failed: " + t);
        }
    }

    private void inject(final WebView webView, final String url) {
        if (webView == null || url == null || !url.contains(HOST)) {
            return;
        }
        final String key = System.identityHashCode(webView) + "|" + url;
        final long now = System.currentTimeMillis();
        final Long last = injected.get(key);
        if (last != null && now - last < INJECT_INTERVAL_MS) {
            return;
        }
        injected.put(key, now);
        if (injected.size() > 64) {
            injected.clear();
        }

        webView.post(() -> {
            try {
                webView.evaluateJavascript(CheckinJs.SCRIPT,
                        value -> BackgroundScheduler.saveCredentials(webView.getContext(), value));
                XposedBridge.log(TAG + "injected into " + url);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "inject failed: " + t);
            }
        });
    }
}
