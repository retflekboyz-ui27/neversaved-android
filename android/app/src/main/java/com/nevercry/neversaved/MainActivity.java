package com.nevercry.neversaved;

import android.content.ContentValues;
import android.content.SharedPreferences;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import com.getcapacitor.BridgeActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public class MainActivity extends BridgeActivity {
    private static final String SECURE_PREFS = "neversaved_secure";
    private static final String SECURE_KEY_ALIAS = "neversaved_secure_key_v1";
    private static final Object SECURE_LOCK = new Object();

    private OutputStream dlOut;
    private Uri dlUri;
    private File dlFile;
    private String dlLocation;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (bridge != null && bridge.getWebView() != null) {
            bridge.getWebView().addJavascriptInterface(new NativeBridge(), "NeversavedNative");
        }
    }

    public class NativeBridge {
        // ---------- Unduhan native ----------

        @JavascriptInterface
        public void begin(String name, String mime) {
            cancelInternal();
            String safe = name == null ? "file" : name.replace('/', '_').replace('\\', '_');
            if (safe.isEmpty()) safe = "file";
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, safe);
                    values.put(
                        MediaStore.Downloads.MIME_TYPE,
                        mime == null || mime.isEmpty() ? "application/octet-stream" : mime
                    );
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Neversaved");
                    values.put(MediaStore.Downloads.IS_PENDING, 1);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) throw new IllegalStateException("MediaStore insert failed");
                    dlUri = uri;
                    dlOut = getContentResolver().openOutputStream(uri);
                    dlLocation = "Download/Neversaved/" + safe;
                } else {
                    File dir = new File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "Neversaved"
                    );
                    if (!dir.exists()) dir.mkdirs();
                    File target = new File(dir, safe);
                    if (dir.canWrite()) {
                        dlLocation = "Download/Neversaved/" + safe;
                    } else {
                        target = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), safe);
                        if (target.getParentFile() != null) target.getParentFile().mkdirs();
                        dlLocation = "folder aplikasi/" + safe;
                    }
                    dlFile = target;
                    dlOut = new FileOutputStream(dlFile);
                }
                if (dlOut == null) throw new IllegalStateException("Output stream unavailable");
            } catch (Exception e) {
                cancelInternal();
                throw new RuntimeException("Gagal membuka file: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void write(String base64) {
            if (dlOut == null) throw new IllegalStateException("Unduhan belum dimulai");
            try {
                byte[] data = Base64.decode(base64, Base64.DEFAULT);
                dlOut.write(data);
            } catch (Exception e) {
                cancelInternal();
                throw new RuntimeException("Gagal menulis file: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void end() {
            if (dlOut == null) return;
            try {
                dlOut.flush();
                dlOut.close();
                dlOut = null;
                if (dlUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(dlUri, values, null, null);
                } else if (dlFile != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    MediaScannerConnection.scanFile(
                        getApplicationContext(),
                        new String[] { dlFile.getAbsolutePath() },
                        null,
                        null
                    );
                }
                final String msg = "Tersimpan di " + (dlLocation == null ? "Download/Neversaved" : dlLocation);
                final MainActivity act = MainActivity.this;
                act.runOnUiThread(() -> Toast.makeText(act, msg, Toast.LENGTH_LONG).show());
                dlUri = null;
                dlFile = null;
                dlLocation = null;
            } catch (Exception e) {
                cancelInternal();
                throw new RuntimeException("Gagal menyelesaikan file: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void cancel() {
            cancelInternal();
        }

        // ---------- Penyimpanan aman (Android Keystore AES-GCM) ----------
        // Dipakai web app untuk menyimpan sesi login dan kunci drive terenkripsi
        // di SharedPreferences, supaya membuka ulang APK tidak meminta sandi lagi.

        @JavascriptInterface
        public String secureGet(String name) {
            if (name == null || name.isEmpty()) return null;
            synchronized (SECURE_LOCK) {
                try {
                    SharedPreferences prefs = getSharedPreferences(SECURE_PREFS, MODE_PRIVATE);
                    String stored = prefs.getString("k_" + name, null);
                    if (stored == null) return null;
                    return secureDecrypt(stored);
                } catch (Exception e) {
                    return null;
                }
            }
        }

        @JavascriptInterface
        public boolean secureSet(String name, String value) {
            if (name == null || name.isEmpty() || value == null) return false;
            synchronized (SECURE_LOCK) {
                try {
                    String encrypted = secureEncrypt(value);
                    SharedPreferences prefs = getSharedPreferences(SECURE_PREFS, MODE_PRIVATE);
                    return prefs.edit().putString("k_" + name, encrypted).commit();
                } catch (Exception e) {
                    return false;
                }
            }
        }

        @JavascriptInterface
        public void secureRemove(String name) {
            if (name == null || name.isEmpty()) return;
            synchronized (SECURE_LOCK) {
                try {
                    SharedPreferences prefs = getSharedPreferences(SECURE_PREFS, MODE_PRIVATE);
                    prefs.edit().remove("k_" + name).commit();
                } catch (Exception ignored) {}
            }
        }
    }

    private SecretKey getOrCreateSecretKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(SECURE_KEY_ALIAS)) {
            KeyStore.Entry entry = ks.getEntry(SECURE_KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            ks.deleteEntry(SECURE_KEY_ALIAS);
        }
        KeyGenerator generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        );
        generator.init(
            new KeyGenParameterSpec.Builder(
                SECURE_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        );
        return generator.generateKey();
    }

    private String secureEncrypt(String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey());
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }

    private String secureDecrypt(String stored) throws Exception {
        int idx = stored.indexOf(':');
        if (idx <= 0) throw new IllegalArgumentException("Format data aman tidak valid");
        byte[] iv = Base64.decode(stored.substring(0, idx), Base64.NO_WRAP);
        byte[] ct = Base64.decode(stored.substring(idx + 1), Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
    }

    private void cancelInternal() {
        if (dlOut != null) {
            try {
                dlOut.close();
            } catch (Exception ignored) {}
            dlOut = null;
        }
        if (dlUri != null) {
            try {
                getContentResolver().delete(dlUri, null, null);
            } catch (Exception ignored) {}
            dlUri = null;
        }
        if (dlFile != null) {
            try {
                if (dlFile.exists()) dlFile.delete();
            } catch (Exception ignored) {}
            dlFile = null;
        }
        dlLocation = null;
    }
}
