package com.nevercry.neversaved;

import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;

import androidx.core.content.FileProvider;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public class MainActivity extends BridgeActivity {
    private static final String SECURE_PREFS = "neversaved_secure";
    private static final String SECURE_KEY_ALIAS = "neversaved_secure_key_v1";
    private static final String THUMB_KEY_ALIAS = "neversaved_thumb_key_v1";
    private static final Object SECURE_LOCK = new Object();
    private static final Object THUMB_LOCK = new Object();

    private static final String APP_PREFS = "neversaved_app";
    private static final String PREF_APP_LOCK = "app_lock_enabled";
    private static final String PREF_SCREEN_SECURE = "screen_secure_enabled";
    private static final String PREF_THUMB_ENCRYPT = "thumb_encrypt_enabled";
    private static final int REQ_APP_LOCK = 41273;

    private static final String STREAM_PREFIX = "/__ns_stream/";

    private final ConcurrentHashMap<Integer, JsStreamSession> streamSessions = new ConcurrentHashMap<>();
    private final AtomicInteger streamSeq = new AtomicInteger(1);
    volatile boolean appDestroyed = false;

    private OutputStream dlOut;
    private Uri dlUri;
    private File dlFile;
    private String dlLocation;

    private OutputStream shareOut;
    private File shareFile;
    private String shareMime;
    private String shareName;

    private NativePlayerOverlay playerOverlay;
    private int savedSystemUi = 0;
    private boolean savedSystemUiValid = false;

    private volatile boolean lockPromptShowing = false;
    private volatile boolean lockPending = false;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        SharedPreferences prefs = getSharedPreferences(APP_PREFS, MODE_PRIVATE);
        if (prefs.getBoolean(PREF_APP_LOCK, false)) lockPending = true;
        if (prefs.getBoolean(PREF_SCREEN_SECURE, false)) {
            try {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            } catch (Exception ignored) {}
        }

        if (bridge != null && bridge.getWebView() != null) {
            final WebView webView = bridge.getWebView();
            webView.addJavascriptInterface(new NativeBridge(), "NeversavedNative");
            bridge.setWebViewClient(new BridgeWebViewClient(bridge) {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    WebResourceResponse streamResponse = interceptStreamRequest(request);
                    if (streamResponse != null) return streamResponse;
                    return super.shouldInterceptRequest(view, request);
                }
            });
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        maybePromptAppLock();
    }

    @Override
    public void onStop() {
        if (playerOverlay != null) playerOverlay.pauseForBackground();
        if (isAppLockEnabledInternal() && !lockPromptShowing) lockPending = true;
        super.onStop();
    }

    @Override
    public void onBackPressed() {
        if (playerOverlay != null) {
            playerOverlay.closeByUser();
            return;
        }
        if (bridge != null && bridge.getWebView() != null && !appDestroyed) {
            try {
                bridge.getWebView().evaluateJavascript(
                    "(function(){try{return !!(window.__nsHandleBack&&window.__nsHandleBack());}catch(e){return false;}})()",
                    value -> {
                        if (!"true".equals(value)) finishFromBack();
                    }
                );
                return;
            } catch (Exception ignored) {}
        }
        finishFromBack();
    }

    private void finishFromBack() {
        if (isFinishing() || isDestroyed()) return;
        MainActivity.super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_APP_LOCK) {
            lockPromptShowing = false;
            if (resultCode == RESULT_OK) {
                lockPending = false;
            } else {
                Toast.makeText(this, "Verifikasi diperlukan untuk membuka Neversaved.", Toast.LENGTH_SHORT).show();
                finishAffinity();
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private boolean isAppLockEnabledInternal() {
        try {
            return getSharedPreferences(APP_PREFS, MODE_PRIVATE).getBoolean(PREF_APP_LOCK, false);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isDeviceSecureInternal() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            return km != null && km.isDeviceSecure();
        } catch (Exception e) {
            return false;
        }
    }

    private void maybePromptAppLock() {
        if (appDestroyed || !isAppLockEnabledInternal() || !lockPending || lockPromptShowing) return;
        if (!isDeviceSecureInternal()) {
            lockPending = false;
            return;
        }
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            if (km == null) {
                lockPending = false;
                return;
            }
            Intent intent = km.createConfirmDeviceCredentialIntent(
                "Neversaved terkunci",
                "Verifikasi perangkat untuk membuka aplikasi"
            );
            if (intent == null) {
                Toast.makeText(this, "Verifikasi perangkat tidak tersedia.", Toast.LENGTH_SHORT).show();
                finishAffinity();
                return;
            }
            lockPromptShowing = true;
            startActivityForResult(intent, REQ_APP_LOCK);
        } catch (Exception e) {
            lockPromptShowing = false;
            Toast.makeText(this, "Tidak dapat menampilkan verifikasi perangkat.", Toast.LENGTH_SHORT).show();
            finishAffinity();
        }
    }

    @Override
    public void onDestroy() {
        appDestroyed = true;
        NativePlayerOverlay overlay = playerOverlay;
        playerOverlay = null;
        if (overlay != null) {
            try {
                overlay.destroyQuietly();
            } catch (Exception ignored) {}
            try {
                ViewGroup parent = (ViewGroup) overlay.getParent();
                if (parent != null) parent.removeView(overlay);
            } catch (Exception ignored) {}
        }
        restoreSystemUi();
        try {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Exception ignored) {}
        ArrayList<JsStreamSession> open = new ArrayList<>(streamSessions.values());
        for (JsStreamSession session : open) {
            try {
                session.close();
            } catch (Exception ignored) {}
        }
        streamSessions.clear();
        cancelShareInternal();
        super.onDestroy();
    }

    private void restoreSystemUi() {
        if (!savedSystemUiValid) return;
        try {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(savedSystemUi);
        } catch (Exception ignored) {}
        savedSystemUiValid = false;
    }

    WebView currentWebView() {
        if (appDestroyed || bridge == null) return null;
        try {
            return bridge.getWebView();
        } catch (Exception e) {
            return null;
        }
    }

    void evalJs(final String js, final ValueCallback<String> cb) {
        final WebView wv = currentWebView();
        if (wv == null) {
            if (cb != null) cb.onReceiveValue(null);
            return;
        }
        try {
            boolean posted = wv.post(() -> {
                if (appDestroyed) {
                    if (cb != null) cb.onReceiveValue(null);
                    return;
                }
                try {
                    wv.evaluateJavascript(js, value -> {
                        if (cb != null) cb.onReceiveValue(value);
                    });
                } catch (Exception e) {
                    if (cb != null) cb.onReceiveValue(null);
                }
            });
            if (!posted && cb != null) cb.onReceiveValue(null);
        } catch (Exception e) {
            if (cb != null) cb.onReceiveValue(null);
        }
    }

    JsStreamSession openStreamSession(String token, long start, long end) {
        int id = streamSeq.getAndIncrement();
        long safeEnd = Math.max(start, end);
        JsStreamSession session = new JsStreamSession(this, id, token, start, safeEnd);
        streamSessions.put(id, session);
        session.dispatchStart();
        return session;
    }

    void removeStreamSession(int id, JsStreamSession session) {
        streamSessions.remove(id, session);
    }

    static String jsString(String value) {
        if (value == null) return "null";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /* ---------- Streaming WebView (fallback) ---------- */

    private WebResourceResponse interceptStreamRequest(WebResourceRequest request) {
        if (request == null) return null;
        Uri uri = request.getUrl();
        if (uri == null) return null;
        String path = uri.getPath();
        if (path == null || !path.startsWith(STREAM_PREFIX)) return null;

        String token = Uri.decode(path.substring(STREAM_PREFIX.length()));
        String sizeParam = uri.getQueryParameter("size");
        String mime = uri.getQueryParameter("mime");
        if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
        long size;
        try {
            size = Long.parseLong(sizeParam == null ? "" : sizeParam.trim());
        } catch (Exception e) {
            size = 0;
        }
        if (token == null || token.isEmpty() || size <= 0) {
            return new WebResourceResponse(
                "text/plain",
                "utf-8",
                404,
                "Not Found",
                new HashMap<>(),
                new ByteArrayInputStream(new byte[0])
            );
        }

        long start = 0;
        long end = size - 1;
        boolean partial = false;
        String rangeHeader = null;
        Map<String, String> requestHeaders = request.getRequestHeaders();
        if (requestHeaders != null) {
            for (Map.Entry<String, String> entry : requestHeaders.entrySet()) {
                if (entry.getKey() != null && "range".equalsIgnoreCase(entry.getKey())) {
                    rangeHeader = entry.getValue();
                    break;
                }
            }
        }
        if (rangeHeader != null && rangeHeader.trim().toLowerCase(Locale.US).startsWith("bytes=")) {
            try {
                String spec = rangeHeader.trim().substring(6).trim();
                int comma = spec.indexOf(',');
                if (comma >= 0) spec = spec.substring(0, comma).trim();
                int dash = spec.indexOf('-');
                if (dash < 0) throw new IllegalArgumentException("range");
                String a = spec.substring(0, dash).trim();
                String b = spec.substring(dash + 1).trim();
                if (!a.isEmpty() || !b.isEmpty()) {
                    partial = true;
                    if (a.isEmpty()) {
                        long n = Long.parseLong(b);
                        if (n <= 0) throw new IllegalArgumentException("range");
                        start = Math.max(0, size - n);
                        end = size - 1;
                    } else {
                        start = Long.parseLong(a);
                        end = b.isEmpty() ? size - 1 : Long.parseLong(b);
                    }
                    if (start < 0 || start >= size || end < start) throw new IllegalArgumentException("range");
                    if (end >= size) end = size - 1;
                }
            } catch (Exception e) {
                HashMap<String, String> headers = new HashMap<>();
                headers.put("Content-Range", "bytes */" + size);
                headers.put("Accept-Ranges", "bytes");
                headers.put("Content-Length", "0");
                return new WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    416,
                    "Range Not Satisfiable",
                    headers,
                    new ByteArrayInputStream(new byte[0])
                );
            }
        }

        long length = end - start + 1;
        int status = partial ? 206 : 200;
        String reason = partial ? "Partial Content" : "OK";
        HashMap<String, String> headers = new HashMap<>();
        headers.put("Content-Type", mime);
        headers.put("Accept-Ranges", "bytes");
        headers.put("Content-Length", String.valueOf(length));
        headers.put("Cache-Control", "no-store");
        if (partial) headers.put("Content-Range", "bytes " + start + "-" + end + "/" + size);

        String method = request.getMethod();
        if ("HEAD".equalsIgnoreCase(method)) {
            return new WebResourceResponse(
                mime,
                null,
                status,
                reason,
                headers,
                new ByteArrayInputStream(new byte[0])
            );
        }

        JsStreamSession session = openStreamSession(token, start, end);
        return new WebResourceResponse(mime, null, status, reason, headers, session);
    }

    private void notifyNativePlayerEvent(String type, long positionMs, long durationMs, String message) {
        if (appDestroyed) return;
        double posSec = Math.max(0L, positionMs) / 1000.0;
        double durSec = Math.max(0L, durationMs) / 1000.0;
        String js =
            "window.__nsNativePlayerEvent&&window.__nsNativePlayerEvent(" +
            jsString(type == null ? "closed" : type) + "," + posSec + "," + durSec + "," +
            jsString(message == null ? "" : message) + ")";
        evalJs(js, null);
    }

    private void notifyThumbEvent(String token, String base64, String error) {
        if (appDestroyed) return;
        String js =
            "window.__nsThumbEvent&&window.__nsThumbEvent(" +
            jsString(token) + "," + (base64 != null ? "true" : "false") + "," +
            jsString(base64 != null ? base64 : (error == null ? "Gagal membuat thumbnail" : error)) + ")";
        evalJs(js, null);
    }

    private void startNativePlayer(
        final String token,
        final long size,
        final String mime,
        final String name,
        final long startAtMs
    ) {
        if (appDestroyed) return;
        if (playerOverlay != null) {
            NativePlayerOverlay old = playerOverlay;
            playerOverlay = null;
            try {
                old.destroyQuietly();
            } catch (Exception ignored) {}
            try {
                ViewGroup oldParent = (ViewGroup) old.getParent();
                if (oldParent != null) oldParent.removeView(old);
            } catch (Exception ignored) {}
        }
        BridgeMediaDataSource source;
        try {
            source = new BridgeMediaDataSource(this, token, size);
        } catch (Exception e) {
            notifyNativePlayerEvent("error", 0, 0, "Sumber media tidak tersedia.");
            return;
        }
        boolean audioOnly = mime != null && mime.toLowerCase(Locale.US).startsWith("audio/");
        final NativePlayerOverlay[] holder = new NativePlayerOverlay[1];
        NativePlayerOverlay overlay = new NativePlayerOverlay(
            this,
            source,
            name,
            audioOnly,
            startAtMs,
            (type, positionMs, durationMs, error) -> runOnUiThread(() ->
                handlePlayerFinished(holder[0], type, positionMs, durationMs, error)
            )
        );
        holder[0] = overlay;
        playerOverlay = overlay;

        ViewGroup parent = null;
        try {
            parent = findViewById(android.R.id.content);
        } catch (Exception ignored) {}
        if (parent == null) {
            playerOverlay = null;
            overlay.destroyQuietly();
            notifyNativePlayerEvent("error", 0, 0, "Tampilan pemutar tidak tersedia.");
            return;
        }
        parent.addView(
            overlay,
            new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        );
        try {
            View decor = getWindow().getDecorView();
            if (!savedSystemUiValid) {
                savedSystemUi = decor.getSystemUiVisibility();
                savedSystemUiValid = true;
            }
            decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
                View.SYSTEM_UI_FLAG_FULLSCREEN |
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            );
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Exception ignored) {}
    }

    private void handlePlayerFinished(
        NativePlayerOverlay which,
        String type,
        long positionMs,
        long durationMs,
        String error
    ) {
        if (which == null) return;
        if (playerOverlay == which) {
            playerOverlay = null;
            try {
                ViewGroup parent = (ViewGroup) which.getParent();
                if (parent != null) parent.removeView(which);
            } catch (Exception ignored) {}
            restoreSystemUi();
            try {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } catch (Exception ignored) {}
            notifyNativePlayerEvent(type, positionMs, durationMs, error);
        }
    }

    /* ---------- Keystore: data aman & thumbnail terenkripsi ---------- */

    private static String messageOf(Throwable t) {
        if (t == null) return "kesalahan tidak diketahui";
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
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

        // ---------- Berbagi native (Android share sheet) ----------

        @JavascriptInterface
        public void shareBegin(String name, String mime) {
            cancelShareInternal();
            clearShareDir();
            String safe = name == null ? "file" : name.replace('/', '_').replace('\\', '_');
            if (safe.isEmpty()) safe = "file";
            File dir = new File(getCacheDir(), "share");
            if (!dir.exists()) dir.mkdirs();
            shareFile = new File(dir, safe);
            shareName = safe;
            shareMime = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
            try {
                shareOut = new FileOutputStream(shareFile);
            } catch (Exception e) {
                cancelShareInternal();
                throw new RuntimeException("Gagal menyiapkan file berbagi: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void shareWrite(String base64) {
            if (shareOut == null) throw new IllegalStateException("Berbagi belum dimulai");
            try {
                byte[] data = Base64.decode(base64, Base64.DEFAULT);
                shareOut.write(data);
            } catch (Exception e) {
                cancelShareInternal();
                throw new RuntimeException("Gagal menulis file berbagi: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void shareEnd() {
            if (shareOut == null) return;
            final File file = shareFile;
            final String mime = (shareMime == null || shareMime.isEmpty())
                ? "application/octet-stream"
                : shareMime;
            final String label = shareName == null || shareName.isEmpty() ? "file" : shareName;
            try {
                shareOut.flush();
                shareOut.close();
            } catch (Exception e) {
                cancelShareInternal();
                throw new RuntimeException("Gagal menyelesaikan file berbagi: " + e.getMessage());
            }
            shareOut = null;
            shareFile = null;
            shareMime = null;
            shareName = null;
            if (file == null || !file.exists()) return;
            final MainActivity act = MainActivity.this;
            act.runOnUiThread(() -> {
                try {
                    Uri uri = FileProvider.getUriForFile(
                        act,
                        act.getPackageName() + ".fileprovider",
                        file
                    );
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType(mime);
                    send.putExtra(Intent.EXTRA_STREAM, uri);
                    send.putExtra(Intent.EXTRA_SUBJECT, label);
                    send.setClipData(ClipData.newRawUri(label, uri));
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Intent chooser = Intent.createChooser(send, "Bagikan " + label);
                    chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    act.startActivity(chooser);
                } catch (Exception e) {
                    Toast.makeText(
                        act,
                        "Menu berbagi gagal dibuka: " + messageOf(e),
                        Toast.LENGTH_LONG
                    ).show();
                }
            });
        }

        @JavascriptInterface
        public void shareCancel() {
            cancelShareInternal();
        }

        // ---------- Streaming native ----------

        @JavascriptInterface
        public boolean streamWrite(int id, String base64) {
            JsStreamSession session = streamSessions.get(id);
            if (session == null) return false;
            try {
                byte[] data = Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT);
                return session.writeChunk(data);
            } catch (Exception e) {
                session.fail("Data stream rusak");
                return false;
            }
        }

        @JavascriptInterface
        public void streamEnd(int id) {
            JsStreamSession session = streamSessions.get(id);
            if (session != null) session.finish();
        }

        @JavascriptInterface
        public void streamFail(int id, String message) {
            JsStreamSession session = streamSessions.get(id);
            if (session != null) session.fail(message);
        }

        // ---------- Pemutar media native ----------

        @JavascriptInterface
        public boolean playMedia(String token, long size, String mime, String name, double startAtSec) {
            if (token == null || token.isEmpty() || size <= 0) return false;
            double sec = startAtSec;
            if (Double.isNaN(sec) || Double.isInfinite(sec) || sec < 0) sec = 0;
            final long startMs = Math.round(sec * 1000.0);
            final String fToken = token;
            final long fSize = size;
            final String fMime = mime;
            final String fName = name;
            runOnUiThread(() -> startNativePlayer(fToken, fSize, fMime, fName, startMs));
            return true;
        }

        @JavascriptInterface
        public void closeMedia() {
            runOnUiThread(() -> {
                if (playerOverlay != null) playerOverlay.closeByUser();
            });
        }

        @JavascriptInterface
        public boolean requestVideoThumb(final String token, final long size, final String name) {
            if (token == null || token.isEmpty() || size <= 0) return false;
            new Thread(() -> {
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                BridgeMediaDataSource ds = new BridgeMediaDataSource(MainActivity.this, token, size);
                Bitmap frame = null;
                String b64 = null;
                String error = null;
                try {
                    retriever.setDataSource(ds);
                    long durMs = 0;
                    try {
                        String d = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (d != null) durMs = Long.parseLong(d.trim());
                    } catch (Exception ignored) {}
                    long seekMs = durMs > 0 ? Math.min(Math.max(100L, durMs / 10L), 5000L) : 100L;
                    frame = retriever.getFrameAtTime(seekMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    if (frame == null) {
                        frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    }
                    if (frame != null) {
                        Bitmap out = frame;
                        int fw = frame.getWidth();
                        int fh = frame.getHeight();
                        if (fw > 480 && fh > 0) {
                            int nh = Math.max(1, Math.round(fh * (480f / (float) fw)));
                            out = Bitmap.createScaledBitmap(frame, 480, nh, true);
                        }
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        out.compress(Bitmap.CompressFormat.JPEG, 72, baos);
                        b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                        if (out != frame) out.recycle();
                    } else {
                        error = "Frame video tidak tersedia";
                    }
                } catch (Throwable t) {
                    error = messageOf(t);
                } finally {
                    if (frame != null) {
                        try {
                            frame.recycle();
                        } catch (Exception ignored) {}
                    }
                    try {
                        ds.close();
                    } catch (Exception ignored) {}
                    try {
                        retriever.release();
                    } catch (Exception ignored) {}
                }
                final String finalB64 = b64;
                final String finalError = error;
                runOnUiThread(() -> notifyThumbEvent(token, finalB64, finalError));
            }, "ns-thumb").start();
            return true;
        }

        // ---------- Privasi native ----------

        @JavascriptInterface
        public boolean isAppLockEnabled() {
            return isAppLockEnabledInternal();
        }

        @JavascriptInterface
        public boolean isDeviceSecure() {
            return isDeviceSecureInternal();
        }

        @JavascriptInterface
        public boolean setAppLockEnabled(boolean enabled) {
            if (enabled && !isDeviceSecureInternal()) return false;
            try {
                getSharedPreferences(APP_PREFS, MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREF_APP_LOCK, enabled)
                    .apply();
            } catch (Exception e) {
                return false;
            }
            if (enabled) lockPending = true;
            else lockPending = false;
            return true;
        }

        @JavascriptInterface
        public boolean isScreenSecureEnabled() {
            try {
                return getSharedPreferences(APP_PREFS, MODE_PRIVATE)
                    .getBoolean(PREF_SCREEN_SECURE, false);
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean setScreenSecureEnabled(final boolean enabled) {
            try {
                getSharedPreferences(APP_PREFS, MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREF_SCREEN_SECURE, enabled)
                    .apply();
            } catch (Exception e) {
                return false;
            }
            runOnUiThread(() -> {
                try {
                    if (enabled) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                    else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
                } catch (Exception ignored) {}
            });
            return true;
        }

        @JavascriptInterface
        public boolean isThumbEncryptionEnabled() {
            try {
                return getSharedPreferences(APP_PREFS, MODE_PRIVATE)
                    .getBoolean(PREF_THUMB_ENCRYPT, false);
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean setThumbEncryptionEnabled(boolean enabled) {
            try {
                getSharedPreferences(APP_PREFS, MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREF_THUMB_ENCRYPT, enabled)
                    .apply();
            } catch (Exception e) {
                return false;
            }
            if (!enabled) thumbCacheClear();
            return true;
        }

        // ---------- Cache thumbnail terenkripsi ----------

        @JavascriptInterface
        public boolean thumbCacheSet(String key, String value) {
            if (key == null || key.isEmpty() || value == null) return false;
            if (!isThumbEncryptionEnabledInternal()) return false;
            synchronized (THUMB_LOCK) {
                try {
                    String encrypted = encryptString(THUMB_KEY_ALIAS, value);
                    File file = new File(thumbDir(), thumbFileName(key));
                    try (FileOutputStream out = new FileOutputStream(file)) {
                        out.write(encrypted.getBytes(StandardCharsets.UTF_8));
                    }
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }
        }

        @JavascriptInterface
        public String thumbCacheGet(String key) {
            if (key == null || key.isEmpty()) return null;
            if (!isThumbEncryptionEnabledInternal()) return null;
            synchronized (THUMB_LOCK) {
                try {
                    File file = new File(thumbDir(), thumbFileName(key));
                    if (!file.exists()) return null;
                    byte[] raw = readFileBytes(file);
                    String stored = new String(raw, StandardCharsets.UTF_8);
                    return decryptString(THUMB_KEY_ALIAS, stored);
                } catch (Exception e) {
                    return null;
                }
            }
        }

        @JavascriptInterface
        public void thumbCacheRemove(String key) {
            if (key == null || key.isEmpty()) return;
            synchronized (THUMB_LOCK) {
                try {
                    File file = new File(thumbDir(), thumbFileName(key));
                    if (file.exists()) file.delete();
                } catch (Exception ignored) {}
            }
        }

        @JavascriptInterface
        public void thumbCacheClear() {
            synchronized (THUMB_LOCK) {
                try {
                    File dir = thumbDir();
                    File[] files = dir.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            try {
                                f.delete();
                            } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception ignored) {}
            }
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
                    return decryptString(SECURE_KEY_ALIAS, stored);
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
                    String encrypted = encryptString(SECURE_KEY_ALIAS, value);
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

    private boolean isThumbEncryptionEnabledInternal() {
        try {
            return getSharedPreferences(APP_PREFS, MODE_PRIVATE)
                .getBoolean(PREF_THUMB_ENCRYPT, false);
        } catch (Exception e) {
            return false;
        }
    }

    private File thumbDir() {
        File dir = new File(getFilesDir(), "ns_thumbs");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private String thumbFileName(String key) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest((key == null ? "" : key).getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.append(".bin").toString();
    }

    private static byte[] readFileBytes(File file) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private SecretKey getOrCreateSecretKey(String alias) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(alias)) {
            KeyStore.Entry entry = ks.getEntry(alias, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            ks.deleteEntry(alias);
        }
        KeyGenerator generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        );
        generator.init(
            new KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        );
        return generator.generateKey();
    }

    private String encryptString(String alias, String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey(alias));
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }

    private String decryptString(String alias, String stored) throws Exception {
        int idx = stored.indexOf(':');
        if (idx <= 0) throw new IllegalArgumentException("Format data aman tidak valid");
        byte[] iv = Base64.decode(stored.substring(0, idx), Base64.NO_WRAP);
        byte[] ct = Base64.decode(stored.substring(idx + 1), Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(alias), new GCMParameterSpec(128, iv));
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

    private void clearShareDir() {
        try {
            File dir = new File(getCacheDir(), "share");
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    try {
                        if (f.isFile()) f.delete();
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
    }

    private void cancelShareInternal() {
        if (shareOut != null) {
            try {
                shareOut.close();
            } catch (Exception ignored) {}
            shareOut = null;
        }
        if (shareFile != null) {
            try {
                if (shareFile.exists()) shareFile.delete();
            } catch (Exception ignored) {}
            shareFile = null;
        }
        shareMime = null;
        shareName = null;
    }
}
