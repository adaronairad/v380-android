package com.example.v380cam;

import android.app.Activity;
import android.app.AlertDialog;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.PixelCopy;
import android.widget.Toast;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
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
    private Button btnRotate, btnSnapshot, btnListen;
    private boolean listenEnabled;
    // The user's camera produced intelligible audio with the IMA block decoder.
    private static final int AUDIO_MODE = 2;
    private int audioProfile = 1;
    private boolean snapshotBusy;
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
        volatile int audioFrames;
        volatile CameraAudioPlayer audio;

        Session() {
            decoder = new H264Decoder(surfaceView.getHolder().getSurface(),
                msg -> handler.post(() -> failSession(this, msg)),
                () -> handler.post(() -> onFirstVideo(this)));
            if (listenEnabled) audio = new CameraAudioPlayer(AUDIO_MODE, audioProfile);
        }

        void close() {
            active = false;
            closeAudio();
            protocol.stop();
            decoder.release();
        }

        void closeAudio() {
            CameraAudioPlayer old = audio;
            audio = null;
            if (old != null) old.close();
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
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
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
        btnSnapshot = findViewById(R.id.btnSnapshot);
        btnSnapshot.setOnClickListener(v -> captureSnapshot());
        updateSnapshotButton();
        btnListen = findViewById(R.id.btnListen);
        btnListen.setOnClickListener(v -> {
            listenEnabled = !listenEnabled;
            applyAudioPreference();
        });
        btnListen.setOnLongClickListener(v -> {
            new AlertDialog.Builder(this)
                .setTitle("Camera audio quality (IMA ADPCM)")
                .setSingleChoiceItems(CameraAudioPlayer.PROFILE_NAMES, audioProfile, (dialog, which) -> {
                    audioProfile = which;
                    dialog.dismiss();
                    applyAudioPreference();
                    Toast.makeText(this, CameraAudioPlayer.PROFILE_NAMES[which], Toast.LENGTH_SHORT).show();
                }).setNegativeButton("Cancel", null).show();
            return true;
        });
        updateListenButton();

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
        updateSnapshotButton();
    }


    private void updateListenButton() {
        if (btnListen == null) return;
        btnListen.setText(listenEnabled ? "Mute" : "Listen");
        btnListen.setContentDescription(listenEnabled
                ? "Mute camera audio. Hold for audio quality settings."
                : "Listen to camera microphone. Hold for audio quality settings.");
    }

    private void applyAudioPreference() {
        updateListenButton();
        final Session s = current;
        if (s == null || !s.active) return;
        s.closeAudio();
        if (listenEnabled) {
            s.audio = new CameraAudioPlayer(AUDIO_MODE, audioProfile);
            int before = s.audioFrames;
            handler.postDelayed(() -> {
                if (listenEnabled && current == s && s.active && s.audioFrames == before)
                    Toast.makeText(this, "No camera audio packets received yet.",
                            Toast.LENGTH_SHORT).show();
            }, 4000);
        }
    }

    private void updateSnapshotButton() {
        if (btnSnapshot != null) {
            boolean live = current != null && current.active && current.hasVideo && canRun();
            btnSnapshot.setEnabled(live && !snapshotBusy);
            btnSnapshot.setAlpha(live && !snapshotBusy ? 1f : 0.5f);
            btnSnapshot.setText(snapshotBusy ? "Saving..." : "Photo");
        }
    }

    // Copy only the decoder SurfaceView, never the viewer's overlay buttons.
    // PixelCopy may scale the rendered buffer to the configured bitmap size.
    private void captureSnapshot() {
        if (snapshotBusy || !canRun() || current == null || !current.hasVideo) return;
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "Gallery snapshots require Android 10 or newer.",
                    Toast.LENGTH_SHORT).show();
            return;
        }

        final Session source = current;
        final long last = source.decoder.getLastRenderedAtMs();
        if (last == 0 || SystemClock.elapsedRealtime() - last > VIDEO_TIMEOUT_MS) {
            Toast.makeText(this, "Wait for live video to resume.", Toast.LENGTH_SHORT).show();
            return;
        }

        final Bitmap image;
        try {
            image = Bitmap.createBitmap(1088, 1080, Bitmap.Config.ARGB_8888);
        } catch (RuntimeException | OutOfMemoryError e) {
            Toast.makeText(this, "Could not allocate photo buffer.", Toast.LENGTH_SHORT).show();
            return;
        }
        snapshotBusy = true;
        updateSnapshotButton();

        try {
            PixelCopy.request(surfaceView, image, result -> {
                if (result != PixelCopy.SUCCESS || current != source || !source.active || !canRun()) {
                    image.recycle();
                    finishSnapshot("Photo unavailable. Wait for live video and try again.");
                    return;
                }
                // Compression and disk I/O are not run on the UI or decoder threads.
                new Thread(() -> saveSnapshot(image), "LocalCam-photo").start();
            }, handler);
        } catch (RuntimeException e) {
            image.recycle();
            finishSnapshot("Photo unavailable. Try again.");
        }
    }

    private void saveSnapshot(Bitmap image) {
        ContentResolver resolver = getApplicationContext().getContentResolver();
        Uri uri = null;
        boolean published = false;
        try {
            String filename = "LocalCam_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",
                    Locale.US).format(new Date()) + ".jpg";
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, filename);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/LocalCam");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);

            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("Could not create photo");
            try (OutputStream output = resolver.openOutputStream(uri)) {
                if (output == null || !image.compress(Bitmap.CompressFormat.JPEG, 95, output)) {
                    throw new IOException("Photo write failed");
                }
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(uri, ready, null, null) <= 0) {
                throw new IOException("Could not publish photo");
            }
            published = true;
        } catch (Exception e) {
            Log.w(TAG, "Photo save failed", e);
        } finally {
            if (!published && uri != null) {
                try { resolver.delete(uri, null, null); } catch (Exception ignored) {}
            }
            image.recycle();
            final boolean saved = published;
            handler.post(() -> finishSnapshot(saved
                    ? "Photo saved to Pictures/LocalCam"
                    : "Could not save photo. Check available storage."));
        }
    }

    private void finishSnapshot(String message) {
        snapshotBusy = false;
        if (!isDestroyed()) updateSnapshotButton();
        Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show();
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
                    @Override public void onAudioFrame(byte[] d) {
                        if (!s.active) return;
                        int count = ++s.audioFrames;
                        if (count == 1 || count % 100 == 0) {
                            Log.i("LocalCamAudio", "Audio frame " + count + ", total bytes=" + d.length);
                        }
                        CameraAudioPlayer player = s.audio;
                        if (player != null) player.offer(d);
                    }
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
        updateSnapshotButton();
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

// Independent, bounded playback worker. It never blocks camera video reception.
// Audio is muted by default. Incoming data is not saved or uploaded.
final class CameraAudioPlayer implements AutoCloseable {
    static final String[] MODE_NAMES = {
        "G.711 A-law (16-byte header)",
        "G.711 mu-law (16-byte header)",
        "IMA ADPCM block (16-byte header)",
        "G.711 A-law (20-byte header)"
    };
    static final String[] PROFILE_NAMES = {
        "Original – natural sound",
        "Live – clear speech (recommended)",
        "Smooth – clear speech"
    };
    private static final String TAG = "LocalCamAudio";
    private static final int SAMPLE_RATE = 8000;
    private static final int[] STEP = {
        7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,
        60,66,73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,
        337,371,408,449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,
        1552,1707,1878,2066,2272,2499,2749,3024,3327,3660,4026,4428,4871,
        5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,15289,
        16818,18500,20350,22385,24623,27086,29794,32767
    };
    private static final int[] INDEX = {-1,-1,-1,-1,2,4,6,8};
    private final int mode, profile;
    private final ArrayBlockingQueue<Packet> queue;
    private final AtomicInteger dropped = new AtomicInteger();
    private final SpeechFilter filter = new SpeechFilter();
    private final Thread worker;
    private volatile boolean closed;
    private static final class Packet {
        final byte[] data;
        final long at = android.os.SystemClock.elapsedRealtime();
        Packet(byte[] data) { this.data = data; }
    }

    CameraAudioPlayer(int mode, int profile) {
        this.mode = mode;
        this.profile = profile;
        // Keep the prior queue for Original/Smooth; live playback retains
        // at most three waiting packets, instead of six.
        queue = new ArrayBlockingQueue<>(profile == 1 ? 3 : 6);
        worker = new Thread(this::playLoop, "LocalCam-audio");
        worker.start();
    }

    void offer(byte[] packet) {
        if (closed || packet.length <= 16 || packet.length > 8192) return;
        Packet item = new Packet(packet);
        if (!queue.offer(item)) {
            if (queue.poll() != null) dropped.incrementAndGet();
            if (!queue.offer(item)) dropped.incrementAndGet();
        }
    }

    @Override public void close() {
        closed = true;
        queue.clear();
        worker.interrupt();
    }

    private void playLoop() {
        AudioTrack track = null;
        boolean notified = false;
        int lastUnderruns = 0, totalFrames = 0, lastDrops = 0, adaptiveSize = 0;
        long lastCheck = android.os.SystemClock.elapsedRealtime();
        try {
            while (!closed) {
                Packet packet = queue.poll(100, TimeUnit.MILLISECONDS);
                if (packet == null || closed) continue;
                long age = android.os.SystemClock.elapsedRealtime() - packet.at;
                // Bound queued audio delay in Live mode. Smooth/Original
                // allow more jitter buffering. No stale speech is replayed in Live.
                if (profile == 1 && age > 240) {
                    dropped.incrementAndGet();
                    continue;
                }
                short[] pcm = decode(packet.data, mode);
                if (pcm == null || pcm.length == 0) {
                    if (!notified) {
                        Log.w(TAG, "Audio format did not match " + MODE_NAMES[mode]);
                        notified = true;
                    }
                    continue;
                }
                int drops = dropped.get();
                if (profile != 0) {
                    if (lastDrops != drops) filter.reset();
                    filter.apply(pcm);
                }
                lastDrops = drops;
                int offset = 0;
                if (track == null) {
                    int min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT);
                    if (min <= 0) throw new IllegalStateException("AudioTrack buffer unavailable");
                    // Allocate enough headroom for adaptive playback, but initially
                    // limit the effective buffer in Live mode. Keep Original
                    // identical to the previously working buffer configuration.
                    int bytes = profile == 0 ? Math.max(min, 2048)
                            : Math.max(min, pcm.length * 2 * (profile == 1 ? 4 : 3));
                    track = new AudioTrack.Builder()
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setSampleRate(SAMPLE_RATE)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .setBufferSizeInBytes(bytes)
                            .build();
                    if (track.getState() != AudioTrack.STATE_INITIALIZED)
                        throw new IllegalStateException("AudioTrack initialization failed");
                    track.setVolume(0.35f); // keep output multiplier from the tested version
                    adaptiveSize = track.getBufferSizeInFrames();
                    if (profile == 1) {
                        int target = Math.min(track.getBufferCapacityInFrames(),
                                Math.max(pcm.length, 640)); // ~80 ms at 8 kHz
                        int actual = track.setBufferSizeInFrames(target);
                        if (actual > 0) adaptiveSize = actual;
                    }
                    if (closed) break;
                    track.play();
                    lastUnderruns = track.getUnderrunCount();
                    lastCheck = android.os.SystemClock.elapsedRealtime();
                    Log.i(TAG, "IMA playback: " + PROFILE_NAMES[profile]
                            + ", packet PCM samples=" + pcm.length
                            + ", output buffer frames=" + adaptiveSize + " / 8000 Hz mono");
                }

                while (!closed && offset < pcm.length) {
                    int n = track.write(pcm, offset, pcm.length - offset, AudioTrack.WRITE_NON_BLOCKING);
                    if (n < 0) throw new IllegalStateException("Audio write error " + n);
                    if (n == 0) Thread.sleep(5);
                    else offset += n;
                }

                totalFrames++;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastCheck >= 5000) {
                    int underruns = track.getUnderrunCount();
                    // Increase the effective buffer conservatively when Live
                    // playback starves. Do not continually shrink it during speech.
                    if (profile == 1 && underruns - lastUnderruns >= 2) {
                        int target = Math.min(track.getBufferCapacityInFrames(),
                                adaptiveSize + Math.max(160, pcm.length / 2));
                        if (target > adaptiveSize) {
                            int actual = track.setBufferSizeInFrames(target);
                            if (actual > 0) adaptiveSize = actual;
                        }
                    }
                    Log.i(TAG, "Audio stats: blocks=" + totalFrames
                            + ", dropped=" + dropped.get() + ", underruns=" + underruns
                            + ", output buffer frames=" + adaptiveSize + ", queue=" + queue.size());
                    lastUnderruns = underruns;
                    lastCheck = now;
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            if (!closed) Log.w(TAG, "Audio playback failed", e);
        } finally {
            closed = true;
            queue.clear();
            if (track != null) {
                try { track.pause(); } catch (RuntimeException ignored) {}
                try { track.flush(); } catch (RuntimeException ignored) {}
                try { track.release(); } catch (RuntimeException ignored) {}
            }
        }
    }

    // Light, streaming speech filter at 8 kHz: suppress DC/low-frequency
    // rumble, modestly attenuate high-frequency hiss, and prevent harsh peaks.
    // No AGC, artificial silence gate, resampling, or neural noise suppression.
    private static final class SpeechFilter {
        private float prevX, hp, lp;
        private boolean primed;
        void reset() { prevX = hp = lp = 0; primed = false; }
        void apply(short[] pcm) {
            for (int i = 0; i < pcm.length; i++) {
                float x = pcm[i];
                if (!primed) { prevX = x; primed = true; }
                hp = 0.925f * (hp + x - prevX);
                prevX = x;
                lp += 0.90f * (hp - lp);
                float y = lp * 1.20f; // moderate fixed speech gain, not automatic
                float abs = Math.abs(y);
                if (abs > 24000f) y = Math.copySign(24000f + (abs - 24000f) * 0.25f, y);
                pcm[i] = (short)Math.max(-32768, Math.min(32767, Math.round(y)));
            }
        }
    }

    // Common V380 audio variants. Header sizes and rate are hypotheses for
    // this specific camera; its stream-login audio metadata was zero.
    static short[] decode(byte[] packet, int mode) {
        int start = mode == 3 ? 20 : 16;
        if (packet.length <= start) return null;
        if (mode == 2) return decodeImaBlock(packet, start);
        short[] pcm = new short[packet.length - start];
        for (int i = 0; i < pcm.length; i++) {
            int code = packet[start + i] & 255;
            pcm[i] = (short)(mode == 1 ? mulaw(code) : alaw(code));
        }
        return pcm;
    }

    static int alaw(int code) {
        int a = code ^ 0x55;
        int segment = (a & 0x70) >> 4;
        int sample = ((a & 0x0f) << 4) + 8;
        if (segment > 0) {
            sample += 256;
            sample <<= segment - 1;
        }
        return (a & 0x80) != 0 ? sample : -sample;
    }

    static int mulaw(int code) {
        int u = (~code) & 255;
        int sample = (((u & 15) << 3) + 132) << ((u & 0x70) >> 4);
        return (u & 0x80) != 0 ? 132 - sample : sample - 132;
    }

    private static short[] decodeImaBlock(byte[] data, int start) {
        // Standard mono WAV-style IMA ADPCM block:
        // LE signed predictor (2), step index (1), reserved (1), low nibble first.
        if (data.length < start + 5) return null;
        int predictor = (short)((data[start] & 255) | ((data[start+1] & 255) << 8));
        int stepIndex = data[start+2] & 255;
        if (stepIndex > 88 || data[start+3] != 0) return null;
        short[] pcm = new short[1 + (data.length - start - 4) * 2];
        int out = 0;
        pcm[out++] = (short)predictor;
        for (int i = start + 4; i < data.length; i++) {
            for (int half = 0; half < 2; half++) {
                int code = (data[i] >> (half * 4)) & 15;
                int step = STEP[stepIndex];
                int diff = step >> 3;
                if ((code & 1) != 0) diff += step >> 2;
                if ((code & 2) != 0) diff += step >> 1;
                if ((code & 4) != 0) diff += step;
                predictor += (code & 8) != 0 ? -diff : diff;
                predictor = Math.max(-32768, Math.min(32767, predictor));
                stepIndex = Math.max(0, Math.min(88, stepIndex + INDEX[code & 7]));
                pcm[out++] = (short)predictor;
            }
        }
        return pcm;
    }
}
