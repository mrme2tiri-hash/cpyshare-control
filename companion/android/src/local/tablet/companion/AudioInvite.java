package local.tablet.companion;

import java.io.IOException;
import java.net.InetAddress;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Direct audio is scoped to one private IPv4 address. Never resolve hostnames. */
final class AudioInvite {
    static final int UNTIL_REMOVED = Integer.MAX_VALUE;
    private static final Pattern INVITE = Pattern.compile(
            "cpy1/([0-9.]{7,15})/([1-9][0-9]{3,4})/([a-f0-9]{64})/([a-f0-9]{32})");
    final InetAddress address;
    final int port, minutes;
    final boolean bridge, enroll;
    final String pin, secret;

    static boolean allowed(InetAddress address) {
        byte[] ip = address.getAddress();
        return ip.length == 4 && (address.isSiteLocalAddress()
                || (ip[0] == 100 && (ip[1] & 0xc0) == 0x40));
    }

    byte[] request() {
        return ((minutes == 0 ? "cpy1 " : "cpy2 " + minutes + " ") + secret + "\n")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    AudioInvite(String value) throws IOException {
        String code = value.trim();
        enroll = code.startsWith("cpyr/");
        bridge = enroll || code.startsWith("cpyb/");
        if (bridge) code = "cpy1/" + code.substring(5);
        if (code.startsWith("cpy2/")) {
            String[] fields = code.split("/", 3);
            if (fields.length != 3 || !fields[1].matches("60|1440|10080|" + UNTIL_REMOVED))
                throw new IOException("Invalid pairing duration.");
            minutes = Integer.parseInt(fields[1]);
            code = "cpy1/" + fields[2];
        } else minutes = 0;
        Matcher match = INVITE.matcher(code);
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
        if (!allowed(address) || port < 1024 || port > 65535)
            throw new IOException("Use a private network address.");
        pin = match.group(3);
        secret = match.group(4);
    }
}
