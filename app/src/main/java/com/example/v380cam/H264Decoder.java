package com.example.v380cam;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Camera-specific HEVC decoder. Name retained for compatibility with existing app. */
public class H264Decoder {
    private static final String TAG = "V380Decoder";
    private static final String MIME = "video/hevc";
    private static final byte[] START = {0, 0, 0, 1};

    public interface ErrorCallback { void onError(String msg); }

    private final Surface surface;
    private final ErrorCallback errCb;
    private final Runnable firstFrameCb;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private MediaCodec codec;
    private volatile boolean started;
    private volatile long lastRenderedAtMs;
    private boolean released, failed, waitingForKey = true;
    private byte[] vps, sps, pps;
    private Thread outputThread;
    private long frames, queued, lastPts = -1;

    public H264Decoder(Surface surface, ErrorCallback errCb) {
        this(surface, errCb, () -> {});
    }

    public H264Decoder(Surface surface, ErrorCallback errCb, Runnable firstFrameCb) {
        this.surface = surface;
        this.errCb = errCb;
        this.firstFrameCb = firstFrameCb;
    }

    public synchronized void decode(byte[] annexB, boolean keyframe) {
        if (released || failed) return;
        List<byte[]> nals = splitNals(annexB);
        frames++;
        boolean hasVcl = false, hasIrap = false;
        StringBuilder types = new StringBuilder();
        for (byte[] nal : nals) {
            if (nal.length < 2) continue;
            int type = (nal[0] & 0x7e) >>> 1;
            if (types.length() > 0) types.append(',');
            types.append(type);
            if (type == 32) vps = remember(vps, nal, "VPS");
            else if (type == 33) sps = remember(sps, nal, "SPS");
            else if (type == 34) pps = remember(pps, nal, "PPS");
            else if (type <= 31) {
                hasVcl = true;
                if (type >= 16 && type <= 23) hasIrap = true;
            }
        }
        if (frames <= 10 || frames % 100 == 0) {
            Log.i(TAG, "AU " + frames + " bytes=" + annexB.length + " HEVC NAL types=" + types);
        }
        if (!hasVcl || (waitingForKey && !hasIrap)) return;
        if (!started) {
            if (vps == null || sps == null || pps == null) return;
            configure();
        }
        if (!started) return;
        try {
            // A camera frame is queued as one access unit, not as individual slice NALs.
            int idx = codec.dequeueInputBuffer(20000);
            if (idx < 0) {
                waitingForKey = true;
                Log.w(TAG, "Input busy; waiting for next random-access frame");
                return;
            }
            ByteBuffer buf = codec.getInputBuffer(idx);
            if (buf == null || annexB.length > buf.capacity()) {
                codec.queueInputBuffer(idx, 0, 0, 0, 0);
                waitingForKey = true;
                Log.w(TAG, "Input buffer unavailable or too small");
                return;
            }
            buf.clear();
            buf.put(annexB);
            long pts = Math.max(lastPts + 1, System.nanoTime() / 1000);
            lastPts = pts;
            codec.queueInputBuffer(idx, 0, annexB.length, pts, 0);
            queued++;
            waitingForKey = false;
            if (queued == 1) Log.i(TAG, "First HEVC access unit queued");
        } catch (Exception e) {
            fail("HEVC input failed", e);
        }
    }

    private byte[] remember(byte[] old, byte[] nal, String name) {
        if (old == null) Log.i(TAG, "Found HEVC " + name + " bytes=" + nal.length);
        return nal;
    }

    private void configure() {
        try {
            // HEVC requires VPS + SPS + PPS in csd-0, each Annex-B prefixed.
            ByteArrayOutputStream csd = new ByteArrayOutputStream();
            for (byte[] nal : new byte[][] {vps, sps, pps}) {
                csd.write(START, 0, START.length);
                csd.write(nal, 0, nal.length);
            }
            // Resolution reported by this user's camera during V380 stream login.
            MediaFormat fmt = MediaFormat.createVideoFormat(MIME, 1088, 1080);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd.toByteArray()));
            codec = MediaCodec.createDecoderByType(MIME);
            codec.configure(fmt, surface, null, 0);
            codec.start();
            started = true;
            Log.i(TAG, "HEVC codec started: " + codec.getName());
            final MediaCodec activeCodec = codec;
            outputThread = new Thread(() -> drainOutput(activeCodec), "V380-HEVC-output");
            outputThread.start();
        } catch (Exception e) {
            fail("HEVC codec init failed", e);
        }
    }

    private void drainOutput(MediaCodec activeCodec) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean first = true;
        while (started) {
            try {
                int idx = activeCodec.dequeueOutputBuffer(info, 10000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i(TAG, "Output format: " + activeCodec.getOutputFormat());
                } else if (idx >= 0) {
                    boolean render = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0;
                    activeCodec.releaseOutputBuffer(idx, render);
                    if (render) lastRenderedAtMs = SystemClock.elapsedRealtime();
                    if (render && first) {
                        first = false;
                        Log.i(TAG, "First HEVC output released to surface");
                        mainHandler.post(firstFrameCb);
                    }
                }
            } catch (Exception e) {
                if (started) {
                    Log.e(TAG, "HEVC output failed", e);
                    started = false;
                    mainHandler.post(() -> errCb.onError("HEVC output failed"));
                }
                break;
            }
        }
    }

    private void fail(String message, Exception e) {
        failed = true;
        started = false;
        Log.e(TAG, message, e);
        mainHandler.post(() -> errCb.onError(message));
    }

    public long getLastRenderedAtMs() { return lastRenderedAtMs; }

    public synchronized void release() {
        released = true;
        started = false;
        if (outputThread != null) {
            try { outputThread.join(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            outputThread = null;
        }
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) {}
            try { codec.release(); } catch (Exception ignored) {}
            codec = null;
        }
    }

    private static List<byte[]> splitNals(byte[] data) {
        List<byte[]> nals = new ArrayList<>();
        int previous = -1;
        for (int i = 0; i + 2 < data.length;) {
            int size = 0;
            if (data[i] == 0 && data[i + 1] == 0) {
                if (i + 3 < data.length && data[i + 2] == 0 && data[i + 3] == 1) size = 4;
                else if (data[i + 2] == 1) size = 3;
            }
            if (size == 0) { i++; continue; }
            if (previous >= 0 && i > previous) nals.add(Arrays.copyOfRange(data, previous, i));
            previous = i + size;
            i += size;
        }
        if (previous >= 0 && previous < data.length) nals.add(Arrays.copyOfRange(data, previous, data.length));
        return nals;
    }
}
