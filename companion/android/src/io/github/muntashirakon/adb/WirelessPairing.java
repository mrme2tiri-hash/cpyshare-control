package io.github.muntashirakon.adb;

import java.io.*;
import java.util.Arrays;
import javax.net.ssl.SSLSocket;
import org.conscrypt.Conscrypt;

/** ADB pairing v1 over a caller-owned, timeout-bounded socket.
 * In this package to delegate the entire PAKE to libadb's PairingAuthCtx. */
public final class WirelessPairing {
    private static final int PEER_SIZE = 8192;

    public static void pair(SSLSocket tls, byte[] code, byte[] publicKey) throws IOException {
        byte[] binding = Conscrypt.exportKeyingMaterial(tls, "adb-label\0", null, 64);
        if (binding == null) throw new IOException("Missing TLS binding");
        byte[] password = Arrays.copyOf(code, code.length + binding.length);
        System.arraycopy(binding, 0, password, code.length, binding.length);
        PairingAuthCtx auth;
        try { auth = PairingAuthCtx.createAlice(password); }
        finally { Arrays.fill(password, (byte)0); }
        if (auth == null) throw new IOException("Pairing unavailable");
        try {
            byte[] hello = auth.getMsg();
            if (!auth.initCipher(exchange(tls, 0, hello))) throw new IOException("Pairing failed");
            byte[] info = new byte[PEER_SIZE]; // Type 0 = ADB RSA public key.
            System.arraycopy(publicKey, 0, info, 1, publicKey.length);
            byte[] peer = auth.decrypt(exchange(tls, 1, auth.encrypt(info)));
            if (peer == null || peer.length != PEER_SIZE || peer[0] != 1)
                throw new IOException("Missing authenticated device ID");
        } finally { auth.destroy(); }
    }

    private static byte[] exchange(SSLSocket tls, int type, byte[] bytes) throws IOException {
        if (bytes == null) throw new IOException("Pairing failed");
        DataOutputStream out = new DataOutputStream(tls.getOutputStream());
        out.writeByte(1);
        out.writeByte(type);
        out.writeInt(bytes.length);
        out.write(bytes);
        out.flush();
        DataInputStream in = new DataInputStream(tls.getInputStream());
        if (in.readUnsignedByte() != 1 || in.readUnsignedByte() != type || in.readInt() != bytes.length)
            throw new IOException("Unexpected pairing response");
        byte[] response = new byte[bytes.length];
        in.readFully(response);
        return response;
    }
}
