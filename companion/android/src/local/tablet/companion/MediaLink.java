package local.tablet.companion;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/** One authenticated loopback client per ADB helper. Only the shell channel
 * carries the random ticket. No paths, package names or shell commands in requests. */
public final class MediaLink {
    private static final int LIMIT = 65536;
    public static final int SAMPLE = '?', ICON = 'i';
    private MediaLink() {}

    public interface Source {
        String reply(int command) throws Exception;
    }

    public static boolean control(int command) {
        return command >= 0 && command <= 127 && "brpsfn".indexOf(command) >= 0;
    }

    public static void serve(PrintStream shell, Source source, boolean controls) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(8000);
            String ticket = UUID.randomUUID().toString();
            shell.println("CPYMEDIA {\"protocol\":1,\"port\":" + server.getLocalPort()
                    + ",\"ticket\":\"" + ticket + "\"}");
            if (shell.checkError()) return;
            try (Socket client = server.accept()) {
                server.close();
                client.setSoTimeout(4000);
                client.setTcpNoDelay(true);
                DataInputStream input = new DataInputStream(client.getInputStream());
                DataOutputStream output = new DataOutputStream(client.getOutputStream());
                byte[] expected = ticket.getBytes(StandardCharsets.US_ASCII);
                byte[] provided = new byte[expected.length];
                input.readFully(provided);
                if (!MessageDigest.isEqual(expected, provided)) return;
                client.setSoTimeout(15000);
                while (true) {
                    int command = input.read();
                    if (command != SAMPLE && command != ICON && !(controls && control(command))) return;
                    byte[] data = source.reply(command).getBytes(StandardCharsets.UTF_8);
                    if (data.length == 0 || data.length > LIMIT) return;
                    output.writeInt(data.length);
                    output.write(data);
                    output.flush();
                }
            }
        }
    }

    public static String read(InputStream stream) throws IOException {
        DataInputStream input = new DataInputStream(stream);
        int size = input.readInt();
        if (size <= 0 || size > LIMIT) throw new IOException("Invalid media response size");
        byte[] bytes = new byte[size];
        input.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
