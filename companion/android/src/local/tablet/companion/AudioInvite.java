package local.tablet.companion;

import java.io.IOException;
import java.net.InetAddress;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Direct audio is scoped to one private IPv4 address. Never resolve hostnames. */
final class AudioInvite {
    private static final Pattern INVITE = Pattern.compile(
            "cpy1/([0-9.]{7,15})/([1-9][0-9]{3,4})/([a-f0-9]{64})/([a-f0-9]{32})");
    final InetAddress address;
    final int port;
    final String pin, secret;

    AudioInvite(String value) throws IOException {
        Matcher match = INVITE.matcher(value.trim());
        if (!match.matches()) throw new IOException("Paste a complete cpyshare audio invite.");
        String[] parts = match.group(1).split("[.]", -1);
        byte[] raw = new byte[4];
        if (parts.length != raw.length) throw new IOException("Invalid address.");
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(parts[i]) > 255)
                throw new IOException("Invalid address.");
            raw[i] = (byte)Integer.parseInt(parts[i]);
        }
        address = InetAddress.getByAddress(raw);
        port = Integer.parseInt(match.group(2));
        if (!address.isSiteLocalAddress() || port < 1024 || port > 65535)
            throw new IOException("Use a private network address.");
        pin = match.group(3);
        secret = match.group(4);
    }
}
