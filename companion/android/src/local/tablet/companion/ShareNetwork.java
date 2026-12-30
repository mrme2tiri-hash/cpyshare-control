package local.tablet.companion;

import android.content.Context;
import android.net.*;
import java.io.IOException;
import java.net.*;
import java.util.ArrayList;
import java.util.List;

/** A mobile carrier can assign the same IPv4 ranges as a private VPN. */
final class ShareNetwork {
    static final String KEY = "shareNetwork";
    static final String[] LABELS = {"Automatic", "Wi-Fi or Ethernet", "VPN · including Tailscale"};
    static final int AUTO = 0, LAN = 1, VPN = 2;
    private final List<InetAddress> lan = new ArrayList<>(), vpn = new ArrayList<>();
    Network tunnel;

    static int mode(Context context) {
        int value = context.getSharedPreferences("direct", 0).getInt(KEY, AUTO);
        return value == LAN || value == VPN ? value : AUTO;
    }

    ShareNetwork(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        Network active = manager.getActiveNetwork();
        if (active != null) add(manager, active);
        for (Network candidate : manager.getAllNetworks())
            if (!candidate.equals(active)) add(manager, candidate);
    }

    private void add(ConnectivityManager manager, Network network) {
        NetworkCapabilities caps = manager.getNetworkCapabilities(network);
        if (caps == null) return;
        boolean virtual = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        if (!virtual && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return;
        LinkProperties links = manager.getLinkProperties(network);
        if (links == null) return;
        for (LinkAddress link : links.getLinkAddresses()) {
            InetAddress ip = link.getAddress();
            if (!AudioInvite.allowed(ip)) continue;
            if (virtual) {
                if (tunnel == null) tunnel = network;
                vpn.add(ip);
            } else if (ip.isSiteLocalAddress()) lan.add(ip);
        }
    }

    InetAddress select(int mode, InetAddress preferred) throws NoRouteToHostException {
        if (preferred != null && ((mode != VPN && lan.contains(preferred))
                || (mode != LAN && vpn.contains(preferred)))) return preferred;
        if (mode != VPN && !lan.isEmpty()) return lan.get(0);
        if (mode != LAN && !vpn.isEmpty()) return vpn.get(0);
        throw new NoRouteToHostException("No private address on the selected network.");
    }

    String lookup(String name) {
        if (tunnel == null || name.length() > 253 || !name.matches("[a-zA-Z0-9.-]+")) return null;
        try {
            for (InetAddress ip : tunnel.getAllByName(name))
                if (AudioInvite.allowed(ip) && !SharingDevices.isLocal(ip)) return ip.getHostAddress();
        } catch (IOException | SecurityException unavailable) { /* allow manual entry */ }
        return null;
    }

    boolean canReach(InetAddress address) {
        return AudioInvite.allowed(address) && (!vpn.isEmpty() || (address.isSiteLocalAddress() && !lan.isEmpty()));
    }

    static void connect(Context context, Socket socket, InetAddress address, int port, int timeout)
            throws IOException {
        if (address.isLoopbackAddress()) {
            socket.connect(new InetSocketAddress(address, port), timeout);
            return;
        }
        ShareNetwork routes = new ShareNetwork(context);
        if (!routes.canReach(address)) throw new NoRouteToHostException("Connect to a private LAN or VPN.");
        socket.connect(new InetSocketAddress(address, port), timeout);
        InetAddress local = socket.getLocalAddress();
        if (!routes.vpn.contains(local) && !(address.isSiteLocalAddress() && routes.lan.contains(local)))
            throw new NoRouteToHostException("This connection requires a private LAN or VPN route.");
    }
}
