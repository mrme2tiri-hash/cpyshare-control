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
    private static volatile String[] cached;
    static boolean hasCachedSession() { return cached != null; }
    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("session", Context.MODE_PRIVATE);
    }

    private static String signer(Context context) {
        try {
            android.content.pm.Signature[] signatures = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo.getApkContentsSigners();
            if (signatures.length == 1)
                return AudioServer.hex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(signatures[0].toByteArray()));
        } catch (Exception unavailable) { }
        return "";
    }

    static synchronized boolean previousBuild(Context context) {
        SharedPreferences store = prefs(context);
        if (!store.contains("data")) return false;
        String old = store.getString("signer", "");
        // Migrate only the verified public 0.9.1 lineage. The PC must also
        // approve the original, unexpired lease and prove its pinned identity.
        if (old.isEmpty() && store.getLong("build", -1) == 25)
            old = "422c3fd1a7bdac9240e03f8f65a475c7b14cf8d9b1f23b741056f7ab7c8fbab7";
        return old.isEmpty() || !old.equals(signer(context));
    }

    // Another MainActivity can receive a new pairing while this one is behind
    // Audio streaming. Never send commands with that older activity's token.
    static boolean current(String token) {
        String[] session = cached;
        return session == null ? token == null : session[2].equals(token);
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
            prefs(context).edit().putString("signer", signer(context)).putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                    .putString("data", Base64.encodeToString(data, Base64.NO_WRAP)).apply();
        } catch (Exception unavailable) {
            // Keep a memory-only session if the device's keystore is unavailable.
        }
    }

    static synchronized String[] load(Context context) {
        if (cached != null) return cached;
        if (previousBuild(context)) {
            clear(context);
            return null;
        }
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
