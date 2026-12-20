package com.nevercry.neversaved;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.Locale;

/**
 * Pemutar media native Android (MediaPlayer + TextureView) untuk video dan audio.
 * Tidak memakai elemen <video> WebView. Kontrol dibuat native: tap area media
 * untuk menyembunyikan/menampilkan bilah atas & bawah, tombol putar/jeda,
 * seek bar, posisi/waktu, serta tombol Back Android.
 */
public class NativePlayerOverlay extends FrameLayout implements TextureView.SurfaceTextureListener {
    public interface Listener {
        void onFinished(String type, long positionMs, long durationMs, String error);
    }

    private final MainActivity activity;
    private final BridgeMediaDataSource source;
    private final String title;
    private final boolean audioOnly;
    private final long startAtMs;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Listener listener;
    private TextureView texture;
    private LinearLayout placeholder;
    private LinearLayout topBar;
    private LinearLayout bottomBar;
    private ImageButton centerButton;
    private TextView currentView;
    private TextView durationView;
    private SeekBar seekBar;

    private MediaPlayer player;
    private Surface surface;
    private boolean prepared = false;
    private boolean finished = false;
    private boolean seeking = false;
    private boolean controlsVisible = true;
    private boolean sourceClosed = false;
    private long durationMs = 0;
    private int videoW = 0;
    private int videoH = 0;

    private final Runnable hideRunnable = new Runnable() {
        @Override
        public void run() {
            if (finished || !controlsVisible) return;
            if (player != null && prepared && safeIsPlaying()) {
                applyControlsVisibility(false);
            }
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (finished) return;
            if (player != null && prepared && durationMs > 0) {
                try {
                    if (!seeking) {
                        int pos = player.getCurrentPosition();
                        int prog = (int) Math.max(0, Math.min(1000, Math.round(pos * 1000.0 / durationMs)));
                        seekBar.setProgress(prog);
                        currentView.setText(fmtTime(pos));
                    }
                } catch (Exception ignored) {}
            }
            if (!finished) handler.postDelayed(this, 500);
        }
    };

    public NativePlayerOverlay(
        MainActivity activity,
        BridgeMediaDataSource source,
        String title,
        boolean audioOnly,
        long startAtMs,
        Listener listener
    ) {
        super(activity);
        this.activity = activity;
        this.source = source;
        this.title = title == null || title.isEmpty() ? "Media" : title;
        this.audioOnly = audioOnly;
        this.startAtMs = Math.max(0L, startAtMs);
        this.listener = listener;

        setBackgroundColor(Color.BLACK);
        setClickable(true);
        setFocusable(true);
        setOnClickListener(v -> toggleControls());

        buildUi();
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

    private int navBarHeight() {
        int id = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
    }

    private void buildUi() {
        texture = new TextureView(getContext());
        texture.setSurfaceTextureListener(this);
        texture.setOnClickListener(v -> toggleControls());
        addView(texture, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));

        placeholder = new LinearLayout(getContext());
        placeholder.setOrientation(LinearLayout.VERTICAL);
        placeholder.setGravity(Gravity.CENTER);
        placeholder.setPadding(dp(24), dp(24), dp(24), dp(24));
        placeholder.setClickable(true);
        placeholder.setOnClickListener(v -> toggleControls());

        TextView icon = new TextView(getContext());
        icon.setText(audioOnly ? "♫" : "▶");
        icon.setTextColor(Color.WHITE);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 54);
        icon.setGravity(Gravity.CENTER);
        placeholder.addView(icon);

        TextView name = new TextView(getContext());
        name.setText(title);
        name.setTextColor(Color.WHITE);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        nameLp.topMargin = dp(10);
        placeholder.addView(name, nameLp);
        addView(placeholder, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));

        topBar = new LinearLayout(getContext());
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(0xB3000000);
        topBar.setPadding(dp(4), statusBarHeight() + dp(4), dp(12), dp(6));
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
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(titleView, titleLp);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        );
        addView(topBar, topLp);

        centerButton = new ImageButton(getContext());
        centerButton.setImageResource(android.R.drawable.ic_media_play);
        centerButton.setColorFilter(Color.WHITE);
        centerButton.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        centerButton.setContentDescription("Putar atau jeda");
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0x99000000);
        centerButton.setBackground(circle);
        int pad = dp(16);
        centerButton.setPadding(pad, pad, pad, pad);
        centerButton.setOnClickListener(v -> togglePlay());
        FrameLayout.LayoutParams centerLp = new FrameLayout.LayoutParams(dp(68), dp(68), Gravity.CENTER);
        addView(centerButton, centerLp);

        bottomBar = new LinearLayout(getContext());
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackgroundColor(0xB3000000);
        bottomBar.setPadding(dp(14), dp(12), dp(14), dp(12) + navBarHeight());
        bottomBar.setClickable(true);

        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        currentView = new TextView(getContext());
        currentView.setText("0:00");
        currentView.setTextColor(Color.WHITE);
        currentView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        currentView.setPadding(0, 0, dp(10), 0);
        row.addView(currentView);

        seekBar = new SeekBar(getContext());
        seekBar.setMax(1000);
        seekBar.setPadding(0, 0, 0, 0);
        try {
            seekBar.setProgressTintList(ColorStateList.valueOf(0xFF3B82F6));
            seekBar.setThumbTintList(ColorStateList.valueOf(0xFFFFFFFF));
        } catch (Exception ignored) {}
        LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(seekBar, seekLp);

        durationView = new TextView(getContext());
        durationView.setText("0:00");
        durationView.setTextColor(Color.WHITE);
        durationView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        durationView.setPadding(dp(10), 0, 0, 0);
        row.addView(durationView);

        bottomBar.addView(row, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        FrameLayout.LayoutParams bottomLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        );
        addView(bottomBar, bottomLp);

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && durationMs > 0) {
                    currentView.setText(fmtTime((long) progress * durationMs / 1000L));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                seeking = true;
                handler.removeCallbacks(hideRunnable);
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                seeking = false;
                if (player != null && prepared && durationMs > 0) {
                    try {
                        player.seekTo((int) ((long) sb.getProgress() * durationMs / 1000L));
                    } catch (Exception ignored) {}
                }
                showControls();
            }
        });
    }

    private void initPlayer() {
        if (finished || player != null) return;
        try {
            MediaPlayer mp = new MediaPlayer();
            player = mp;
            int contentType = audioOnly
                ? AudioAttributes.CONTENT_TYPE_MUSIC
                : AudioAttributes.CONTENT_TYPE_MOVIE;
            mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(contentType)
                .build());
            mp.setDataSource(source);
            if (surface != null) mp.setSurface(surface);
            mp.setOnPreparedListener(this::onPrepared);
            mp.setOnCompletionListener(this::onCompletion);
            mp.setOnErrorListener((m, what, extra) -> {
                finishWithEvent("error", safeCurrentPosition(), durationMs, "Media tidak dapat diputar (kode " + what + "/" + extra + ")");
                return true;
            });
            mp.setOnVideoSizeChangedListener((m, width, height) -> {
                videoW = width;
                videoH = height;
                updateTextureTransform();
            });
            mp.setOnInfoListener((m, what, extra) -> false);
            mp.prepareAsync();
        } catch (Throwable t) {
            finishWithEvent("error", 0, 0, "Gagal membuka media: " + messageOf(t));
        }
    }

    private void onPrepared(MediaPlayer mp) {
        if (finished) return;
        prepared = true;
        long d = 0;
        try {
            d = mp.getDuration();
        } catch (Exception ignored) {}
        durationMs = Math.max(0, d);
        durationView.setText(fmtTime(durationMs));
        placeholder.setVisibility(View.GONE);
        if (videoW > 0 && videoH > 0) updateTextureTransform();
        if (startAtMs > 0 && durationMs > 0 && startAtMs < durationMs) {
            try {
                mp.seekTo((int) startAtMs);
                currentView.setText(fmtTime(startAtMs));
            } catch (Exception ignored) {}
        }
        try {
            mp.start();
        } catch (Exception ignored) {}
        updatePlayIcon();
        startTicker();
        showControls();
    }

    private void onCompletion(MediaPlayer mp) {
        finishWithEvent("ended", durationMs, durationMs, null);
    }

    private long safeCurrentPosition() {
        if (player != null && prepared) {
            try {
                return Math.max(0, player.getCurrentPosition());
            } catch (Exception ignored) {}
        }
        return 0;
    }

    private boolean safeIsPlaying() {
        if (player == null || !prepared) return false;
        try {
            return player.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    private void togglePlay() {
        if (finished || player == null || !prepared) return;
        try {
            if (player.isPlaying()) {
                player.pause();
                updatePlayIcon();
                showControls();
            } else {
                player.start();
                updatePlayIcon();
                showControls();
            }
        } catch (Exception ignored) {}
    }

    private void updatePlayIcon() {
        if (centerButton == null) return;
        centerButton.setImageResource(
            safeIsPlaying() ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play
        );
    }

    private void startTicker() {
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    private void applyControlsVisibility(boolean visible) {
        controlsVisible = visible;
        int v = visible ? View.VISIBLE : View.INVISIBLE;
        topBar.setVisibility(v);
        bottomBar.setVisibility(v);
        centerButton.setVisibility(v);
        if (visible) scheduleAutoHide();
        else handler.removeCallbacks(hideRunnable);
    }

    private void showControls() {
        applyControlsVisibility(true);
    }

    private void toggleControls() {
        if (finished) return;
        if (controlsVisible) applyControlsVisibility(false);
        else applyControlsVisibility(true);
    }

    private void scheduleAutoHide() {
        handler.removeCallbacks(hideRunnable);
        if (controlsVisible && safeIsPlaying()) {
            handler.postDelayed(hideRunnable, 3500L);
        }
    }

    private void updateTextureTransform() {
        if (texture == null) return;
        int vw = texture.getWidth();
        int vh = texture.getHeight();
        if (vw <= 0 || vh <= 0 || videoW <= 0 || videoH <= 0) return;
        float fit = Math.min((float) vw / (float) videoW, (float) vh / (float) videoH);
        float scaleX = (float) videoW * fit / (float) vw;
        float scaleY = (float) videoH * fit / (float) vh;
        Matrix matrix = new Matrix();
        matrix.setScale(scaleX, scaleY, vw / 2f, vh / 2f);
        texture.setTransform(matrix);
    }

    private static String fmtTime(long ms) {
        long total = Math.max(0L, ms) / 1000L;
        long h = total / 3600L;
        long m = (total % 3600L) / 60L;
        long s = total % 60L;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%d:%02d", m, s);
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
        if (finished || player == null || !prepared) return;
        try {
            if (player.isPlaying()) {
                player.pause();
                updatePlayIcon();
                showControls();
            }
        } catch (Exception ignored) {}
    }

    /** Tutup paksa tanpa mengirim event ke halaman web (dipakai saat Activity hancur). */
    public void destroyQuietly() {
        if (finished) return;
        finished = true;
        listener = null;
        releasePlayer();
    }

    private void finishWithEvent(String type, long positionMs, long durationMs, String error) {
        if (finished) return;
        finished = true;
        handler.removeCallbacksAndMessages(null);
        releasePlayer();
        Listener l = listener;
        listener = null;
        if (l != null) {
            l.onFinished(type, Math.max(0, positionMs), Math.max(0, durationMs), error);
        }
    }

    private void releasePlayer() {
        handler.removeCallbacks(ticker);
        handler.removeCallbacks(hideRunnable);
        // Tutup sumber lebih dulu supaya thread pembaca MediaPlayer yang sedang
        // menunggu potongan dari JS langsung terbangun, lalu player dilepas.
        if (!sourceClosed) {
            sourceClosed = true;
            try {
                source.close();
            } catch (Exception ignored) {}
        }
        if (player != null) {
            try {
                player.setOnPreparedListener(null);
                player.setOnCompletionListener(null);
                player.setOnErrorListener(null);
                player.setOnVideoSizeChangedListener(null);
                player.setOnInfoListener(null);
                player.reset();
            } catch (Exception ignored) {}
            try {
                player.release();
            } catch (Exception ignored) {}
            player = null;
        }
        if (surface != null) {
            try {
                surface.release();
            } catch (Exception ignored) {}
            surface = null;
        }
        prepared = false;
    }

    /* ---------- TextureView.SurfaceTextureListener ---------- */

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture, int width, int height) {
        if (finished) return;
        try {
            surface = new Surface(surfaceTexture);
            initPlayer();
        } catch (Exception e) {
            finishWithEvent("error", 0, 0, "Permukaan video tidak tersedia: " + messageOf(e));
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width, int height) {
        updateTextureTransform();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
        if (!finished) {
            finishWithEvent("error", safeCurrentPosition(), durationMs, "Tampilan video tertutup");
        }
        // false: TextureView sendiri yang melepas SurfaceTexture (kita hanya
        // melepas Surface di releasePlayer), supaya tidak bocor tiap kali tutup.
        return false;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {}
}
