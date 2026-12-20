package com.nevercry.neversaved;

import android.media.MediaDataSource;

import java.io.IOException;

/**
 * MediaDataSource acak (random-access) untuk MediaPlayer/MediaMetadataRetriever
 * yang mengambil potongan byte langsung dari halaman web (stream Telegram
 * terdekripsi). Tidak perlu mengunduh seluruh file lebih dulu dan tidak
 * bergantung pada Service Worker atau pemutar <video> WebView.
 */
final class BridgeMediaDataSource extends MediaDataSource {
    private final MainActivity host;
    private final String token;
    private final long size;
    private final Object lock = new Object();

    private volatile JsStreamSession session;
    private volatile long nextPosition = -1;
    private volatile boolean closed = false;

    BridgeMediaDataSource(MainActivity host, String token, long size) {
        this.host = host;
        this.token = token == null ? "" : token;
        this.size = Math.max(0L, size);
    }

    @Override
    public int readAt(long position, byte[] buffer, int offset, int length) throws IOException {
        if (closed) return -1;
        if (position < 0) throw new IOException("Posisi media tidak valid");
        if (position >= size) return -1;
        if (buffer == null) throw new NullPointerException();
        if (offset < 0 || length < 0 || offset + length > buffer.length) {
            throw new IndexOutOfBoundsException();
        }
        if (length == 0) return 0;

        int want = (int) Math.min((long) length, size - position);
        synchronized (lock) {
            if (closed) return -1;
            if (session == null || nextPosition != position) {
                closeSessionLocked();
                session = host.openStreamSession(token, position, size - 1);
                nextPosition = position;
            }
            int total = 0;
            while (total < want) {
                if (closed) return total > 0 ? total : -1;
                JsStreamSession current = session;
                if (current == null) break;
                int n;
                try {
                    n = current.read(buffer, offset + total, want - total);
                } catch (IOException e) {
                    if (!closed) {
                        closeSessionLocked();
                        throw e;
                    }
                    return total > 0 ? total : -1;
                }
                if (n <= 0) break;
                total += n;
            }
            if (closed) return total > 0 ? total : -1;
            if (total > 0) {
                nextPosition = position + total;
                return total;
            }
            closeSessionLocked();
            return -1;
        }
    }

    private void closeSessionLocked() {
        JsStreamSession current = session;
        session = null;
        nextPosition = -1;
        if (current != null) {
            try {
                current.close();
            } catch (Exception ignored) {}
        }
    }

    @Override
    public long getSize() {
        return size;
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        JsStreamSession current = session;
        session = null;
        nextPosition = -1;
        if (current != null) {
            try {
                current.close();
            } catch (Exception ignored) {}
        }
    }
}
