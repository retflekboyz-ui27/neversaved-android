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
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.widget.Toast;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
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
    private static final Object SECURE_LOCK = new Object();

    private static final String STREAM_PREFIX = "/__ns_stream/";
    private static final int STREAM_MAX_PENDING = 3;
    private static final long STREAM_EST_CHUNK = 512L * 1024L;
    private static final long STREAM_HIGH_WATER = 2L * 1024L * 1024L;
    private static final long STREAM_TIMEOUT_MS = 45000L;

    private final ConcurrentHashMap<Integer, StreamSession> streamSessions = new ConcurrentHashMap<>();
    private final AtomicInteger streamSeq = new AtomicInteger(1);
    private volatile boolean destroyed = false;

    private OutputStream dlOut;
    private Uri dlUri;
    private File dlFile;
    private String dlLocation;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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
    public void onBackPressed() {
        if (bridge != null && bridge.getWebView() != null && !destroyed) {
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
    public void onDestroy() {
        destroyed = true;
        ArrayList<StreamSession> open = new ArrayList<>(streamSessions.values());
        for (StreamSession session : open) {
            try {
                session.close();
            } catch (Exception ignored) {}
        }
        streamSessions.clear();
        super.onDestroy();
    }

    private WebView currentWebView() {
        if (destroyed || bridge == null) return null;
        try {
            return bridge.getWebView();
        } catch (Exception e) {
            return null;
        }
    }

    private void failSession(int id, String message) {
        StreamSession session = streamSessions.get(id);
        if (session != null) session.fail(message);
    }

    private static String jsString(String value) {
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
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /* ---------- Streaming native (pengganti Service Worker di APK) ---------- */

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
        if (rangeHeader != null && rangeHeader.trim().toLowerCase().startsWith("bytes=")) {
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

        int id = streamSeq.getAndIncrement();
        StreamSession session = new StreamSession(id, token, start, end);
        streamSessions.put(id, session);
        session.dispatchStart();
        return new WebResourceResponse(mime, null, status, reason, headers, session);
    }

    private final class StreamSession extends InputStream {
        final int id;
        final String token;
        final long start;
        final long end;
        final Object lock = new Object();
        final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        int headOffset = 0;
        long bufferedBytes = 0;
        int pendingPulls = 0;
        boolean ended = false;
        boolean closed = false;
        String error = null;
        long lastActivity = System.currentTimeMillis();

        StreamSession(int id, String token, long start, long end) {
            this.id = id;
            this.token = token;
            this.start = start;
            this.end = end;
        }

        void dispatchStart() {
            final WebView wv = currentWebView();
            if (wv == null) {
                fail("WebView tidak tersedia");
                return;
            }
            final String js =
                "(function(){try{return !!(window.__nsNativeStreamStart&&window.__nsNativeStreamStart(" +
                id + "," + jsString(token) + "," + start + "," + end +
                "));}catch(e){return false;}})()";
            try {
                wv.post(() -> {
                    if (destroyed) {
                        fail("Aplikasi ditutup");
                        return;
                    }
                    try {
                        wv.evaluateJavascript(js, value -> {
                            if (!"true".equals(value)) fail("Stream belum siap");
                        });
                    } catch (Exception e) {
                        fail("Stream gagal dimulai");
                    }
                });
            } catch (Exception e) {
                fail("Stream gagal dimulai");
            }
        }

        void dispatchPull() {
            final WebView wv = currentWebView();
            if (wv == null) {
                fail("WebView tidak tersedia");
                return;
            }
            final String js =
                "(function(){try{return !!(window.__nsNativeStreamPull&&window.__nsNativeStreamPull(" +
                id + "));}catch(e){return false;}})()";
            try {
                wv.post(() -> {
                    boolean open;
                    synchronized (lock) {
                        open = !closed && error == null && !ended;
                        if (!open) {
                            pendingPulls = Math.max(0, pendingPulls - 1);
                        }
                    }
                    if (!open) return;
                    if (destroyed) {
                        fail("Aplikasi ditutup");
                        return;
                    }
                    try {
                        wv.evaluateJavascript(js, value -> {
                            if (!"true".equals(value)) fail("Stream tidak merespons");
                        });
                    } catch (Exception e) {
                        fail("Stream gagal");
                    }
                });
            } catch (Exception e) {
                fail("Stream gagal");
            }
        }

        void requestMoreIfNeeded() {
            int count = 0;
            synchronized (lock) {
                if (closed || ended || error != null) return;
                while (
                    pendingPulls < STREAM_MAX_PENDING &&
                    bufferedBytes + (long) pendingPulls * STREAM_EST_CHUNK < STREAM_HIGH_WATER
                ) {
                    pendingPulls++;
                    count++;
                }
            }
            for (int i = 0; i < count; i++) dispatchPull();
        }

        boolean writeChunk(byte[] data) {
            synchronized (lock) {
                if (closed) return false;
                pendingPulls = Math.max(0, pendingPulls - 1);
                if (data != null && data.length > 0) {
                    queue.addLast(data);
                    bufferedBytes += data.length;
                    lastActivity = System.currentTimeMillis();
                }
                lock.notifyAll();
            }
            requestMoreIfNeeded();
            return true;
        }

        void finish() {
            synchronized (lock) {
                ended = true;
                lock.notifyAll();
            }
            streamSessions.remove(id, this);
        }

        void fail(String message) {
            synchronized (lock) {
                if (closed) return;
                if (error == null) error = message == null ? "Stream gagal" : message;
                lock.notifyAll();
            }
            streamSessions.remove(id, this);
        }

        void dispatchCancel() {
            final WebView wv = currentWebView();
            if (wv == null) return;
            final String js =
                "(function(){try{if(window.__nsNativeStreamCancel)window.__nsNativeStreamCancel(" +
                id + ");}catch(e){}})()";
            try {
                wv.post(() -> {
                    if (destroyed) return;
                    try {
                        wv.evaluateJavascript(js, null);
                    } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException();
            if (off < 0 || len < 0 || off + len > b.length) throw new IndexOutOfBoundsException();
            if (len == 0) return 0;
            int copied;
            synchronized (lock) {
                while (true) {
                    if (closed) return -1;
                    if (bufferedBytes > 0) {
                        byte[] head = queue.peekFirst();
                        if (head == null) {
                            bufferedBytes = 0;
                            headOffset = 0;
                            continue;
                        }
                        int avail = head.length - headOffset;
                        copied = Math.min(len, avail);
                        System.arraycopy(head, headOffset, b, off, copied);
                        headOffset += copied;
                        bufferedBytes -= copied;
                        if (headOffset >= head.length) {
                            queue.removeFirst();
                            headOffset = 0;
                        }
                        lastActivity = System.currentTimeMillis();
                        break;
                    }
                    if (error != null) throw new IOException(error);
                    if (ended) return -1;
                    if (System.currentTimeMillis() - lastActivity > STREAM_TIMEOUT_MS) {
                        error = "Koneksi streaming terlalu lama";
                        lock.notifyAll();
                        throw new IOException(error);
                    }
                    requestMoreIfNeeded();
                    try {
                        lock.wait(1000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Stream dihentikan");
                    }
                }
            }
            requestMoreIfNeeded();
            return copied;
        }

        @Override
        public int available() {
            synchronized (lock) {
                return (int) Math.min(Integer.MAX_VALUE, bufferedBytes);
            }
        }

        @Override
        public void close() {
            boolean changed = false;
            synchronized (lock) {
                if (!closed) {
                    closed = true;
                    queue.clear();
                    headOffset = 0;
                    bufferedBytes = 0;
                    lock.notifyAll();
                    changed = true;
                }
            }
            if (changed) {
                streamSessions.remove(id, this);
                dispatchCancel();
            }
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

        // ---------- Streaming native (video/audio via Range request) ----------

        @JavascriptInterface
        public boolean streamWrite(int id, String base64) {
            StreamSession session = streamSessions.get(id);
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
            StreamSession session = streamSessions.get(id);
            if (session != null) session.finish();
        }

        @JavascriptInterface
        public void streamFail(int id, String message) {
            StreamSession session = streamSessions.get(id);
            if (session != null) session.fail(message);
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
