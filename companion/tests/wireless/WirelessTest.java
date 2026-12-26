package local.tablet.companion;

import android.content.Context;
import com.tananaev.adblib.AdbProtocol;
import io.github.muntashirakon.adb.PairingPeer;
import java.io.*;
import java.net.*;
import java.security.cert.X509Certificate;
import java.util.concurrent.*;
import javax.net.ssl.*;
import org.conscrypt.Conscrypt;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class WirelessTest {
    private static void expect(InputStream in, byte[] expected) throws IOException {
        byte[] data = new byte[expected.length];
        new DataInputStream(in).readFully(data);
        assertArrayEquals(expected, data);
    }

    // Two mock sharing devices. Both must open before either sends audio.
    @Test public void concurrentLegacyStreamsHaveIndependentTraffic() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        LocalAdb.identity(c);
        CyclicBarrier opened = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<String> pcm = workers.submit(() -> sampleSource(c, opened, 192000));
            Future<String> opus = workers.submit(() -> sampleSource(c, opened, 24000));
            assertEquals("ADB · 192000 B/s · 1 packet · Max 192000 B", pcm.get(15, TimeUnit.SECONDS));
            assertEquals("ADB · 24000 B/s · 1 packet · Max 24000 B", opus.get(15, TimeUnit.SECONDS));
        } finally { workers.shutdownNow(); }
    }

    private String sampleSource(Context c, CyclicBarrier opened, int size) throws Exception {
        byte[] data = new byte[size];
        new java.util.Random(size).nextBytes(data);
        try (ServerSocket listener = new ServerSocket(0, 1, LocalAdb.target(null))) {
            listener.setSoTimeout(8000);
            FutureTask<Void> peer = new FutureTask<>(() -> {
                try (Socket source = listener.accept()) {
                    source.setSoTimeout(8000);
                    InputStream in = source.getInputStream();
                    OutputStream out = source.getOutputStream();
                    expect(in, LocalAdb.hello());
                    out.write(AdbProtocol.generateMessage(AdbProtocol.CMD_CNXN, 0x01000000, 4096, "device::\0".getBytes()));
                    expect(in, AdbProtocol.generateOpen(1, "localabstract:test"));
                    out.write(AdbProtocol.generateReady(7, 1));
                    opened.await(5, TimeUnit.SECONDS);
                    out.write(AdbProtocol.generateWrite(7, 1, data));
                    expect(in, AdbProtocol.generateReady(1, 7));
                    expect(in, AdbProtocol.generateClose(1, 7));
                }
                return null;
            });
            new Thread(peer).start();
            LocalAdb.Traffic traffic = new LocalAdb.Traffic();
            try (Socket socket = new Socket();
                 com.tananaev.adblib.AdbConnection adb = LocalAdb.connect(c, null, socket, listener.getLocalPort(), false);
                 com.tananaev.adblib.AdbStream audio = adb.open("localabstract:test")) {
                expect(LocalAdb.reader(audio, traffic), data);
            } finally { peer.get(10, TimeUnit.SECONDS); }
            return traffic.sample(1000);
        }
    }

    @Test public void pairAndChangeModesOnEncryptedConnection() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        LocalAdb.identity(c);
        SSLContext server = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider());
        X509KeyManager client = (X509KeyManager) WirelessAdb.keys(c)[0];
        assertEquals("adb", client.chooseClientAlias(new String[]{"RSA"},
                new java.security.Principal[]{new javax.security.auth.x500.X500Principal("CN=other")}, null));
        java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
        store.load(null);
        store.setKeyEntry("peer", client.getPrivateKey("adb"), new char[0], client.getCertificateChain("adb"));
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store, new char[0]);
        server.init(managers.getKeyManagers(), new TrustManager[]{new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] chain, String type) { assertTrue(chain.length > 0); }
            public void checkServerTrusted(X509Certificate[] chain, String type) { fail(); }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, null);
        byte[] burst = new byte[1048576];
        new java.util.Random(1).nextBytes(burst);
        for (String request : new String[]{"pair", "localabstract:test", "tcpip:5555", "usb:"}) {
            try (ServerSocket listener = new ServerSocket(0, 1, LocalAdb.target(null))) {
                int port = listener.getLocalPort();
                listener.setSoTimeout(10000);
                boolean pair = request.equals("pair");
                FutureTask<Void> peer = new FutureTask<>(() -> {
                    try (Socket s = listener.accept()) {
                        s.setSoTimeout(8000);
                        if (!pair) {
                            expect(s.getInputStream(), AdbProtocol.generateMessage(AdbProtocol.CMD_CNXN, 0x01000000, 1048576, AdbProtocol.CONNECT_PAYLOAD));
                            byte[] stls = AdbProtocol.generateMessage(0x534c5453, 0x01000000, 0, null);
                            s.getOutputStream().write(stls);
                            expect(s.getInputStream(), stls);
                        }
                        try (SSLSocket tls = (SSLSocket) server.getSocketFactory().createSocket(s, "127.0.0.1", port, true)) {
                            tls.setUseClientMode(false);
                            tls.setNeedClientAuth(true);
                            tls.startHandshake();
                            if (pair) PairingPeer.accept(tls, "012345".getBytes());
                            else {
                                OutputStream out = tls.getOutputStream();
                                out.write(AdbProtocol.generateMessage(AdbProtocol.CMD_CNXN, 0x01000000, 4096, "device::\0".getBytes()));
                                expect(tls.getInputStream(), AdbProtocol.generateOpen(1, request));
                                out.write(AdbProtocol.generateReady(7, 1));
                                out.write(AdbProtocol.generateWrite(7, 1, request.startsWith("localabstract") ? burst : "restarting".getBytes()));
                                expect(tls.getInputStream(), AdbProtocol.generateReady(1, 7));
                                if (request.startsWith("localabstract")) expect(tls.getInputStream(), AdbProtocol.generateClose(1, 7));
                            }
                        }
                    }
                    return null;
                });
                new Thread(peer).start();
                try {
                    if (pair) {
                        byte[] code = "012345".getBytes();
                        WirelessAdb.pair(c, LocalAdb.target(null), port, code);
                        assertArrayEquals(new byte[6], code);
                        assertTrue(WirelessAdb.paired(c, "127.0.0.1"));
                    } else if (request.startsWith("localabstract")) {
                        try (Socket socket = new Socket();
                             com.tananaev.adblib.AdbConnection adb = LocalAdb.connect(c, null, socket, port, true)) {
                            try (com.tananaev.adblib.AdbStream audio = adb.open(request)) {
                                LocalAdb.Traffic traffic = new LocalAdb.Traffic();
                                expect(LocalAdb.reader(audio, traffic), burst);
                                assertEquals("ADB · 524288 B/s · 1 packet · Max 1048576 B", traffic.sample(2000));
                                assertEquals("ADB · 0 B/s · 0 packets · Max 0 B", traffic.sample(2000));
                            }
                        }
                    } else LocalAdb.configure(c, null, port, true, request.startsWith("tcpip"));
                } finally { peer.get(12, TimeUnit.SECONDS); }
            }
        }
    }
}
