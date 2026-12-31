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

    static final String CONNECT = "_adb-tls-connect._tcp", PAIR = "_adb-tls-pairing._tcp", LEGACY = "_adb._tcp";
    interface Result { void found(String type, String ip, int port); }

    // One resolution queue per search, with the original service type kept across resolution.
    static final class Search {
        final Handler ui = new Handler(Looper.getMainLooper());
        final NsdManager nsd;
        final ShareNetwork routes;
        final Result result;
        final List<NsdManager.DiscoveryListener> listeners = new ArrayList<>();
        final Queue<NsdServiceInfo> pending = new ArrayDeque<>();
        final Queue<String> types = new ArrayDeque<>();
        boolean closed, resolving;

        Search(android.content.Context c, Result result) {
            routes = new ShareNetwork(c);
            nsd = c.getSystemService(NsdManager.class);
            this.result = result;
        }

        void watch(String type) { watch(type, null); }

        void watch(String type, String instance) {
            NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
                public void onServiceFound(NsdServiceInfo info) {
                    if (instance != null && !instance.equals(info.getServiceName())) return;
                    ui.post(() -> {
                        if (closed || pending.size() >= 32) return;
                        pending.add(info);
                        types.add(type);
                        resolveNext();
                    });
                }
                public void onStartDiscoveryFailed(String t, int error) {}
                public void onStopDiscoveryFailed(String t, int error) {}
                public void onDiscoveryStarted(String t) {}
                public void onDiscoveryStopped(String t) {}
                public void onServiceLost(NsdServiceInfo info) {}
            };
            try {
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener);
                listeners.add(listener);
            } catch (RuntimeException unavailable) { /* Manual entry stays available. */ }
        }

        void stop() {
            if (closed) return;
            closed = true;
            ui.removeCallbacksAndMessages(null);
            for (NsdManager.DiscoveryListener l : listeners)
                try { nsd.stopServiceDiscovery(l); } catch (RuntimeException ignored) {}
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
                String type = types.remove();
                if (info != null && info.getHost() instanceof java.net.Inet4Address
                        && routes.canReach(info.getHost()) && !isLocal(info.getHost()) && info.getPort() >= 1024 && info.getPort() <= 65535)
                    result.found(type, info.getHost().getHostAddress(), info.getPort());
                resolving = false;
                resolveNext();
            });
        }

    }

    // Called only on a background worker. Discovery supplies a hint, never a new identity.
    static int refresh(android.content.Context c, String address, int saved) throws InterruptedException {
        if (address == null || !WirelessAdb.pinned(c, address)) return saved;
        java.util.concurrent.ArrayBlockingQueue<Integer> answer = new java.util.concurrent.ArrayBlockingQueue<>(1);
        Search search = new Search(c, (type, ip, port) -> {
            if (address.equals(ip)) answer.offer(port);
        });
        try {
            search.watch(CONNECT);
            Integer port = answer.poll(2200, java.util.concurrent.TimeUnit.MILLISECONDS);
            return port == null ? saved : port;
        } finally { search.ui.post(search::stop); }
    }

    static final class Scan {
        final Activity owner;
        final Select select;
        final Search search;
        final Handler ui = new Handler(Looper.getMainLooper());
        final Map<String,Integer> found = new TreeMap<>(), legacy = new HashMap<>();
        AlertDialog progress;

        Scan(Activity activity, Select callback) {
            owner = activity;
            select = callback;
            search = new Search(activity, (type, ip, port) -> {
                found.putIfAbsent(ip, 0);
                if (CONNECT.equals(type)) found.put(ip, port);
                if (LEGACY.equals(type)) legacy.put(ip, port);
            });
        }

        void start() {
            progress = new AppDialog(owner).setTitle("Find nearby")
                    .setMessage("Looking for sharing devices…").setNegativeButton("Cancel", null).show();
            progress.setOnDismissListener(d -> search.stop());
            search.ui.postDelayed(this::finish, 5500);
            search.watch(CONNECT);
            search.watch(PAIR);
            search.watch(LEGACY);
        }

        private void finish() {
            if (search.closed) return;
            search.stop();
            if (!progress.isShowing() || owner.isFinishing() || owner.isDestroyed()) return;
            progress.dismiss();
            List<String> ips = new ArrayList<>(found.keySet());
            List<String> rows = new ArrayList<>();
            for (String ip : ips) rows.add(ip + (found.get(ip) > 0 ? ":" + found.get(ip) : "")
                    + (legacy.containsKey(ip) ? " · Legacy " + legacy.get(ip) : "")
                    + (WirelessAdb.paired(owner, ip) ? " · Pairing saved" : " · Pairing required"));
            AppDialog results = new AppDialog(owner);
            results.setTitle("Nearby sharing devices");
            if (ips.isEmpty()) results.setMessage("No devices advertised. VPNs often block nearby discovery. Enter the VPN address or use a sharing QR code.");
            else results.setItems(rows.toArray(new String[0]), (d,i) -> choose(ips.get(i), found.get(ips.get(i))));
            results.setPositiveButton("Enter manually", (d,i) -> select.open("", 0, false))
                    .setNegativeButton("Close", null).show();
        }

        private void choose(String ip, int port) {
            new AppDialog(owner).setTitle(ip).setItems(new String[]{
                    "Wireless debugging" + (port > 0 ? " · " + port : "") + " · Encrypted",
                    "Try legacy ADB · " + legacy.getOrDefault(ip, 5555) + " · Unencrypted"}, (d, index) -> {
                if (index == 0) { select.open(ip, port, false); return; }
                if (legacy.containsKey(ip)) { select.open(ip, -legacy.get(ip), true); return; }
                AlertDialog checking = new AppDialog(owner).setTitle("Checking legacy port 5555")
                        .setMessage("Checking reachability only. Use legacy ADB only on a trusted network.")
                        .setNegativeButton("Cancel", null).show();
                new Thread(() -> {
                    boolean reachable = LocalAdb.available(owner, ip);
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

    }
}
