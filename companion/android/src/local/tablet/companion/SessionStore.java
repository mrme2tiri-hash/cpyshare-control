package local.tablet.companion;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Restore only this running PC session, including after Android reclaims the process. */
final class SessionStore {
    private static final String ALIAS = "cpyshare-companion.session";
    private static String[] cached;
    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("session", Context.MODE_PRIVATE);
    }

    private static SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey)store.getKey(ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    static synchronized void clear(Context context) {
        cached = null;
        prefs(context).edit().clear().apply();
    }

    static synchronized void save(Context context, int port, String fingerprint, String token) {
        clear(context);
        cached = new String[]{Integer.toString(port), fingerprint, token};
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] data = cipher.doFinal(String.join(" ", cached).getBytes(StandardCharsets.US_ASCII));
            prefs(context).edit().putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                    .putString("data", Base64.encodeToString(data, Base64.NO_WRAP)).apply();
        } catch (Exception unavailable) {
            // Keep a memory-only session if the device's keystore is unavailable.
        }
    }

    static synchronized String[] load(Context context) {
        if (cached != null) return cached;
        SharedPreferences store = prefs(context);
        if (!store.contains("data")) return null;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] iv = Base64.decode(store.getString("iv", ""), Base64.NO_WRAP);
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            String[] value = new String(cipher.doFinal(Base64.decode(store.getString("data", ""),
                    Base64.NO_WRAP)), StandardCharsets.US_ASCII).split(" ");
            if (value.length == 3 && value[0].matches("[0-9]{5}") && value[1].matches("[0-9a-f]{64}")
                    && value[2].matches("[0-9a-f]{48}")) return cached = value;
        } catch (Exception invalid) {
            // A reset or lost key requires a new pairing.
        }
        clear(context);
        return null;
    }
    private SessionStore() {}
}
