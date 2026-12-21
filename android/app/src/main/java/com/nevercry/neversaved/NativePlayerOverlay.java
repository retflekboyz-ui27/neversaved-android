package com.nevercry.neversaved;

import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.io.IOException;

/**
 * Pemutar media native Android berbasis ExoPlayer (Media3) dengan kontrol
 * native ala aplikasi galeri HP, streaming langsung dari Telegram lewat
 * JsStreamSession (tanpa mengunduh seluruh file dan tanpa elemen <video> WebView).
 *
 * ExoPlayer membaca data di thread loader-nya sendiri sementara jembatan JS
 * berjalan di UI thread, sehingga tidak ada deadlock seperti MediaPlayer
 * MediaDataSource sebelumnya.
 */
@OptIn(markerClass = UnstableApi.class)
public class NativePlayerOverlay extends FrameLayout {
    public interface Listener {
        void onFinished(String type, long positionMs, long durationMs, String error);
    }

    /** DataSource ExoPlayer yang membaca byte dari halaman web (stream Telegram). */
    @OptIn(markerClass = UnstableApi.class)
    static final class BridgeDataSource implements DataSource {
        private final MainActivity host;
        private final String token;
        private final long size;

        private Uri uri;
        private JsStreamSession session;
        private long position;
        private long endPosition;

        BridgeDataSource(MainActivity host, String token, long size) {
            this.host = host;
            this.token = token == null ? "" : token;
            this.size = Math.max(0L, size);
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
            // Tidak ada transfer listener yang dibutuhkan.
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            uri = dataSpec.uri;
            long start = Math.max(0L, dataSpec.position);
            closeSession();
            if (start >= size) {
                throw new IOException("Posisi media di luar ukuran file");
            }
            long end = size - 1L;
            if (dataSpec.length != C.LENGTH_UNSET) {
                end = Math.min(end, start + dataSpec.length - 1L);
            }
            position = start;
            endPosition = end;
            session = host.openStreamSession(token, start, end);
            return end - start + 1L;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            JsStreamSession s = session;
            if (s == null) return C.RESULT_END_OF_INPUT;
            if (length <= 0) return 0;
            if (position > endPosition) return C.RESULT_END_OF_INPUT;
            int want = (int) Math.min((long) length, endPosition - position + 1L);
            int n = s.read(buffer, offset, want);
            if (n <= 0) return C.RESULT_END_OF_INPUT;
            position += n;
            return n;
        }

        @Override
        public Uri getUri() {
            return uri;
        }

        @Override
        public void close() {
            closeSession();
        }

        private void closeSession() {
            JsStreamSession s = session;
            session = null;
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignored) {}
            }
        }
    }

    @OptIn(markerClass = UnstableApi.class)
    static final class BridgeDataSourceFactory implements DataSource.Factory {
        private final MainActivity host;
        private final String token;
        private final long size;

        BridgeDataSourceFactory(MainActivity host, String token, long size) {
            this.host = host;
            this.token = token == null ? "" : token;
            this.size = Math.max(0L, size);
        }

        @Override
        public DataSource createDataSource() {
            return new BridgeDataSource(host, token, size);
        }
    }

    private final MainActivity activity;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final String token;
    private final long size;
    private final String mime;
    private final String title;
    private final boolean audioOnly;
    private final long startAtMs;

    private PlayerView playerView;
    private ExoPlayer player;
    private LinearLayout topBar;
    private Listener listener;

    private boolean finished = false;
    private boolean prepared = false;
    private long durationMs = 0L;

    public NativePlayerOverlay(
        MainActivity activity,
        String token,
        long size,
        String mime,
        String title,
        boolean audioOnly,
        long startAtMs,
        Listener listener
    ) {
        super(activity);
        this.activity = activity;
        this.token = token == null ? "" : token;
        this.size = Math.max(0L, size);
        this.mime = mime;
        this.title = title == null || title.isEmpty() ? "Media" : title;
        this.audioOnly = audioOnly;
        this.startAtMs = Math.max(0L, startAtMs);
        this.listener = listener;

        setBackgroundColor(Color.BLACK);
        setClickable(true);
        setFocusable(true);

        buildUi();
        startPlayback();
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            getResources().getDisplayMetrics()
        ));
    }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
    }

    private void buildUi() {
        playerView = new PlayerView(getContext());
        playerView.setBackgroundColor(Color.BLACK);
        playerView.setUseController(true);
        playerView.setControllerShowTimeoutMs(3500);
        playerView.setControllerAutoShow(true);
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        addView(playerView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));

        topBar = new LinearLayout(getContext());
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(0x99000000);
        topBar.setPadding(dp(4), statusBarHeight() + dp(2), dp(14), dp(2));
        topBar.setClickable(true);

        TextView back = new TextView(getContext());
        back.setText("←");
        back.setTextColor(Color.WHITE);
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        back.setGravity(Gravity.CENTER);
        back.setContentDescription("Tutup pemutar");
        back.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        back.setOnClickListener(v -> closeByUser());
        topBar.addView(back);

        TextView titleView = new TextView(getContext());
        titleView.setText(title);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f
        );
        topBar.addView(titleView, titleLp);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        );
        addView(topBar, topLp);

        playerView.setControllerVisibilityListener(new PlayerView.ControllerVisibilityListener() {
            @Override
            public void onVisibilityChanged(int visibility) {
                int header = visibility == View.VISIBLE ? View.VISIBLE : View.GONE;
                if (topBar.getVisibility() != header) topBar.setVisibility(header);
            }
        });
    }

    private void startPlayback() {
        try {
            // Buffer kecil: mulai putar cepat, tetap hemat memori, prefetch JS (2MB) menutupi jeda jaringan.
            DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(5000, 12000, 300, 1500)
                .build();
            ExoPlayer p = new ExoPlayer.Builder(activity)
                .setLoadControl(loadControl)
                .build();
            player = p;
            playerView.setPlayer(p);

            p.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_READY && !prepared) {
                        prepared = true;
                        long d = 0L;
                        try {
                            d = p.getDuration();
                        } catch (Exception ignored) {}
                        durationMs = d > 0 && d != C.TIME_UNSET ? d : 0L;
                    } else if (state == Player.STATE_ENDED) {
                        finishWithEvent("ended", durationMs, durationMs, null);
                    }
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    String msg = error == null || error.getMessage() == null
                        ? "Media tidak dapat diputar"
                        : "Media tidak dapat diputar: " + error.getMessage();
                    finishWithEvent("error", safeCurrentPosition(), durationMs, msg);
                }
            });

            Uri uri = Uri.parse("nsbridge://media/" + Uri.encode(token));
            MediaItem.Builder item = new MediaItem.Builder().setUri(uri);
            if (mime != null && !mime.isEmpty()) {
                item.setMimeType(mime);
            }
            ProgressiveMediaSource.Factory factory =
                new ProgressiveMediaSource.Factory(new BridgeDataSourceFactory(activity, token, size));
            p.setMediaSource(factory.createMediaSource(item.build()));
            if (startAtMs > 0) {
                p.seekTo(startAtMs);
            }
            p.prepare();
            p.setPlayWhenReady(true);
        } catch (Throwable t) {
            finishWithEvent(
                "error",
                0L,
                durationMs,
                "Gagal membuka pemutar: " + messageOf(t)
            );
        }
    }

    private long safeCurrentPosition() {
        ExoPlayer p = player;
        if (p == null) return 0L;
        try {
            long pos = p.getCurrentPosition();
            return Math.max(0L, pos == C.TIME_UNSET ? 0L : pos);
        } catch (Exception e) {
            return 0L;
        }
    }

    private static String messageOf(Throwable t) {
        if (t == null) return "kesalahan tidak diketahui";
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    public void closeByUser() {
        if (finished) return;
        finishWithEvent("closed", safeCurrentPosition(), durationMs, null);
    }

    public void pauseForBackground() {
        ExoPlayer p = player;
        if (finished || p == null) return;
        try {
            p.pause();
        } catch (Exception ignored) {}
    }

    /** Tutup paksa tanpa mengirim event ke halaman web (dipakai saat Activity hancur). */
    public void destroyQuietly() {
        if (finished) return;
        finished = true;
        mainHandler.removeCallbacksAndMessages(null);
        listener = null;
        releasePlayer();
    }

    private void finishWithEvent(String type, long positionMs, long durationMs, String error) {
        if (finished) return;
        finished = true;
        long pos = Math.max(0L, positionMs);
        long dur = Math.max(0L, durationMs);
        Listener l = this.listener;
        this.listener = null;
        releasePlayer();
        if (l != null) {
            l.onFinished(type, pos, dur, error);
        }
    }

    private void releasePlayer() {
        ExoPlayer p = player;
        player = null;
        if (playerView != null) {
            try {
                playerView.setPlayer(null);
            } catch (Exception ignored) {}
        }
        if (p != null) {
            try {
                p.release();
            } catch (Exception ignored) {}
        }
        prepared = false;
    }
}
