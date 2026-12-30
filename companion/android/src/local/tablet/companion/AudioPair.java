package local.tablet.companion;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** One optional peer per role. Saved credentials never enter QR codes or intents. */
final class AudioPair {
    private static final String KEY = "cpyshare.direct.pairs";
    static final int UNTIL_REMOVED = AudioInvite.UNTIL_REMOVED;
    static final int[] MINUTES = {60, 1440, 10080, UNTIL_REMOVED};
    static final String[] LABELS = {"1 hour", "24 hours", "7 days", "Until removed"};

    static String label(int minutes) {
        for (int i = 0; i < MINUTES.length; i++) if (MINUTES[i] == minutes) return LABELS[i];
        throw new IllegalArgumentException("Invalid pairing duration");
    }

    private static SharedPreferences prefs(Context c, boolean sending) {
        return c.getSharedPreferences(sending ? "directReceiver" : "directSender", Context.MODE_PRIVATE);
    }
    static synchronized void forget(Context c, boolean sending) {
        prefs(c, sending).edit().clear().apply();
    }

    static long expiryAt(long start, int minutes) {
        return minutes == UNTIL_REMOVED ? Long.MAX_VALUE : start + minutes * 60000L;
    }

    static boolean valid(long start, long end, long now) {
        if (start <= 0 || now < start || now >= end) return false;
        for (int minutes : MINUTES) if (end == expiryAt(start, minutes)) return true;
        return false;
    }

    static synchronized long expiry(Context c, boolean sending) {
        SharedPreferences p = prefs(c, sending);
        long end = p.getLong("end", 0);
        if (valid(p.getLong("start", 0), end, System.currentTimeMillis())) return end;
        if (end != 0) forget(c, sending);
        return 0;
    }

    static synchronized SecretKey key() throws Exception {
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        if (keys.containsAlias(KEY)) return (SecretKey)keys.getKey(KEY, null);
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return g.generateKey();
    }

    static byte[] binding(boolean sending, long start, long end) {
        return ("direct-v1/" + sending + "/" + start + "/" + end).getBytes(StandardCharsets.US_ASCII);
    }

    static synchronized void save(Context c, boolean sending, AudioInvite offer, String token) throws Exception {
        save(prefs(c, sending), sending, offer, token, key());
    }

    static void save(SharedPreferences store, boolean sending, AudioInvite offer, String token,
                     SecretKey key) throws Exception {
        label(offer.minutes);
        String data = "cpy1/" + offer.address.getHostAddress() + "/" + offer.port + "/" + offer.pin + "/" + token;
        new AudioInvite(data);
        long start = System.currentTimeMillis(), end = expiryAt(start, offer.minutes);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(binding(sending, start, end));
        byte[] encrypted = cipher.doFinal(data.getBytes(StandardCharsets.US_ASCII));
        if (!store.edit().putLong("start", start).putLong("end", end)
                .putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString("data", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
            throw new IOException("Unable to save pairing");
    }

    static AudioInvite load(Context c, boolean sending) throws Exception {
        return load(prefs(c, sending), sending, key());
    }

    static AudioInvite load(SharedPreferences p, boolean sending, SecretKey key) throws Exception {
        long start = p.getLong("start", 0), end = p.getLong("end", 0);
        if (!valid(start, end, System.currentTimeMillis())) throw new IOException("Pairing expired");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128,
                Base64.decode(p.getString("iv", ""), Base64.NO_WRAP)));
        cipher.updateAAD(binding(sending, start, end));
        return new AudioInvite(new String(cipher.doFinal(Base64.decode(p.getString("data", ""),
                Base64.NO_WRAP)), StandardCharsets.US_ASCII));
    }
}
