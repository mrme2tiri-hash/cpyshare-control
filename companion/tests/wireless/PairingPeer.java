package io.github.muntashirakon.adb;

import java.io.*;
import java.util.Arrays;
import javax.net.ssl.SSLSocket;
import org.conscrypt.Conscrypt;
import static org.junit.Assert.*;

/** Peer for exercising Android pairing packets on loopback with the library's server role. */
public final class PairingPeer {
    public static void accept(SSLSocket tls, byte[] code) throws Exception {
        byte[] password = Arrays.copyOf(code, code.length + 64);
        System.arraycopy(Conscrypt.exportKeyingMaterial(tls, "adb-label\0", null, 64), 0, password, code.length, 64);
        PairingAuthCtx auth = PairingAuthCtx.createBob(password);
        try {
            DataInputStream in = new DataInputStream(tls.getInputStream());
            DataOutputStream out = new DataOutputStream(tls.getOutputStream());
            assertTrue(auth.initCipher(reply(in, out, 0, auth.getMsg())));
            byte[] id = new byte[8192];
            id[0] = 1;
            id[1] = 'a';
            byte[] peer = auth.decrypt(reply(in, out, 1, auth.encrypt(id)));
            assertEquals(8192, peer.length);
            assertEquals(0, peer[0]);
            assertTrue(new String(peer).contains(" cpyshare@android"));
        } finally { auth.destroy(); }
    }

    private static byte[] reply(DataInputStream in, DataOutputStream out, int type, byte[] message) throws IOException {
        assertEquals(1, in.readUnsignedByte());
        assertEquals(type, in.readUnsignedByte());
        assertEquals(message.length, in.readInt());
        byte[] data = new byte[message.length];
        in.readFully(data);
        out.writeByte(1);
        out.writeByte(type);
        out.writeInt(message.length);
        out.write(message);
        out.flush();
        return data;
    }
}
