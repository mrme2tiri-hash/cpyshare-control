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
    static final String[] LABELS = {"Automatic", "Wi-Fi or Ethernet", "VPN"};
    static final int AUTO = 0, LAN = 1, VPN = 2;
    private final List<InetAddress> lan = new ArrayList<>(), vpn = new ArrayList<>();
    static volatile long lastChange;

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
            if (virtual) vpn.add(ip);
            else if (ip.isSiteLocalAddress()) lan.add(ip);
        }
    }

    InetAddress select(int mode, InetAddress preferred) throws NoRouteToHostException {
        if (preferred != null && ((mode != VPN && lan.contains(preferred))
                || (mode != LAN && vpn.contains(preferred)))) return preferred;
        if (mode != VPN && !lan.isEmpty()) return lan.get(0);
        if (mode != LAN && !vpn.isEmpty()) return vpn.get(0);
        throw new NoRouteToHostException("No private address on the selected network.");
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
        // Outgoing connections use the route chosen by Android.
        if (!address.isLoopbackAddress() && !AudioInvite.allowed(address))
            throw new NoRouteToHostException("Use a private address.");
        String tag = "TCP port=" + port;
        try {
            socket.connect(new InetSocketAddress(address, port), timeout);
            AppLog.event(context, tag + " · connected");
        } catch (IOException | SecurityException error) {
            AppLog.event(context, tag + " · " + reason(error));
            throw error;
        }
    }
}
