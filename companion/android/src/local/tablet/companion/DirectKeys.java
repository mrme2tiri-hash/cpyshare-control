package local.tablet.companion;

import com.tananaev.adblib.AdbStream;
import java.io.IOException;
import java.io.InputStream;

/** Single serialized request/response channel bound to the preview's authorized ADB connection. */
final class DirectKeys {
    private final AdbStream stream;
    private final InputStream input;

    DirectKeys(AdbStream stream) {
        this.stream = stream;
        input = LocalAdb.reader(stream, null);
    }

    synchronized String request(int key) throws Exception {
        stream.write(new byte[]{(byte)key});
        StringBuilder text = new StringBuilder();
        while (text.length() < 32) {
            int b = input.read();
            if (b < 0) break;
            if (b == '\n') {
                String reply = text.toString();
                if (reply.equals("locked") || reply.equals("unlocked") || reply.equals("ready") || reply.equals("ok"))
                    return reply;
                text.setLength(0);
            } else if (b != '\r') text.append((char)b);
        }
        throw new IOException("Keypad unavailable");
    }
}
