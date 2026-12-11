package cn.sonic.watchnote;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONException;
import org.json.JSONObject;

final class CredentialStore {
    private static final String KEY_ALIAS = "watchnote-credentials-v1";
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final byte VERSION = 1;
    private static final Object LOCK = new Object();

    private final AtomicFile file;

    CredentialStore(Context context) {
        file = new AtomicFile(new File(context.getNoBackupFilesDir(), "accounts.enc"));
    }

    Account account(String provider, String expected) throws IOException, GeneralSecurityException, JSONException {
        synchronized (LOCK) {
            return find(read(), provider, expected);
        }
    }

    Account xfyunAccount(boolean standard, String expected) throws IOException, GeneralSecurityException, JSONException {
        synchronized (LOCK) {
            JSONObject stored = read();
            String provider = standard ? ServiceCredentials.XFYUN_STANDARD : ServiceCredentials.XFYUN_MODEL;
            Account dedicated = find(stored, provider, expected);
            return dedicated != null ? dedicated : find(stored, ServiceCredentials.XFYUN, expected);
        }
    }

    private static Account find(JSONObject stored, String provider, String expected) throws GeneralSecurityException {
        JSONObject entry = stored.optJSONObject(provider);
        if (entry == null) return null;
        for (String field : new String[] {"pending", "credentials"}) {
            JSONObject values = entry.optJSONObject(field);
            if (values == null) continue;
            Account account = new Account(provider, values);
            if (expected.isEmpty() || expected.equals(account.id)) return account;
        }
        return null;
    }

    void promoteXfyun(Account used) throws IOException, GeneralSecurityException, JSONException {
        synchronized (LOCK) {
            JSONObject entry = read().optJSONObject(used.provider);
            JSONObject pending = entry == null ? null : entry.optJSONObject("pending");
            if (pending != null && new Account(used.provider, pending).id.equals(used.id)) {
                save(used.provider, pending, true);
            }
        }
    }

    static final class Account {
        final String provider;
        final JSONObject values;
        final String id;

        Account(String provider, JSONObject values) throws GeneralSecurityException {
            this.provider = provider;
            this.values = values;
            String material = provider + "\n" + values.optString("client_id") + "\n" + values.optString("app_id")
                    + "\n" + values.optString("api_key") + "\n" + values.optString("api_secret");
            id = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8)));
        }
    }

    JSONObject statusSnapshot() throws IOException, GeneralSecurityException, JSONException {
        synchronized (LOCK) {
            JSONObject stored = read();
            JSONObject snapshot = new JSONObject();
            for (String provider : new String[] {ServiceCredentials.GETNOTE, ServiceCredentials.XFYUN,
                    ServiceCredentials.XFYUN_MODEL, ServiceCredentials.XFYUN_STANDARD}) {
                JSONObject entry = stored.optJSONObject(provider);
                String status = "unconfigured";
                if (entry != null) {
                    status = entry.has("pending") || !entry.optBoolean("verified") ? "configured" : "verified";
                }
                snapshot.put(provider, status);
            }
            return snapshot;
        }
    }

    void save(String provider, JSONObject credentials, boolean verified)
            throws IOException, GeneralSecurityException, JSONException {
        synchronized (LOCK) {
            JSONObject stored = read();
            JSONObject entry = stored.optJSONObject(provider);
            if (entry == null || verified) {
                entry = new JSONObject();
            }
            if (verified) {
                entry.put("credentials", credentials);
                entry.put("verified", true);
            } else {
                entry.put("pending", credentials);
            }
            stored.put(provider, entry);

            byte[] plaintext = stored.toString().getBytes(StandardCharsets.UTF_8);
            byte[] encrypted;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            try {
                cipher.init(Cipher.ENCRYPT_MODE, key(true));
                cipher.updateAAD(new byte[] {VERSION});
                encrypted = cipher.doFinal(plaintext);
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
            byte[] iv = cipher.getIV();
            if (iv.length != IV_LENGTH) {
                throw new GeneralSecurityException("Unexpected storage IV length");
            }
            byte[] envelope = new byte[1 + IV_LENGTH + encrypted.length];
            envelope[0] = VERSION;
            System.arraycopy(iv, 0, envelope, 1, IV_LENGTH);
            System.arraycopy(encrypted, 0, envelope, 1 + IV_LENGTH, encrypted.length);

            FileOutputStream output = file.startWrite();
            try {
                output.write(envelope);
                output.getFD().sync();
            } catch (IOException | RuntimeException error) {
                file.failWrite(output);
                throw error;
            }
            file.finishWrite(output);
            if (!MessageDigest.isEqual(envelope, file.readFully())) {
                throw new IOException("Credential storage could not be confirmed");
            }
        }
    }

    private JSONObject read() throws IOException, GeneralSecurityException, JSONException {
        byte[] bytes;
        try {
            bytes = file.readFully();
        } catch (FileNotFoundException missing) {
            if (file.getBaseFile().exists()) {
                throw missing;
            }
            return new JSONObject();
        }
        if (bytes.length < 1 + IV_LENGTH + TAG_BITS / 8 || bytes[0] != VERSION) {
            throw new IOException("Unrecognized credential storage");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(TAG_BITS, bytes, 1, IV_LENGTH));
        cipher.updateAAD(new byte[] {VERSION});
        byte[] plaintext = cipher.doFinal(bytes, 1 + IV_LENGTH, bytes.length - 1 - IV_LENGTH);
        try {
            return new JSONObject(new String(plaintext, StandardCharsets.UTF_8));
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey current = (SecretKey) store.getKey(KEY_ALIAS, null);
        if (current != null) {
            return current;
        }
        if (!create) {
            throw new GeneralSecurityException("Missing credential storage key");
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }
}
