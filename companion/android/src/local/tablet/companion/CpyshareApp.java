package local.tablet.companion;

import android.app.Activity;
import android.app.Application;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.PowerManager;

public final class CpyshareApp extends Application implements Application.ActivityLifecycleCallbacks {
    @Override public void onCreate() {
        super.onCreate();
        registerActivityLifecycleCallbacks(this);
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        if (previous != null) Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                Throwable original = error;
                StringBuilder info = new StringBuilder("Crash ");
                for (int i = 0; original != null && i < 4; i++, original = original.getCause()) {
                    info.append(original.getClass().getSimpleName()).append(" ");
                    int frames = 0;
                    for (StackTraceElement frame : original.getStackTrace()) {
                        if (!frame.getClassName().startsWith("local.tablet.companion.")) continue;
                        info.append(frame.getClassName()).append('.').append(frame.getMethodName())
                                .append('@').append(frame.getLineNumber()).append(' ');
                        if (++frames == 4) break;
                    }
                }
                AppLog.append(this, System.currentTimeMillis(), info.toString());
            } finally { previous.uncaughtException(thread, error); }
        });
        PowerManager power = getSystemService(PowerManager.class);
        AppLog.event(this, "Process started · power saver=" + power.isPowerSaveMode()
                + " · battery optimization exempt=" + power.isIgnoringBatteryOptimizations(getPackageName()));
        try {
            getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(
                    new ConnectivityManager.NetworkCallback() {
                private String last;
                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    ConnectionHealth.changed(caps);
                    String type = "Default network"
                            + (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? " Wi-Fi" : "")
                            + (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? " cellular" : "")
                            + (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? " Ethernet" : "")
                            + (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? " VPN" : "")
                            + " validated=" + caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    if (last != null && !type.equals(last)) ShareNetwork.lastChange = android.os.SystemClock.elapsedRealtime();
                    if (!type.equals(last)) AppLog.event(CpyshareApp.this, type);
                    last = type;
                }
                @Override public void onLost(Network network) {
                    ConnectionHealth.changed(null);
                    ShareNetwork.lastChange = android.os.SystemClock.elapsedRealtime();
                    last = null;
                    AppLog.event(CpyshareApp.this, "Default network lost");
                }
            });
        } catch (RuntimeException unavailable) { AppLog.event(this, "Network monitoring unavailable"); }
    }

    public void onActivityStarted(Activity a) { AppLog.event(this, a.getClass().getSimpleName() + " visible"); }
    public void onActivityStopped(Activity a) { AppLog.event(this, a.getClass().getSimpleName() + " hidden"); }
    public void onActivityCreated(Activity a, Bundle state) {}
    public void onActivityResumed(Activity a) {}
    public void onActivityPaused(Activity a) {}
    public void onActivitySaveInstanceState(Activity a, Bundle state) {}
    public void onActivityDestroyed(Activity a) {}
}
