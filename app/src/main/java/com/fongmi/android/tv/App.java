package com.fongmi.android.tv;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.os.HandlerCompat;

import com.fongmi.android.tv.receiver.RuntimeReceiver;
import com.fongmi.android.tv.setting.CustomSetting;
import com.fongmi.android.tv.ui.dialog.SpiderDialog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.RuntimeInstaller;
import com.fongmi.hook.Hook;
import com.github.catvod.Runtime;
import com.github.catvod.utils.RuntimeModule;
import com.google.gson.Gson;

import java.io.IOException;

// Degraded: upstream implements BdjRuntime.Provider, but the compat
// shim's BdjRuntime has no Provider interface yet; the method below is
// kept so adding `interface Provider { String getBdjRuntimePackageName(); }`
// to the shim (and restoring `implements BdjRuntime.Provider`) is the
// only step needed. Nothing consumes the interface in this build
// (BD-J prepare/status are shim stubs), so behaviour is unchanged.
public class App extends Application implements Application.ActivityLifecycleCallbacks {

    private static volatile App instance;

    private final Handler handler;
    private final Gson gson;
    private final long time;

    private volatile Activity activity;
    private Hook hook;

    public App() {
        instance = this;
        gson = new Gson();
        time = System.currentTimeMillis();
        handler = HandlerCompat.createAsync(Looper.getMainLooper());
    }

    // See class comment: BdjRuntime.Provider is missing from the shim.
    public String getBdjRuntimePackageName() {
        return RuntimeModule.BDJ.getPackageName();
    }

    public static App get() {
        return instance;
    }

    public static Gson gson() {
        return get().gson;
    }

    public static long time() {
        return get().time;
    }

    public static Activity activity() {
        return get().activity;
    }

    public static void post(Runnable runnable) {
        get().handler.post(runnable);
    }

    public static void post(Runnable runnable, long delayMillis) {
        get().handler.removeCallbacks(runnable);
        if (delayMillis >= 0) get().handler.postDelayed(runnable, delayMillis);
    }

    public static void removeCallbacks(Runnable runnable) {
        get().handler.removeCallbacks(runnable);
    }

    public static void removeCallbacks(Runnable... runnable) {
        for (Runnable r : runnable) get().handler.removeCallbacks(r);
    }

    public void setHook(Hook hook) {
        this.hook = hook;
    }

    @Override
    protected void attachBaseContext(Context base) {
        // Runtime first so Prefers can read the chosen language,
        // then wrap so App-level resources follow it too.
        Runtime.set(base);
        Context wrapped = CustomSetting.wrapLocale(base);
        super.attachBaseContext(wrapped);
        Runtime.set(wrapped);
        Runtime.setActivity(App::activity);
        Runtime.setToast(text -> App.post(() -> Notify.show(text)));
        Runtime.setDialog(SpiderDialog::show);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        initRuntime();
        Notify.createChannel();
        registerActivityLifecycleCallbacks(this);
    }

    private void initRuntime() {
        // Degraded: the NewTV2 mpv AAR has no
        // MpvLibrary.setLibraryLoader; MpvUtil loads the external
        // runtime libraries from the app layer before first use.
        RuntimeModule.refresh();
        cleanRuntime();
        RuntimeReceiver.register(this);
    }

    private void cleanRuntime() {
        if (!isMainProcess()) return;
        for (RuntimeModule module : RuntimeModule.values()) if (module != RuntimeModule.NODEJS) cleanRuntime(module);
    }

    private void cleanRuntime(RuntimeModule module) {
        try {
            module.clean();
        } catch (IOException e) {
            Log.w("RuntimeModule", "Unable to clean runtime cache", e);
        }
    }

    private boolean isMainProcess() {
        String name = getBaseContext().getPackageName();
        if (Build.VERSION.SDK_INT >= 28) return name.equals(Application.getProcessName());
        var processes = getSystemService(ActivityManager.class).getRunningAppProcesses();
        if (processes != null) for (var process : processes) if (process.pid == Process.myPid()) return name.equals(process.processName);
        return false;
    }

    @Override
    public PackageManager getPackageManager() {
        return hook != null ? hook : getBaseContext().getPackageManager();
    }

    @Override
    public String getPackageName() {
        return hook != null ? hook.getPackageName() : getBaseContext().getPackageName();
    }

    @Override
    public void onActivityResumed(@NonNull Activity activity) {
        if (activity != activity()) this.activity = activity;
        RuntimeModule.refresh();
        RuntimeInstaller.resumeUpdate(activity);
        Updater.get().notifyModules();
    }

    @Override
    public void onActivityPaused(@NonNull Activity activity) {
        if (activity == activity()) this.activity = null;
    }

    @Override
    public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
    }

    @Override
    public void onActivityDestroyed(@NonNull Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
    }

    @Override
    public void onActivityStarted(@NonNull Activity activity) {
    }

    @Override
    public void onActivityStopped(@NonNull Activity activity) {
    }
}
