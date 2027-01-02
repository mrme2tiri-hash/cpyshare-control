package local.tablet.companion;

import android.content.Context;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import java.util.concurrent.Executors;
import java.util.concurrent.Executor;

/** Sample the default network off the playback threads. Never record network identifiers. */
final class ConnectionHealth {
    private static final Executor worker = Executors.newSingleThreadExecutor();
    private static volatile String link = "Checking network…";
    private static long next;
    private static volatile NetworkCapabilities current;

    static synchronized void changed(NetworkCapabilities caps) {
        current = caps;
        next = 0;
        if (caps == null) link = "Default network unavailable";
    }

    static synchronized String snapshot(Context context) {
        long now = SystemClock.elapsedRealtime();
        NetworkCapabilities caps = current;
        if (caps != null && now >= next) {
            next = now + 5000;
            worker.execute(() -> {
                String value = describe(context.getApplicationContext(), caps);
                if (current == caps) link = value;
            });
        }
        return link;
    }

    private static String describe(Context app, NetworkCapabilities caps) {
        String vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? " · VPN" : "";
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "Mobile data" + vpn;
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "Ethernet" + vpn;
            return vpn.isEmpty() ? "Other network" : "VPN";
        }
        try {
            WifiInfo info = caps.getTransportInfo() instanceof WifiInfo ? (WifiInfo)caps.getTransportInfo()
                    : app.getSystemService(WifiManager.class).getConnectionInfo();
            if (info != null) return wifi(info.getRssi(), info.getFrequency(), info.getLinkSpeed()) + vpn;
        } catch (RuntimeException unavailable) { /* Network details may be restricted. */ }
        return "Wi-Fi · details unavailable" + vpn;
    }

    static String wifi(int rssi, int frequency, int speed) {
        String band = frequency >= 5925 && frequency <= 7125 ? "6 GHz"
                : frequency >= 4900 && frequency < 5925 ? "5 GHz"
                : frequency >= 2400 && frequency <= 2500 ? "2.4 GHz" : "";
        return "Wi-Fi" + (band.isEmpty() ? "" : " " + band)
                + (rssi > -127 && rssi < 0 ? " · " + rssi + " dBm" + (rssi < -75 ? " (weak)" : "") : "")
                + (speed > 0 ? " · Link " + speed + " Mbps" : "");
    }

    static String playback(boolean interrupted, boolean uneven) {
        return interrupted ? "Interrupted" : uneven ? "Uneven" : "Steady";
    }
}
