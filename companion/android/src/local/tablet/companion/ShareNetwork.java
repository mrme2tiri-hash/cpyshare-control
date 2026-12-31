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
    private LinkProperties vpnLinks;
    private final List<LinkAddress> localLinks = new ArrayList<>();
    private final Network active;
    static volatile long lastChange;


    static int mode(Context context) {
        int value = context.getSharedPreferences("direct", 0).getInt(KEY, AUTO);
        return value == LAN || value == VPN ? value : AUTO;
    }

    ShareNetwork(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        active = manager.getActiveNetwork();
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
                if (tunnel == null) { tunnel = network; vpnLinks = links; }
                vpn.add(ip);
            } else if (ip.isSiteLocalAddress()) { lan.add(ip); localLinks.add(link); }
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

    // Use Android's default on a directly attached LAN. A private target
    // elsewhere may be advertised by a subnet router on the VPN.
    static int vpnPrefix(InetAddress target, List<LinkAddress> local, List<RouteInfo> routes) {
        for (LinkAddress link : local) {
            if (!(link.getAddress() instanceof Inet4Address) || !(target instanceof Inet4Address)) continue;
            int bits = link.getPrefixLength();
            int mask = bits == 0 ? 0 : -1 << (32 - bits);
            int localIp = java.nio.ByteBuffer.wrap(link.getAddress().getAddress()).getInt();
            int peerIp = java.nio.ByteBuffer.wrap(target.getAddress()).getInt();
            if (bits > 0 && ((localIp ^ peerIp) & mask) == 0) return -1;
        }
        int best = -1, excluded = -1;
        for (RouteInfo route : routes) {
            if (!route.matches(target)) continue;
            if (android.os.Build.VERSION.SDK_INT >= 33 && route.getType() != RouteInfo.RTN_UNICAST) {
                excluded = Math.max(excluded, route.getDestination().getPrefixLength());
                continue;
            }
            best = Math.max(best, route.getDestination().getPrefixLength());
        }
        return best > excluded ? best : -1;
    }

    static String reason(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof android.system.ErrnoException) {
                int n = ((android.system.ErrnoException)cause).errno;
                if (n == android.system.OsConstants.ECONNREFUSED) return "connection refused";
                if (n == android.system.OsConstants.ETIMEDOUT) return "timeout";
                if (n == android.system.OsConstants.EHOSTUNREACH) return "host unreachable";
                if (n == android.system.OsConstants.ENETUNREACH) return "network unreachable";
                if (n == android.system.OsConstants.ECONNRESET) return "connection reset";
                return "errno " + n;
            }
        }
        String msg = String.valueOf(failure.getMessage()).toLowerCase(java.util.Locale.ROOT);
        if (failure instanceof SocketTimeoutException || msg.contains("timed out") || msg.contains("etimedout")) return "timeout";
        if (msg.contains("econnrefused") || msg.contains("connection refused")) return "connection refused";
        if (msg.contains("enetunreach") || msg.contains("network is unreachable")) return "network unreachable";
        if (failure instanceof NoRouteToHostException || msg.contains("ehostunreach")) return "host unreachable";
        if (failure instanceof javax.net.ssl.SSLException) return "TLS handshake failed";
        if (msg.contains("authorization") || msg.equals("pair first")) return "ADB authorization required";
        if (failure instanceof java.io.EOFException) return "peer closed connection";
        return failure.getClass().getSimpleName();
    }

    static void connect(Context context, Socket socket, InetAddress address, int port, int timeout)
            throws IOException {
        if (address.isLoopbackAddress()) {
            socket.connect(new InetSocketAddress(address, port), timeout);
            return;
        }
        ShareNetwork routes = new ShareNetwork(context);
        String tag = "TCP " + (address.isSiteLocalAddress() ? "private" : "VPN range") + " port=" + port;
        if (!routes.canReach(address)) {
            AppLog.event(context, tag + " · no private LAN or VPN");
            throw new NoRouteToHostException("Connect to a private LAN or VPN.");
        }
        int prefix = routes.vpnLinks == null ? -1 :
                vpnPrefix(address, routes.localLinks, routes.vpnLinks.getRoutes());
        boolean bound = false;
        String stage = "route";
        try {
            if (prefix >= 0) {
                try {
                    routes.tunnel.bindSocket(socket);
                    bound = true;
                } catch (IOException | SecurityException denied) {
                    AppLog.event(context, tag + " · VPN bind failed · " + reason(denied));
                    if (!routes.tunnel.equals(routes.active)) throw denied;
                }
            }
            stage = "connect";
            AppLog.event(context, tag + " · " + (bound ? "VPN bound" : "Android default")
                    + " · VPN prefix=" + prefix + " · VPN active=" + (routes.active != null && routes.active.equals(routes.tunnel)));
            socket.connect(new InetSocketAddress(address, port), timeout);
            stage = "route verification";
            InetAddress local = socket.getLocalAddress();
            boolean vpn = routes.vpn.contains(local);
            if (!vpn && (prefix >= 0 || !address.isSiteLocalAddress() || !routes.lan.contains(local)))
                throw new NoRouteToHostException("This connection requires a private LAN or VPN route.");
            AppLog.event(context, tag + " · connected via " + (vpn ? "VPN" : "LAN"));
        } catch (IOException | SecurityException error) {
            AppLog.event(context, tag + " · " + stage + " · " + reason(error));
            throw error;
        }
    }
}
