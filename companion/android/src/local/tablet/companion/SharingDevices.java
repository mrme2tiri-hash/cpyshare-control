package local.tablet.companion;

import android.app.*;
import android.content.*;
import android.net.nsd.*;
import android.os.*;
import java.util.*;

/** Saved endpoints are suggestions only. WirelessAdb still verifies the peer key. */
final class SharingDevices {
    static String key(String ip) { return "sharing." + ip + "."; }

    static Set<String> saved(SharedPreferences prefs) {
        Set<String> addresses = new TreeSet<>(prefs.getStringSet("sharingDevices", Collections.emptySet()));
        String last = prefs.getString("lastTv", "");
        if (!last.isEmpty()) addresses.add(last);
        return addresses;
    }

    static void migrate(SharedPreferences prefs) {
        String last = prefs.getString("lastTv", "");
        if (last.isEmpty() || prefs.contains(key(last) + "Wireless")) return;
        prefs.edit().putStringSet("sharingDevices", saved(prefs))
                .putBoolean(key(last) + "Wireless", prefs.getBoolean("remoteWireless", false))
                .putInt(key(last) + "TlsPort", prefs.getInt("remoteTlsPort", 0))
                .putInt(key(last) + "LegacyPort", prefs.getInt("remoteLegacyPort", 0)).apply();
    }

    static void forget(SharedPreferences prefs, String ip) {
        Set<String> addresses = saved(prefs);
        addresses.remove(ip);
        SharedPreferences.Editor edit = prefs.edit().putStringSet("sharingDevices", addresses);
        if (ip.equals(prefs.getString("lastTv", ""))) edit.remove("lastTv")
                .remove("remoteWireless").remove("remoteTlsPort").remove("remoteLegacyPort");
        for (String suffix : new String[]{"Name", "Wireless", "TlsPort", "LegacyPort"})
            edit.remove(key(ip) + suffix);
        edit.apply();
    }

    interface Select { void open(String ip, int port, boolean legacy); }

    static void show(Activity a, SharedPreferences prefs, Select select) {
        migrate(prefs);
        List<String> addresses = new ArrayList<>(saved(prefs));
        if (addresses.isEmpty()) { select.open("", 0, false); return; }
        List<String> rows = new ArrayList<>();
        for (String ip : addresses) {
            String name = prefs.getString(key(ip) + "Name", "");
            rows.add((name.isEmpty() ? "" : name + " · ") + ip + "\n"
                    + (prefs.getBoolean(key(ip) + "Wireless", true)
                    ? WirelessAdb.paired(a, ip) ? "Pairing saved" : "Pairing required" : "Legacy ADB"));
        }
        rows.add("Add sharing device");
        new AppDialog(a).setTitle("Sharing devices").setItems(rows.toArray(new String[0]),
                (d, i) -> select.open(i == addresses.size() ? "" : addresses.get(i), 0, false))
                .setPositiveButton("Find nearby", (d, i) -> new Scan(a, select).start())
                .setNegativeButton("Cancel", null).show();
    }

    /** Short, user-initiated scan. Android's legacy NSD API permits one resolve at a time. */
    static boolean isLocal(java.net.InetAddress ip) {
        try { return java.net.NetworkInterface.getByInetAddress(ip) != null; }
        catch (java.net.SocketException | SecurityException unavailable) { return false; }
    }

    static final class Scan implements NsdManager.DiscoveryListener {
        private final Handler ui = new Handler(Looper.getMainLooper());
        private final Activity owner;
        private final Select select;
        private final NsdManager nsd;
        private final Queue<NsdServiceInfo> pending = new ArrayDeque<>();
        private final Map<String, Integer> found = new TreeMap<>();
        private AlertDialog progress;
        private boolean resolving, closed;

        Scan(Activity activity, Select callback) {
            owner = activity;
            select = callback;
            nsd = activity.getSystemService(NsdManager.class);
        }

        void start() {
            progress = new AppDialog(owner).setTitle("Find nearby")
                    .setMessage("Looking for Wireless debugging on this network…")
                    .setNegativeButton("Cancel", null).show();
            progress.setOnDismissListener(d -> stop());
            ui.postDelayed(this::finish, 5500);
            try { nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, this); }
            catch (RuntimeException unavailable) { finish(); }
        }

        private void stop() {
            if (closed) return;
            closed = true;
            ui.removeCallbacksAndMessages(null);
            try { nsd.stopServiceDiscovery(this); } catch (RuntimeException ignored) {}
        }

        private void finish() {
            if (closed) return;
            stop();
            if (!progress.isShowing() || owner.isFinishing() || owner.isDestroyed()) return;
            progress.dismiss();
            List<String> ips = new ArrayList<>(found.keySet());
            List<String> rows = new ArrayList<>();
            for (String ip : ips) rows.add(ip + ":" + found.get(ip)
                    + (WirelessAdb.paired(owner, ip) ? " · Pairing saved" : " · Pairing required"));
            AppDialog results = new AppDialog(owner);
            results.setTitle("Nearby sharing devices");
            if (ips.isEmpty()) results.setMessage("No other sharing devices found. Check Wireless debugging and Wi-Fi, or enter the address manually.");
            else results.setItems(rows.toArray(new String[0]), (d,i) -> choose(ips.get(i), found.get(ips.get(i))));
            results.setPositiveButton("Enter manually", (d,i) -> select.open("", 0, false))
                    .setNegativeButton("Close", null).show();
        }

        private void choose(String ip, int port) {
            new AppDialog(owner).setTitle(ip).setItems(new String[]{
                    "Wireless debugging · " + port + " · Encrypted",
                    "Try legacy ADB · 5555 · Unencrypted"}, (d, index) -> {
                if (index == 0) { select.open(ip, port, false); return; }
                AlertDialog checking = new AppDialog(owner).setTitle("Checking legacy port 5555")
                        .setMessage("Checking reachability only. Use legacy ADB only on a trusted network.")
                        .setNegativeButton("Cancel", null).show();
                new Thread(() -> {
                    boolean reachable = LocalAdb.available(ip);
                    ui.post(() -> {
                        if (!checking.isShowing() || owner.isFinishing() || owner.isDestroyed()) return;
                        checking.dismiss();
                        if (reachable) select.open(ip, port, true);
                        else new AppDialog(owner).setTitle("Port 5555 is unreachable")
                                .setMessage("Check the sharing device or use encrypted Wireless debugging.")
                                .setPositiveButton("Wireless debugging", (v,i) -> select.open(ip, port, false))
                                .setNegativeButton("Cancel", null).show();
                    });
                }, "legacy-port-check").start();
            }).setNegativeButton("Cancel", null).show();
        }

        public void onServiceFound(NsdServiceInfo info) {
            ui.post(() -> {
                if (closed || pending.size() >= 32) return;
                pending.add(info);
                resolveNext();
            });
        }

        private void resolveNext() {
            if (closed || resolving || pending.isEmpty()) return;
            resolving = true;
            try {
                nsd.resolveService(pending.remove(), new NsdManager.ResolveListener() {
                    public void onResolveFailed(NsdServiceInfo info, int error) { resolved(null); }
                    public void onServiceResolved(NsdServiceInfo info) { resolved(info); }
                });
            } catch (RuntimeException unavailable) { resolved(null); }
        }

        private void resolved(NsdServiceInfo info) {
            ui.post(() -> {
                if (closed) return;
                if (info != null && info.getHost() instanceof java.net.Inet4Address
                        && info.getHost().isSiteLocalAddress() && !isLocal(info.getHost()) && info.getPort() >= 1024 && info.getPort() <= 65535)
                    found.put(info.getHost().getHostAddress(), info.getPort());
                resolving = false;
                resolveNext();
            });
        }

        public void onStartDiscoveryFailed(String type, int error) { ui.post(this::finish); }
        public void onStopDiscoveryFailed(String type, int error) {}
        public void onDiscoveryStarted(String type) {}
        public void onDiscoveryStopped(String type) {}
        public void onServiceLost(NsdServiceInfo info) {}
    }
}
