package com.nevercry.neversaved;

import android.content.ContentValues;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import com.getcapacitor.BridgeActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

public class MainActivity extends BridgeActivity {
    private OutputStream dlOut;
    private Uri dlUri;
    private File dlFile;
    private String dlLocation;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (bridge != null && bridge.getWebView() != null) {
            bridge.getWebView().addJavascriptInterface(new DownloadBridge(), "NeversavedNative");
        }
    }

    private class DownloadBridge {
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
