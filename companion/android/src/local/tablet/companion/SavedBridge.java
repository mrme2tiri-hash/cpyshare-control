package local.tablet.companion;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.SSLSocket;

/** Separate from the time-limited, Android-to-Android pairing. */
final class SavedBridge {
    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("pcAudioBridge", Context.MODE_PRIVATE);
    }
    static boolean exists(Context c) { return prefs(c).contains("data"); }

    static void save(Context c, AudioInvite offer, byte[] token) throws Exception {
        if (!offer.enroll || token.length != 16) throw new IOException("Unexpected bridge");
        String code = "cpyb/" + offer.address.getHostAddress() + "/" + offer.port + "/"
                + offer.pin + "/" + AudioServer.hex(token);
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, AudioPair.key());
        aes.updateAAD("bridge-v1".getBytes(StandardCharsets.US_ASCII));
        byte[] ciphertext = aes.doFinal(code.getBytes(StandardCharsets.US_ASCII));
        if (!prefs(c).edit().putString("iv", Base64.encodeToString(aes.getIV(), Base64.NO_WRAP))
                .putString("data", Base64.encodeToString(ciphertext, Base64.NO_WRAP)).commit())
            throw new IOException("Unable to save bridge");
    }

    static AudioInvite load(Context c) throws Exception {
        SharedPreferences p = prefs(c);
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.DECRYPT_MODE, AudioPair.key(), new GCMParameterSpec(128,
                Base64.decode(p.getString("iv", ""), Base64.NO_WRAP)));
        aes.updateAAD("bridge-v1".getBytes(StandardCharsets.US_ASCII));
        return new AudioInvite(new String(aes.doFinal(Base64.decode(p.getString("data", ""),
                Base64.NO_WRAP)), StandardCharsets.US_ASCII));
    }

    static boolean forget(Context c) {
        try {
            AudioInvite saved = load(c);
            try (SSLSocket client = (SSLSocket)Link.socket(saved.pin)) {
                client.connect(new InetSocketAddress(saved.address, saved.port), 3000);
                client.setSoTimeout(3000);
                client.startHandshake();
                client.getOutputStream().write(saved.request());
                client.getOutputStream().write(2);
                return client.getInputStream().read() == 'O' && client.getInputStream().read() == 'K';
            }
        } catch (Exception offline) { return false; }
        finally { prefs(c).edit().clear().commit(); }
    }
}
