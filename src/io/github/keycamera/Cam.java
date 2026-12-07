package io.github.keycamera;

import android.hardware.Camera;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.SurfaceHolder;

import java.io.FileDescriptor;
import java.util.ArrayList;
import java.util.List;

/**
 * Камера (старый android.hardware.Camera) и запись видео (MediaRecorder).
 * Все вызовы камеры — в своём потоке "cam"; публичные методы только ставят задачи в него,
 * события уходят в Listener через главный поток.
 */
final class Cam {
    static final String TAG = Store.TAG;

    interface Listener {
        void onCaps(Caps caps);

        void onOpenFailed();

        void onShutter();

        void onPicture(byte[] jpeg, boolean last);

        void onPictureFailed();

        void onFocus(boolean ok);

        void onRecordStarted(boolean audio);

        void onRecordFailed();

        void onRecordStopped(boolean ok, long ms);
    }

    /** Возможности открытой камеры и текущий размер превью (в координатах сенсора, альбомный). */
    static final class Caps {
        boolean front;
        int orientation, prevW, prevH, maxZoom, minEv, maxEv;
        List<String> flash = new ArrayList<String>(), effects = new ArrayList<String>(), wbs = new ArrayList<String>(),
                scenes = new ArrayList<String>(), bands = new ArrayList<String>();
        List<Integer> zoomRatios = new ArrayList<Integer>();
        List<String> videoSizes = new ArrayList<String>();

        boolean hasFlash() {
            return flash.contains("on") || flash.contains("torch");
        }

        float zoomRatio(int z) {
            return z >= 0 && z < zoomRatios.size() ? zoomRatios.get(z) / 100f : 1f;
        }
    }

    /** Снимок настроек для применения к камере; создаётся в главном потоке, дальше не меняется. */
    static final class Settings {
        int mode, zoom, ev, picW, picH, jpegQ, vidW, vidH, vidBitrate;
        String flash, effect, wb, scene, band;
        boolean torch, shutterSound, locked;
    }

    private final Listener l;
    private final Handler ui;
    private final HandlerThread thread;
    private final Handler ch;

    // ---- состояние потока cam ----
    private Camera cam;
    private final Camera.CameraInfo info = new Camera.CameraInfo();
    private SurfaceHolder holder;
    private boolean previewing;
    private Settings cur;
    private Caps caps;
    private MediaRecorder rec;
    private long recStartedAt, recMaxMs;
    private int shotsLeft;
    private boolean freeze;

    Cam(Listener l, Handler ui) {
        this.l = l;
        this.ui = ui;
        thread = new HandlerThread("cam");
        thread.start();
        ch = new Handler(thread.getLooper());
    }

    static int count() {
        return Camera.getNumberOfCameras();
    }

    // ---------------- API для главного потока ----------------

    void open(final boolean front, final Settings s) {
        ch.post(new Runnable() {
            @Override
            public void run() {
                openOnThread(front, s);
            }
        });
    }

    void close() {
        ch.post(new Runnable() {
            @Override
            public void run() {
                closeOnThread();
            }
        });
    }

    void quit() {
        close();
        thread.quitSafely();
    }

    void surface(final SurfaceHolder h) {
        ch.post(new Runnable() {
            @Override
            public void run() {
                holder = h;
                if (h == null) {
                    stopPreview();
                } else {
                    startPreview();
                }
            }
        });
    }

    void apply(final Settings s) {
        ch.post(new Runnable() {
            @Override
            public void run() {
                applyOnThread(s);
            }
        });
    }

    void focus() {
        ch.post(new Runnable() {
            @Override
            public void run() {
                Camera c = cam;
                if (c == null || !previewing) { post(false); return; }
                try {
                    c.autoFocus(new Camera.AutoFocusCallback() {
                        @Override
                        public void onAutoFocus(boolean ok, Camera camera) {
                            post(ok);
                        }
                    });
                } catch (Exception e) {
                    Log.e(TAG, "autoFocus: " + e);
                    post(false);
                }
            }

            void post(final boolean ok) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        l.onFocus(ok);
                    }
                });
            }
        });
    }

    void cancelFocus() {
        ch.post(new Runnable() {
            @Override
            public void run() {
                Camera c = cam;
                if (c != null) try { c.cancelAutoFocus(); } catch (Exception ignored) { }
            }
        });
    }

    /** Снять count кадров подряд; freeze — после последнего не возобновлять превью (экран подтверждения). */
    void capture(final int count, final boolean freezeAfter) {
        ch.post(new Runnable() {
            @Override
            public void run() {
                shotsLeft = count;
                freeze = freezeAfter;
                shoot();
            }
        });
    }

    void resumePreview() {
        ch.post(new Runnable() {
            @Override
            public void run() {
                startPreview();
            }
        });
    }

    void startRecord(final Settings s, final String path, final FileDescriptor fd, final long maxMs, final long maxBytes,
                     final boolean audio) {
        ch.post(new Runnable() {
            @Override
            public void run() {
                boolean ok = startRecordOnThread(s, path, fd, maxMs, maxBytes, audio);
                final boolean withAudio = ok && audio;
                if (!ok && audio) ok = startRecordOnThread(s, path, fd, maxMs, maxBytes, false); // микрофон занят
                final boolean fok = ok;
                if (!ok) startPreview();
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fok) l.onRecordStarted(withAudio);
                        else l.onRecordFailed();
                    }
                });
            }
        });
    }

    void stopRecord() {
        ch.post(new Runnable() {
            @Override
            public void run() {
                stopRecordOnThread();
            }
        });
    }

    // ---------------- поток cam ----------------

    private void openOnThread(boolean wantFront, Settings s) {
        if (cam != null) closeOnThread();
        int n = Camera.getNumberOfCameras(), id = 0;
        for (int k = 0; k < n; k++) {
            Camera.getCameraInfo(k, info);
            if ((info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) == wantFront) { id = k; break; }
        }
        Camera.getCameraInfo(id, info);
        Camera c;
        try {
            c = Camera.open(id);
        } catch (Exception e) {
            Log.e(TAG, "open: " + e);
            ui.post(new Runnable() {
                @Override
                public void run() {
                    l.onOpenFailed();
                }
            });
            return;
        }
        boolean front = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
        Caps k = new Caps();
        k.front = front;
        k.orientation = info.orientation;
        Camera.Parameters p = c.getParameters();
        addAll(k.flash, p.getSupportedFlashModes());
        addAll(k.effects, p.getSupportedColorEffects());
        addAll(k.wbs, p.getSupportedWhiteBalance());
        addAll(k.scenes, p.getSupportedSceneModes());
        addAll(k.bands, p.getSupportedAntibanding());
        if (p.isZoomSupported()) {
            k.maxZoom = p.getMaxZoom();
            List<Integer> zr = p.getZoomRatios();
            if (zr != null) k.zoomRatios.addAll(zr);
        }
        k.minEv = p.getMinExposureCompensation();
        k.maxEv = p.getMaxExposureCompensation();
        List<Camera.Size> vs = p.getSupportedVideoSizes();
        if (vs != null) for (Camera.Size sz : vs) k.videoSizes.add(sz.width + "x" + sz.height);
        // экран всегда вертикально; фронтальную камеру система ещё и зеркалит
        int disp = front ? (360 - info.orientation % 360) % 360 : info.orientation % 360;
        c.setDisplayOrientation(disp);
        cam = c;
        caps = k;
        cur = null;
        previewing = false;
        applyOnThread(s);
        startPreview();
    }

    private static void addAll(List<String> to, List<String> from) {
        if (from != null) to.addAll(from);
    }

    private void closeOnThread() {
        if (rec != null) stopRecordOnThread();
        Camera c = cam;
        cam = null;
        previewing = false;
        cur = null;
        if (c == null) return;
        try { c.stopPreview(); } catch (Exception ignored) { }
        c.release();
    }

    private void startPreview() {
        Camera c = cam;
        if (c == null || holder == null || previewing) return;
        try {
            c.setPreviewDisplay(holder);
            c.startPreview();
            previewing = true;
        } catch (Exception e) {
            Log.e(TAG, "preview: " + e);
        }
    }

    private void stopPreview() {
        Camera c = cam;
        if (c != null && previewing) try { c.stopPreview(); } catch (Exception ignored) { }
        previewing = false;
    }

    private static boolean has(List<String> l, String v) {
        return l != null && v != null && l.contains(v);
    }

    /** Размер превью: для фото — 4:3, как снимок; для видео — размер видео (так требует MediaRecorder на MTK). */
    private static int[] previewSize(Camera.Parameters p, Settings s) {
        int w = s.mode == Prefs.MODE_VIDEO ? s.vidW : 640, h = s.mode == Prefs.MODE_VIDEO ? s.vidH : 480;
        for (Camera.Size sz : p.getSupportedPreviewSizes()) if (sz.width == w && sz.height == h) return new int[]{w, h};
        for (Camera.Size sz : p.getSupportedPreviewSizes()) if (sz.width == 640 && sz.height == 480) return new int[]{640, 480};
        return new int[]{p.getPreviewSize().width, p.getPreviewSize().height};
    }

    private void applyOnThread(Settings s) {
        Camera c = cam;
        if (c == null) return;
        Camera.Parameters p = c.getParameters();
        boolean recording = rec != null;
        boolean restart = false;
        if (!recording) {
            int[] ps = previewSize(p, s);
            boolean modeChanged = cur == null || cur.mode != s.mode;
            if (p.getPreviewSize().width != ps[0] || p.getPreviewSize().height != ps[1] || modeChanged) {
                restart = true;
                p.setPreviewSize(ps[0], ps[1]);
                p.setRecordingHint(s.mode == Prefs.MODE_VIDEO);
                // фото: самый широкий диапазон до 30 к/с (длиннее выдержка в темноте); видео — ровные 30
                int[] best = null;
                for (int[] r : p.getSupportedPreviewFpsRange()) {
                    if (r[1] > 30000) continue;
                    if (best == null || r[1] > best[1]
                            || (r[1] == best[1] && (s.mode == Prefs.MODE_VIDEO ? r[0] > best[0] : r[0] < best[0]))) best = r;
                }
                if (best != null) p.setPreviewFpsRange(best[0], best[1]);
                caps.prevW = ps[0];
                caps.prevH = ps[1];
            }
            p.setPictureSize(s.picW, s.picH);
            p.setJpegQuality(s.jpegQ);
            p.setRotation(info.orientation); // телефон всегда вертикально → JPEG уже повёрнут
        }
        if (has(p.getSupportedSceneModes(), s.scene)) p.setSceneMode(s.scene);
        List<String> fm = p.getSupportedFlashModes();
        String flash = s.mode == Prefs.MODE_VIDEO ? (s.torch ? "torch" : "off") : s.flash;
        if (has(fm, flash)) p.setFlashMode(flash);
        if (!s.locked) {
            List<String> focus = p.getSupportedFocusModes();
            String want = s.mode == Prefs.MODE_VIDEO ? Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
                    : Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE;
            if (has(focus, want)) p.setFocusMode(want);
            else if (has(focus, Camera.Parameters.FOCUS_MODE_AUTO)) p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
        }
        if (has(p.getSupportedColorEffects(), s.effect)) p.setColorEffect(s.effect);
        if (has(p.getSupportedWhiteBalance(), s.wb)) p.setWhiteBalance(s.wb);
        if (has(p.getSupportedAntibanding(), s.band)) p.setAntibanding(s.band);
        p.setExposureCompensation(Math.max(p.getMinExposureCompensation(), Math.min(p.getMaxExposureCompensation(), s.ev)));
        if (p.isZoomSupported()) p.setZoom(Math.max(0, Math.min(p.getMaxZoom(), s.zoom)));
        if (p.isAutoExposureLockSupported()) p.setAutoExposureLock(s.locked);
        if (p.isAutoWhiteBalanceLockSupported()) p.setAutoWhiteBalanceLock(s.locked);
        boolean wasPreviewing = previewing;
        if (restart) stopPreview();
        try {
            c.setParameters(p);
        } catch (Exception e) {
            Log.e(TAG, "params: " + e);
        }
        try {
            c.enableShutterSound(s.shutterSound);
        } catch (Exception ignored) {
        }
        cur = s;
        if (restart && wasPreviewing) startPreview();
        if (restart || caps.prevW == 0) {
            if (caps.prevW == 0) { caps.prevW = p.getPreviewSize().width; caps.prevH = p.getPreviewSize().height; }
            final Caps k = caps;
            ui.post(new Runnable() {
                @Override
                public void run() {
                    l.onCaps(k);
                }
            });
        }
    }

    // ---- снимок / серия ----

    private final Camera.ShutterCallback shutterCb = new Camera.ShutterCallback() {
        @Override
        public void onShutter() {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    l.onShutter();
                }
            });
        }
    };

    private final Camera.PictureCallback jpegCb = new Camera.PictureCallback() {
        @Override
        public void onPictureTaken(final byte[] jpg, Camera c) {
            previewing = false;
            shotsLeft--;
            final boolean last = shotsLeft <= 0;
            if (!last || !freeze) startPreview();
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (jpg == null) l.onPictureFailed();
                    else l.onPicture(jpg, last);
                }
            });
            if (!last) ch.postDelayed(shootNext, 120);
        }
    };

    private final Runnable shootNext = new Runnable() {
        @Override
        public void run() {
            shoot();
        }
    };

    private void shoot() {
        Camera c = cam;
        if (c == null || !previewing || shotsLeft <= 0) {
            shotsLeft = 0;
            ui.post(new Runnable() {
                @Override
                public void run() {
                    l.onPictureFailed();
                }
            });
            return;
        }
        try {
            c.takePicture(shutterCb, null, jpegCb);
        } catch (Exception e) {
            Log.e(TAG, "takePicture: " + e);
            shotsLeft = 0;
            ui.post(new Runnable() {
                @Override
                public void run() {
                    l.onPictureFailed();
                }
            });
        }
    }

    // ---- видео ----

    private boolean startRecordOnThread(Settings s, String path, FileDescriptor fd, long maxMs, long maxBytes, boolean audio) {
        Camera c = cam;
        if (c == null || holder == null || rec != null) return false;
        MediaRecorder r = new MediaRecorder();
        try {
            c.unlock();
            r.setCamera(c);
            if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            r.setVideoSource(MediaRecorder.VideoSource.CAMERA);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            r.setVideoSize(s.vidW, s.vidH);
            r.setVideoFrameRate(30);
            r.setVideoEncodingBitRate(s.vidBitrate);
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                r.setAudioSamplingRate(44100);
                r.setAudioChannels(1);
                r.setAudioEncodingBitRate(96000);
            }
            r.setOrientationHint(info.orientation);
            if (fd != null) r.setOutputFile(fd);
            else r.setOutputFile(path);
            if (maxMs > 0) r.setMaxDuration((int) Math.min(Integer.MAX_VALUE, maxMs));
            if (maxBytes > 0) r.setMaxFileSize(maxBytes);
            r.setPreviewDisplay(holder.getSurface());
            r.setOnInfoListener(new MediaRecorder.OnInfoListener() {
                @Override
                public void onInfo(MediaRecorder mr, int what, int extra) {
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                            || what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) stopRecordOnThread();
                }
            });
            r.setOnErrorListener(new MediaRecorder.OnErrorListener() {
                @Override
                public void onError(MediaRecorder mr, int what, int extra) {
                    Log.e(TAG, "recorder error " + what + "/" + extra);
                    stopRecordOnThread();
                }
            });
            r.prepare();
            r.start();
            recStartedAt = android.os.SystemClock.uptimeMillis();
            recMaxMs = maxMs;
        } catch (Exception e) {
            Log.e(TAG, "record start (audio=" + audio + "): " + e);
            try { r.reset(); } catch (Exception ignored) { }
            r.release();
            try { c.lock(); } catch (Exception ignored) { }
            return false;
        }
        rec = r;
        return true;
    }

    private void stopRecordOnThread() {
        MediaRecorder r = rec;
        if (r == null) return;
        rec = null;
        long ms = android.os.SystemClock.uptimeMillis() - recStartedAt;
        if (recMaxMs > 0) ms = Math.min(ms, recMaxMs); // по лимиту рекордер встал сам, событие приходит позже
        final long fms = ms;
        boolean ok = true;
        try {
            r.stop();
        } catch (RuntimeException e) { // ни одного кадра — файл негодный
            Log.e(TAG, "record stop: " + e);
            ok = false;
        }
        try { r.reset(); } catch (Exception ignored) { }
        r.release();
        Camera c = cam;
        if (c != null) {
            try { c.lock(); } catch (Exception ignored) { }
            if (cur != null && cur.torch) {
                try {
                    Camera.Parameters p = c.getParameters();
                    p.setFlashMode("off");
                    c.setParameters(p);
                } catch (Exception ignored) { }
            }
            // после MediaRecorder превью на MTK может встать: перезапускаем
            previewing = false;
            try { c.stopPreview(); } catch (Exception ignored) { }
            startPreview();
        }
        final boolean fok = ok;
        ui.post(new Runnable() {
            @Override
            public void run() {
                l.onRecordStopped(fok, fms);
            }
        });
    }
}
