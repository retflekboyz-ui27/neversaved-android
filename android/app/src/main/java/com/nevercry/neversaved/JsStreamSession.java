package com.nevercry.neversaved;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;

/**
 * Satu sesi pengambilan byte file (terdekripsi) dari halaman web lewat
 * __nsNativeStreamStart / __nsNativeStreamPull dan NeversavedNative.streamWrite.
 *
 * Dipakai oleh dua konsumen native:
 *  - BridgeMediaDataSource (MediaPlayer / MediaMetadataRetriever), dan
 *  - WebResourceResponse untuk jalur streaming WebView (fallback/webview).
 */
final class JsStreamSession extends InputStream {
    private static final int MAX_PENDING = 3;
    private static final long EST_CHUNK = 512L * 1024L;
    private static final long HIGH_WATER = 2L * 1024L * 1024L;
    private static final long TIMEOUT_MS = 45000L;

    private final MainActivity host;
    private final int id;
    private final String token;
    private final long start;
    private final long end;
    private final Object lock = new Object();
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();

    private int headOffset = 0;
    private long bufferedBytes = 0;
    private int pendingPulls = 0;
    private boolean ended = false;
    private boolean closed = false;
    private String error = null;
    private long lastActivity = System.currentTimeMillis();

    JsStreamSession(MainActivity host, int id, String token, long start, long end) {
        this.host = host;
        this.id = id;
        this.token = token == null ? "" : token;
        this.start = start;
        this.end = end;
    }

    int getId() {
        return id;
    }

    void dispatchStart() {
        if (host == null) {
            fail("Host tidak tersedia");
            return;
        }
        String js =
            "(function(){try{return !!(window.__nsNativeStreamStart&&window.__nsNativeStreamStart(" +
            id + "," + MainActivity.jsString(token) + "," + start + "," + end +
            "));}catch(e){return false;}})()";
        host.evalJs(js, value -> {
            if (!"true".equals(value)) fail("Stream belum siap");
        });
    }

    private void dispatchPull() {
        if (host == null) {
            fail("Host tidak tersedia");
            return;
        }
        String js =
            "(function(){try{return !!(window.__nsNativeStreamPull&&window.__nsNativeStreamPull(" +
            id + "));}catch(e){return false;}})()";
        host.evalJs(js, value -> {
            if (!"true".equals(value)) fail("Stream tidak merespons");
        });
    }

    private void dispatchCancel() {
        if (host == null) return;
        String js =
            "(function(){try{if(window.__nsNativeStreamCancel)window.__nsNativeStreamCancel(" +
            id + ");}catch(e){}})()";
        host.evalJs(js, null);
    }

    private void requestMoreIfNeeded() {
        int count = 0;
        synchronized (lock) {
            if (closed || ended || error != null) return;
            while (
                pendingPulls < MAX_PENDING &&
                bufferedBytes + (long) pendingPulls * EST_CHUNK < HIGH_WATER
            ) {
                pendingPulls++;
                count++;
            }
        }
        for (int i = 0; i < count; i++) dispatchPull();
    }

    boolean writeChunk(byte[] data) {
        if (host == null) return false;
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
            if (closed) return;
            ended = true;
            lock.notifyAll();
        }
        if (host != null) host.removeStreamSession(id, this);
    }

    void fail(String message) {
        synchronized (lock) {
            if (closed) return;
            if (error == null) error = message == null ? "Stream gagal" : message;
            lock.notifyAll();
        }
        if (host != null) host.removeStreamSession(id, this);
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
                if (System.currentTimeMillis() - lastActivity > TIMEOUT_MS) {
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
                ended = true;
                lock.notifyAll();
                changed = true;
            }
        }
        if (changed) {
            if (host != null) host.removeStreamSession(id, this);
            dispatchCancel();
        }
    }
}
