package com.jiuyue.lanmesh;

import androidx.multidex.MultiDexApplication;
import android.content.Intent;

import androidx.appcompat.app.AppCompatDelegate;

import com.jiuyue.lanmesh.core.AppCore;
import com.jiuyue.lanmesh.net.NetService;

/**
 * 入口：初始化单例、应用主题偏好、拉起发现服务。
 *
 * 主题在 Application 里应用，保证冷启动第一帧就是正确明度，
 * 不会出现"先亮一下再变暗"的闪烁（API 19 低端机上尤其明显）。
 */
public class App extends MultiDexApplication {

    @Override
    public void onCreate() {
        super.onCreate();
        AppCore core = AppCore.get(this);

        // 跟踪"有没有界面在前台"：收文件要不要弹确认框、该等多久，全靠它判断。
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override public void onActivityStarted(android.app.Activity a) {
                AppCore.get(App.this).onActivityStarted();
            }
            @Override public void onActivityStopped(android.app.Activity a) {
                AppCore.get(App.this).onActivityStopped();
            }
            @Override public void onActivityCreated(android.app.Activity a, android.os.Bundle b) {}
            @Override public void onActivityResumed(android.app.Activity a) {}
            @Override public void onActivityPaused(android.app.Activity a) {}
            @Override public void onActivitySaveInstanceState(android.app.Activity a, android.os.Bundle b) {}
            @Override public void onActivityDestroyed(android.app.Activity a) {}
        });

        int mode = core.prefs.themeMode();
        int night = mode == 1 ? AppCompatDelegate.MODE_NIGHT_NO
                : mode == 2 ? AppCompatDelegate.MODE_NIGHT_YES
                : AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        try {
            AppCompatDelegate.setDefaultNightMode(night);
        } catch (Throwable ignored) {
        }

        try {
            startService(new Intent(this, NetService.class));
        } catch (Throwable ignored) {
            // 极端情况下（系统限制后台服务）主界面仍可打开，
            // 由 MainActivity 在 onResume 再尝试一次。
        }
    }
}
