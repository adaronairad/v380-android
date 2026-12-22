package com.example.v380cam;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Button;
import android.widget.FrameLayout;

public class StreamActivity extends Activity implements SurfaceHolder.Callback {

    private static final String TAG = "V380Reconnect";
    private static final long STARTUP_TIMEOUT_MS = 25000;
    private static final long VIDEO_TIMEOUT_MS = 12000;
    private static final long WATCHDOG_INTERVAL_MS = 2000;
    private static final long[] BACKOFF_MS = {1000, 2000, 4000, 8000, 10000};

    private SurfaceView surfaceView;
    private TextView tvStatus, tvState, tvFeedInfo;
    private FrameLayout videoStage;
    private View viewerHeader, viewerFooter;
    private Button btnRotate;
    private boolean controlsVisible = true;
    private String ip, username, password;
    private int port, deviceId;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Session current;
    private boolean resumed, surfaceReady, retryPending, fatalAuth;
    private int retryCount;
    private final Runnable hideStatus = () -> {
        if (tvStatus != null) tvStatus.setVisibility(View.GONE);
    };

    // Activity state is accessed only on the main thread. Each session owns
    // its sockets and decoder; stale callbacks cannot restart another session.
    private final class Session {
        final CameraProtocol protocol = new CameraProtocol();
        final H264Decoder decoder;
        final long createdAt = SystemClock.elapsedRealtime();
        volatile boolean active = true;
        boolean hasVideo;

        Session() {
            decoder = new H264Decoder(surfaceView.getHolder().getSurface(),
                msg -> handler.post(() -> failSession(this, msg)),
                () -> handler.post(() -> onFirstVideo(this)));
        }

        void close() {
            active = false;
            protocol.stop();
            decoder.release();
        }
    }

    private boolean canRun() {
        return resumed && surfaceReady && !isFinishing() && !isDestroyed()
                && surfaceView != null && surfaceView.getHolder().getSurface() != null
                && surfaceView.getHolder().getSurface().isValid();
    }

    private final Runnable retry = () -> {
        retryPending = false;
        startStream();
    };

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            Session s = current;
            if (!canRun() || s == null || !s.active) return;
            long now = SystemClock.elapsedRealtime();
            long last = s.decoder.getLastRenderedAtMs();
            if (last == 0 && now - s.createdAt > STARTUP_TIMEOUT_MS) {
                failSession(s, "Timed out waiting for video");
                return;
            }
            if (last > 0 && now - last > VIDEO_TIMEOUT_MS) {
                failSession(s, "Video stalled");
                return;
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_stream);
        WindowInsetsHelper.apply(this, findViewById(R.id.streamRoot));
        ip = getIntent().getStringExtra("ip");
        username = getIntent().getStringExtra("username");
        password = getIntent().getStringExtra("password");
        port = Integer.parseInt(getIntent().getStringExtra("port"));
        deviceId = Integer.parseInt(getIntent().getStringExtra("deviceId"));
        surfaceView = findViewById(R.id.surfaceView);
        tvStatus = findViewById(R.id.tvStatus);
        tvState = findViewById(R.id.tvState);
        tvFeedInfo = findViewById(R.id.tvFeedInfo);
        videoStage = findViewById(R.id.videoStage);
        viewerHeader = findViewById(R.id.viewerHeader);
        viewerFooter = findViewById(R.id.viewerFooter);
        TextView address = findViewById(R.id.tvCameraAddress);
        address.setText(ip + ":" + port);

        Button back = findViewById(R.id.btnBack);
        back.setOnClickListener(v -> finish());
        btnRotate = findViewById(R.id.btnRotate);
        btnRotate.setOnClickListener(v -> {
            boolean landscape = getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            setRequestedOrientation(landscape ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    : ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        });
        updateOrientationAction();

        videoStage.addOnLayoutChangeListener((v, l, t, r, btm, ol, ot, or, ob) -> fitVideo());
        videoStage.post(this::fitVideo);
        surfaceView.getHolder().addCallback(this);
        View.OnClickListener toggle = v -> {
            // Keep recovery status available until playback has resumed.
            if (current == null || !current.hasVideo) return;
            setControlsVisible(!controlsVisible);
        };
        surfaceView.setOnClickListener(toggle);
        videoStage.setOnClickListener(toggle);
    }

    // Known dimensions reported by this camera and used by the existing decoder.
    // Change only the view bounds; no changes to the MediaCodec configuration.
    private void fitVideo() {
        int w = videoStage.getWidth();
        int h = videoStage.getHeight();
        if (w <= 0 || h <= 0) return;
        float scale = Math.min(w / 1088f, h / 1080f);
        int fittedW = Math.max(1, Math.round(1088 * scale));
        int fittedH = Math.max(1, Math.round(1080 * scale));
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (params.width != fittedW || params.height != fittedH) {
            params.width = fittedW;
            params.height = fittedH;
            surfaceView.setLayoutParams(params);
        }
    }

    private void updateOrientationAction() {
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        btnRotate.setText(landscape ? "Portrait" : "Landscape");
        btnRotate.setContentDescription(landscape ? "Switch to portrait" : "Switch to landscape");
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateOrientationAction();
        videoStage.post(this::fitVideo);
    }

    private void setControlsVisible(boolean visible) {
        controlsVisible = visible;
        viewerHeader.setVisibility(visible ? View.VISIBLE : View.GONE);
        viewerFooter.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void setState(String label, int background, int color, String info) {
        tvState.setText(label);
        tvState.setBackgroundResource(background);
        tvState.setTextColor(getColor(color));
        tvFeedInfo.setText(info);
    }


    private void showStatus(String msg, boolean persistent) {
        if (tvStatus == null || isDestroyed()) return;
        if (persistent) setControlsVisible(true);
        tvStatus.setText(msg);
        tvStatus.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideStatus);
        if (!persistent) handler.postDelayed(hideStatus, 3000);
    }

    private void startStream() {
        if (!canRun() || current != null || retryPending || fatalAuth) return;
        setState(retryCount > 0 ? "Reconnecting" : "Connecting",
                R.drawable.lc_status_pending, R.color.lc_amber, "Waiting for video");
        showStatus("Connecting to " + ip + "...", true);
        Log.i(TAG, "Starting connection; retries=" + retryCount);
        final Session s = new Session();
        current = s;
        handler.removeCallbacks(watchdog);
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS);
        s.protocol.start(ip, port, username, password, deviceId,
                new CameraProtocol.Callback() {
                    @Override public void onConnected() {
                        handler.post(() -> {
                            if (current == s && s.active && !s.hasVideo) {
                                setState("Waiting", R.drawable.lc_status_pending,
                                        R.color.lc_amber, "Waiting for video");
                                showStatus("Authenticated; waiting for video", true);
                            }
                        });
                    }
                    @Override public void onVideoFrame(byte[] d, boolean kf) {
                        if (s.active) s.decoder.decode(d, kf);
                    }
                    @Override public void onAudioFrame(byte[] d) {}
                    @Override public void onError(String msg) {
                        handler.post(() -> failSession(s, msg));
                    }
                });
    }

    private void onFirstVideo(Session s) {
        if (current != s || !s.active || !canRun()) return;
        s.hasVideo = true;
        retryCount = 0;
        Log.i(TAG, "Video restored; retry count reset");
        setState("Live", R.drawable.lc_status_live, R.color.lc_green, "HEVC • 1088 × 1080");
        showStatus("Live video: HEVC", false);
    }

    private void failSession(Session s, String msg) {
        if (current != s || !s.active) return;
        Log.w(TAG, "Session failed: " + msg);
        current = null;
        handler.removeCallbacks(watchdog);
        s.close();
        if (!canRun()) return;
        if ("Invalid username".equals(msg) || "Invalid password".equals(msg)
                || "Invalid device ID".equals(msg)) {
            fatalAuth = true;
            setState("Auth error", R.drawable.lc_status_error, R.color.lc_red, "Check credentials");
            showStatus(msg + ". Go back and correct credentials.", true);
            return;
        }
        int index = Math.min(retryCount, BACKOFF_MS.length - 1);
        long delay = BACKOFF_MS[index];
        if (retryCount < BACKOFF_MS.length - 1) retryCount++;
        setState("Reconnecting", R.drawable.lc_status_pending, R.color.lc_amber, "Recovering stream");
        showStatus(msg + "; reconnecting in " + (delay / 1000) + "s", true);
        Log.i(TAG, "Retry scheduled in " + delay + " ms");
        handler.removeCallbacks(retry);
        retryPending = true;
        handler.postDelayed(retry, delay);
    }

    private void stopStream() {
        handler.removeCallbacks(retry);
        handler.removeCallbacks(watchdog);
        handler.removeCallbacks(hideStatus);
        retryPending = false;
        retryCount = 0;
        Session s = current;
        current = null;
        if (s != null) s.close();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        surfaceReady = surfaceView.getHolder().getSurface() != null
                && surfaceView.getHolder().getSurface().isValid();
        startStream();
    }
    @Override protected void onPause() {
        resumed = false;
        stopStream();
        super.onPause();
    }
    @Override protected void onDestroy() {
        resumed = false;
        surfaceReady = false;
        stopStream();
        super.onDestroy();
    }
    @Override public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startStream();
    }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int v) {}
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        stopStream();
    }
}
