package io.github.keycamera;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.RectF;
import android.media.MediaActionSound;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.io.File;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/** Камера для CT07: фото, серия, таймер, видео; ответ на IMAGE_CAPTURE / VIDEO_CAPTURE. Только кнопки. */
public final class CameraActivity extends Activity implements Cam.Listener, SurfaceHolder.Callback {
    static final String TAG = Store.TAG;
    static final int I_NORMAL = 0, I_IMAGE = 1, I_VIDEO = 2;
    static final int F_NONE = 0, F_BUSY = 1, F_OK = 2, F_FAIL = 3;

    // пункты меню
    private static final int S_PIC = 1, S_JPEG = 2, S_FLASH = 3, S_TIMER = 4, S_BURST = 5, S_VID = 6, S_AUDIO = 7,
            S_EFFECT = 8, S_WB = 9, S_SCENE = 10, S_EV = 11, S_BAND = 12, S_GRID = 13, S_SOUND = 14, S_COLOR = 15,
            S_FONT = 16, S_HELP = 17, S_EXIT = 18, S_CAM = 19;

    final Handler h = new Handler();
    private HandlerThread ioThread;
    private Handler io;
    Prefs pr;
    ThemeColors t;
    private Cam cam;
    Cam.Caps caps;
    private FrameLayout root;
    private SurfaceView surface;
    CameraView view;
    private MediaActionSound sound;

    // запуск
    int intentMode = I_NORMAL;
    private Uri outUri;
    private long limitMs, limitBytes;
    private int vidQOverride = -1;

    // состояние
    private boolean opened, permAsked;
    int zoom;
    boolean torch, locked;
    boolean busy;
    int shotsTotal, shotsDone;
    boolean recording;
    long recStart;
    int countdown;
    boolean reviewing;
    Bitmap reviewBmp;
    private byte[] reviewJpeg;
    private File recFile;
    private ParcelFileDescriptor recPfd;
    private Uri reviewUri;
    long reviewMs;
    Store.Last last;
    String error;

    // временные элементы экрана
    String snack;
    long snackUntil, flashUntil, zoomUntil;
    int focus = F_NONE;
    CameraView.Sheet sheet;
    boolean help;

    private int downCode = -1;
    private boolean longFired;

    @Override
    protected void onCreate(Bundle b) {
        MouseMode.removeSelf(this);
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        pr = new Prefs(this);
        t = ThemeColors.from(ThemeColors.SEEDS[pr.seed], true);
        readIntent(getIntent());
        ioThread = new HandlerThread("io");
        ioThread.start();
        io = new Handler(ioThread.getLooper());
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        surface = new SurfaceView(this);
        view = new CameraView(this);
        root.addView(surface, new FrameLayout.LayoutParams(1, 1));
        root.addView(view);
        setContentView(root);
        surface.getHolder().addCallback(this);
        cam = new Cam(this, h);
    }

    private void readIntent(Intent i) {
        String a = i.getAction();
        if (MediaStore.ACTION_IMAGE_CAPTURE.equals(a)) intentMode = I_IMAGE;
        else if (MediaStore.ACTION_VIDEO_CAPTURE.equals(a)) intentMode = I_VIDEO;
        else if (MediaStore.INTENT_ACTION_VIDEO_CAMERA.equals(a)) pr.mode = Prefs.MODE_VIDEO;
        else if (MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA.equals(a)) pr.mode = Prefs.MODE_PHOTO;
        if (intentMode == I_NORMAL) return;
        pr.mode = intentMode == I_VIDEO ? Prefs.MODE_VIDEO : Prefs.MODE_PHOTO;
        try {
            outUri = i.getParcelableExtra(MediaStore.EXTRA_OUTPUT);
        } catch (Exception e) {
            outUri = null;
        }
        limitMs = i.getIntExtra(MediaStore.EXTRA_DURATION_LIMIT, 0) * 1000L;
        limitBytes = i.getLongExtra(MediaStore.EXTRA_SIZE_LIMIT, 0);
        if (i.hasExtra(MediaStore.EXTRA_VIDEO_QUALITY)) vidQOverride = i.getIntExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1) == 0 ? 0 : 1;
        if (i.hasExtra("android.intent.extras.CAMERA_FACING")) pr.front = i.getIntExtra("android.intent.extras.CAMERA_FACING", 0) == 1;
        setResult(RESULT_CANCELED);
    }

    @Override
    protected void onResume() {
        super.onResume();
        List<String> need = new ArrayList<String>();
        for (String p : new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO,
                Manifest.permission.WRITE_EXTERNAL_STORAGE}) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!permAsked) {
                permAsked = true;
                requestPermissions(need.toArray(new String[need.size()]), 1);
            }
            return;
        }
        open();
        loadLast();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            open();
            loadLast();
        } else {
            error = "Нет доступа к камере";
            view.invalidate();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        cancelCountdown();
        if (recording) stopRecord(); // красная кнопка, звонок — запись сохраняем
        cam.close();
        opened = false;
        busy = false;
        pr.save();
    }

    @Override
    protected void onDestroy() {
        cam.quit();
        ioThread.quitSafely();
        if (sound != null) sound.release();
        closePfd();
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_UI_HIDDEN && sound != null) {
            sound.release();
            sound = null;
        }
    }

    private void open() {
        if (opened) return;
        opened = true;
        error = null;
        cam.open(pr.front, settings());
    }

    private void loadLast() {
        if (intentMode != I_NORMAL || checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) return;
        final int size = view.thumbPx();
        io.post(new Runnable() {
            @Override
            public void run() {
                final Store.Last l = Store.findLast(CameraActivity.this, size);
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        last = l;
                        view.invalidate();
                    }
                });
            }
        });
    }

    int vidQ() {
        return vidQOverride >= 0 ? vidQOverride : pr.vidQ;
    }

    Cam.Settings settings() {
        Cam.Settings s = new Cam.Settings();
        s.mode = pr.mode;
        s.zoom = zoom;
        s.ev = pr.ev;
        s.picW = Prefs.PIC[pr.picSize][0];
        s.picH = Prefs.PIC[pr.picSize][1];
        s.jpegQ = Prefs.JPEG_Q[pr.jpegQ];
        int q = vidQ();
        s.vidW = Prefs.VID[q][0];
        s.vidH = Prefs.VID[q][1];
        s.vidBitrate = Prefs.VID_BITRATE[q];
        s.flash = Prefs.FLASH[pr.flash];
        s.effect = pr.effect;
        s.wb = pr.wb;
        s.scene = pr.scene;
        s.band = pr.band;
        s.torch = torch;
        s.shutterSound = pr.shutter;
        s.locked = locked;
        return s;
    }

    private void apply() {
        cam.apply(settings());
        view.invalidate();
    }

    void show(String s) {
        snack = s;
        snackUntil = SystemClock.uptimeMillis() + 1600;
        view.invalidate();
        view.postInvalidateDelayed(1650);
    }

    private void play(int what) {
        if (!pr.shutter) return;
        if (sound == null) {
            sound = new MediaActionSound();
            sound.load(MediaActionSound.FOCUS_COMPLETE);
        }
        sound.play(what);
    }

    // ---------------- поверхность превью ----------------

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        cam.surface(holder);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int hh) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        cam.surface(null);
    }

    private void layoutSurface() {
        int w = root.getWidth(), hh = root.getHeight();
        if (w == 0) {
            root.post(new Runnable() {
                @Override
                public void run() {
                    layoutSurface();
                }
            });
            return;
        }
        RectF r = view.previewRect(w, hh);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.round(r.width()), Math.round(r.height()),
                Gravity.TOP | Gravity.LEFT);
        lp.leftMargin = Math.round(r.left);
        lp.topMargin = Math.round(r.top);
        surface.setLayoutParams(lp);
        view.invalidate();
    }

    // ---------------- события камеры ----------------

    @Override
    public void onCaps(Cam.Caps k) {
        caps = k;
        zoom = Math.min(zoom, k.maxZoom);
        layoutSurface();
        refreshSheet(); // у фронтальной нет вспышки
    }

    @Override
    public void onOpenFailed() {
        opened = false;
        error = "Камера занята";
        view.invalidate();
    }

    @Override
    public void onShutter() {
        flashUntil = SystemClock.uptimeMillis() + 120;
        view.invalidate();
        view.postInvalidateDelayed(130);
    }

    @Override
    public void onPicture(final byte[] jpg, boolean lastShot) {
        shotsDone++;
        if (lastShot) busy = false;
        if (intentMode == I_IMAGE) {
            reviewJpeg = jpg;
            reviewBmp = decodeScreen(jpg);
            reviewing = true;
            view.invalidate();
            return;
        }
        final int size = view.thumbPx();
        io.post(new Runnable() {
            @Override
            public void run() {
                final File f = Store.writeJpeg(jpg);
                if (f == null) {
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            show("Не удалось сохранить");
                        }
                    });
                    return;
                }
                final Store.Last l = new Store.Last();
                l.uri = Uri.fromFile(f);
                l.mime = "image/jpeg";
                l.thumb = Store.thumb(jpg, size);
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        last = l;
                        view.invalidate();
                    }
                });
                Store.scan(CameraActivity.this, f, "image/jpeg", new Store.Scanned() {
                    @Override
                    public void done(Uri uri) {
                        if (uri != null) l.uri = uri;
                    }
                });
            }
        });
        view.invalidate();
    }

    @Override
    public void onPictureFailed() {
        busy = false;
        show("Снимок не получился");
    }

    @Override
    public void onFocus(boolean ok) {
        focus = ok ? F_OK : F_FAIL;
        view.invalidate();
        if (!locked) {
            h.removeCallbacks(clearFocus);
            h.postDelayed(clearFocus, 1500);
        }
    }

    private final Runnable clearFocus = new Runnable() {
        @Override
        public void run() {
            if (locked) return;
            focus = F_NONE;
            cam.cancelFocus(); // назад к непрерывному фокусу
            view.invalidate();
        }
    };

    @Override
    public void onRecordStarted(boolean audio) {
        busy = false;
        recording = true;
        recStart = SystemClock.uptimeMillis();
        if (!audio && pr.audio) show("Без звука: микрофон недоступен");
        h.post(recTick);
        view.invalidate();
    }

    @Override
    public void onRecordFailed() {
        busy = false;
        closePfd();
        if (recFile != null) recFile.delete();
        recFile = null;
        show("Запись не запустилась");
    }

    @Override
    public void onRecordStopped(boolean ok, long ms) {
        recording = false;
        busy = false;
        torch = false;
        // ms считает поток камеры: при остановке по лимиту событие приходит позже лимита
        h.removeCallbacks(recTick);
        closePfd();
        final File f = recFile;
        recFile = null;
        play(MediaActionSound.STOP_VIDEO_RECORDING);
        if (!ok) {
            if (f != null) f.delete();
            show("Слишком коротко");
            view.invalidate();
            return;
        }
        if (intentMode == I_VIDEO) {
            reviewing = true;
            reviewMs = ms;
            reviewUri = outUri;
            if (f != null) {
                reviewUri = Uri.fromFile(f);
                Store.scan(this, f, "video/mp4", new Store.Scanned() {
                    @Override
                    public void done(final Uri uri) {
                        h.post(new Runnable() {
                            @Override
                            public void run() {
                                if (uri != null && reviewUri != null && reviewUri.getPath() != null
                                        && reviewUri.getPath().equals(f.getAbsolutePath())) reviewUri = uri;
                            }
                        });
                    }
                });
            }
            view.invalidate();
            return;
        }
        if (f == null) return;
        final int size = view.thumbPx();
        Store.scan(this, f, "video/mp4", new Store.Scanned() {
            @Override
            public void done(final Uri uri) {
                final Store.Last l = new Store.Last();
                l.uri = uri != null ? uri : Uri.fromFile(f);
                l.mime = "video/mp4";
                l.thumb = uri != null ? Store.videoThumb(CameraActivity.this, uri, size) : null;
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        last = l;
                        view.invalidate();
                    }
                });
            }
        });
        show("Видео сохранено");
    }

    private final Runnable recTick = new Runnable() {
        @Override
        public void run() {
            if (!recording) return;
            view.invalidate();
            h.postDelayed(this, 500);
        }
    };

    // ---------------- действия ----------------

    private void shutter() {
        if (error != null) {
            error = null;
            opened = false;
            open();
            view.invalidate();
            return;
        }
        if (caps == null || busy) return;
        if (pr.mode == Prefs.MODE_VIDEO) {
            if (recording) { stopRecord(); return; }
        }
        int sec = Prefs.TIMERS[pr.timer];
        if (sec > 0) startCountdown(sec);
        else fire();
    }

    private void fire() {
        if (pr.mode == Prefs.MODE_VIDEO) startRecord();
        else takePhoto();
    }

    private void takePhoto() {
        if (intentMode == I_NORMAL && Store.free() < 2L * 1024 * 1024) { show("Нет места в памяти"); return; }
        busy = true;
        shotsTotal = intentMode == I_NORMAL && pr.burstOn ? Prefs.BURSTS[pr.burst] : 1;
        shotsDone = 0;
        cam.capture(shotsTotal, intentMode == I_IMAGE);
        view.invalidate();
    }

    private void startRecord() {
        long free = Store.free();
        String path = null;
        ParcelFileDescriptor pfd = null;
        if (intentMode == I_VIDEO && outUri != null) {
            // rwt: при «Переснять» запись идёт в тот же файл, хвост прошлой записи не нужен
            for (String m : new String[]{"rwt", "rw", "w"}) {
                try {
                    pfd = getContentResolver().openFileDescriptor(outUri, m);
                    if (pfd != null) break;
                } catch (Exception e) {
                    Log.e(TAG, "output " + m + ": " + e);
                }
            }
        }
        if (pfd == null) {
            if (free < 10L * 1024 * 1024) { show("Мало места для видео"); return; }
            recFile = Store.newFile("VID", ".mp4");
            path = recFile.getAbsolutePath();
        }
        recPfd = pfd;
        long maxBytes = free == Long.MAX_VALUE ? 0 : free - 5L * 1024 * 1024;
        if (limitBytes > 0) maxBytes = maxBytes > 0 ? Math.min(maxBytes, limitBytes) : limitBytes;
        boolean audio = pr.audio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        busy = true;
        play(MediaActionSound.START_VIDEO_RECORDING);
        cam.startRecord(settings(), path, pfd == null ? null : pfd.getFileDescriptor(), limitMs, maxBytes, audio);
        view.invalidate();
    }

    private void stopRecord() {
        if (!recording) return;
        busy = true;
        cam.stopRecord();
        view.invalidate();
    }

    private void closePfd() {
        if (recPfd != null) try { recPfd.close(); } catch (Exception ignored) { }
        recPfd = null;
    }

    private final Runnable countTick = new Runnable() {
        @Override
        public void run() {
            if (countdown <= 0) return;
            countdown--;
            if (countdown == 0) {
                view.invalidate();
                fire();
                return;
            }
            play(MediaActionSound.FOCUS_COMPLETE);
            view.invalidate();
            h.postDelayed(this, 1000);
        }
    };

    private void startCountdown(int sec) {
        countdown = sec;
        play(MediaActionSound.FOCUS_COMPLETE);
        h.postDelayed(countTick, 1000);
        view.invalidate();
    }

    private void cancelCountdown() {
        if (countdown == 0) return;
        countdown = 0;
        h.removeCallbacks(countTick);
        view.invalidate();
    }

    private Bitmap decodeScreen(byte[] jpg) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpg, 0, jpg.length, o);
            int s = 1;
            while (o.outWidth / (s * 2) >= view.getWidth() && o.outHeight / (s * 2) >= view.getHeight()) s *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = s;
            return BitmapFactory.decodeByteArray(jpg, 0, jpg.length, o);
        } catch (Throwable e) {
            return null;
        }
    }

    /** Экран подтверждения: OK — отдать результат вызвавшему приложению. */
    private void accept() {
        if (intentMode == I_IMAGE && reviewJpeg != null) {
            final byte[] jpg = reviewJpeg;
            final Uri out = outUri;
            busy = true;
            view.invalidate();
            io.post(new Runnable() {
                @Override
                public void run() {
                    Intent res = null;
                    boolean ok = true;
                    if (out != null) {
                        try {
                            OutputStream o = getContentResolver().openOutputStream(out);
                            o.write(jpg);
                            o.close();
                            res = new Intent().setData(out);
                        } catch (Exception e) {
                            Log.e(TAG, "write output: " + e);
                            ok = false;
                        }
                    } else {
                        BitmapFactory.Options op = new BitmapFactory.Options();
                        op.inSampleSize = 4;
                        Bitmap small = BitmapFactory.decodeByteArray(jpg, 0, jpg.length, op);
                        res = new Intent("inline-data").putExtra("data", small);
                    }
                    final boolean fok = ok;
                    final Intent fres = res;
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            if (!fok) { show("Не удалось сохранить"); return; }
                            setResult(RESULT_OK, fres);
                            finish();
                        }
                    });
                }
            });
        } else if (intentMode == I_VIDEO && reviewUri != null) {
            Intent res = new Intent().setData(reviewUri);
            res.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            setResult(RESULT_OK, res);
            finish();
        }
    }

    private void retake() {
        reviewing = false;
        reviewJpeg = null;
        reviewBmp = null;
        if (intentMode == I_VIDEO && reviewUri != null && outUri == null) {
            // своё видео в DCIM удаляем; в EXTRA_OUTPUT следующая запись перезапишет файл
            final Uri u = reviewUri;
            io.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        ContentResolver cr = getContentResolver();
                        if ("file".equals(u.getScheme())) new File(u.getPath()).delete();
                        else cr.delete(u, null, null);
                    } catch (Exception e) {
                        Log.e(TAG, "delete: " + e);
                    }
                }
            });
        }
        reviewUri = null;
        if (intentMode == I_IMAGE) cam.resumePreview();
        view.invalidate();
    }

    private void switchMode() {
        if (intentMode != I_NORMAL || recording || busy || countdown > 0) return;
        pr.mode = pr.mode == Prefs.MODE_PHOTO ? Prefs.MODE_VIDEO : Prefs.MODE_PHOTO;
        torch = false;
        unlock();
        apply();
        show(pr.mode == Prefs.MODE_PHOTO ? "Фото" : "Видео");
    }

    private void switchCamera() {
        if (recording || busy || countdown > 0) return;
        if (Cam.count() < 2) { show("Камера одна"); return; }
        pr.front = !pr.front;
        zoom = 0;
        torch = false;
        locked = false;
        focus = F_NONE;
        cam.open(pr.front, settings());
        show(pr.front ? "Фронтальная камера" : "Задняя камера");
    }

    private void cycleFlash() {
        if (caps == null) return;
        if (!caps.hasFlash()) { show("У этой камеры нет вспышки"); return; }
        if (pr.mode == Prefs.MODE_VIDEO) {
            torch = !torch;
            show(torch ? "Подсветка вкл" : "Подсветка выкл");
        } else {
            pr.flash = (pr.flash + 1) % Prefs.FLASH.length;
            show("Вспышка: " + Prefs.FLASH_NAMES[pr.flash].toLowerCase());
        }
        apply();
    }

    private void cycleTimer() {
        pr.timer = (pr.timer + 1) % Prefs.TIMERS.length;
        show(pr.timer == 0 ? "Таймер выкл" : "Таймер " + Prefs.TIMERS[pr.timer] + " с");
    }

    private void toggleBurst() {
        if (pr.mode != Prefs.MODE_PHOTO || intentMode != I_NORMAL) { show("Серия — только для фото"); return; }
        pr.burstOn = !pr.burstOn;
        show(pr.burstOn ? "Серия: " + Prefs.BURSTS[pr.burst] + " снимков" : "Серия выкл");
    }

    private void changeEv(int delta) {
        int lo = caps != null ? Math.max(-3, caps.minEv) : -3, hi = caps != null ? Math.min(3, caps.maxEv) : 3;
        pr.ev = Math.max(lo, Math.min(hi, pr.ev + delta));
        show("Экспозиция " + evText(pr.ev));
        apply();
    }

    static String evText(int ev) {
        return ev > 0 ? "+" + ev : ev < 0 ? "−" + (-ev) : "0";
    }

    private void zoomBy(int delta) {
        if (caps == null || caps.maxZoom == 0) return;
        int z = Math.max(0, Math.min(caps.maxZoom, zoom + delta));
        zoomUntil = SystemClock.uptimeMillis() + 1500;
        view.postInvalidateDelayed(1550);
        if (z == zoom) { view.invalidate(); return; }
        zoom = z;
        apply();
    }

    private void focusNow() {
        if (caps == null || locked) return;
        focus = F_BUSY;
        h.removeCallbacks(clearFocus);
        cam.focus();
        view.invalidate();
    }

    private void toggleLock() {
        if (caps == null || busy) return;
        if (locked) {
            unlock();
            apply();
            show("Фокус и экспозиция — авто");
        } else {
            locked = true;
            focus = F_BUSY;
            h.removeCallbacks(clearFocus);
            cam.focus();
            apply();
            show("Фокус и экспозиция зафиксированы");
        }
    }

    private void unlock() {
        if (!locked) return;
        locked = false;
        focus = F_NONE;
        cam.cancelFocus();
    }

    private void openLast() {
        if (last == null || last.uri == null) { show("Снимков пока нет"); return; }
        Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(last.uri, last.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setPackage("io.github.keygallery");
        if (i.resolveActivity(getPackageManager()) == null) i.setPackage(null);
        try {
            startActivity(i);
        } catch (Exception e) {
            show("Нет приложения для просмотра");
        }
    }

    /** Быстрый перебор значения (эффект, баланс белого, сюжет) среди поддержанных камерой. */
    private String cycle(String[] keys, List<String> supported, String cur, int delta) {
        int n = keys.length, i = 0;
        for (int k = 0; k < n; k++) if (keys[k].equals(cur)) i = k;
        for (int step = 0; step < n; step++) {
            i = (i + delta + n) % n;
            if (supported == null || supported.isEmpty() || supported.contains(keys[i])) return keys[i];
        }
        return cur;
    }

    private void quick(int what) {
        if (caps == null) return;
        switch (what) {
            case S_EFFECT:
                pr.effect = cycle(Prefs.EFFECT, caps.effects, pr.effect, 1);
                show("Эффект: " + Prefs.label(Prefs.EFFECT, Prefs.EFFECT_NAMES, pr.effect));
                break;
            case S_WB:
                pr.wb = cycle(Prefs.WB, caps.wbs, pr.wb, 1);
                show("Баланс белого: " + Prefs.label(Prefs.WB, Prefs.WB_NAMES, pr.wb));
                break;
            case S_SCENE:
                pr.scene = cycle(Prefs.SCENE, caps.scenes, pr.scene, 1);
                show("Сюжет: " + Prefs.label(Prefs.SCENE, Prefs.SCENE_NAMES, pr.scene));
                break;
        }
        apply();
    }

    // ---------------- меню ----------------

    private void openSheet() {
        CameraView.Sheet s = new CameraView.Sheet();
        s.title = pr.mode == Prefs.MODE_VIDEO ? "Настройки видео" : "Настройки фото";
        int[] ids = pr.mode == Prefs.MODE_VIDEO
                ? new int[]{S_CAM, S_VID, S_AUDIO, S_TIMER, S_EFFECT, S_WB, S_SCENE, S_EV, S_BAND, S_GRID, S_SOUND, S_COLOR, S_FONT, S_HELP, S_EXIT}
                : new int[]{S_CAM, S_PIC, S_JPEG, S_FLASH, S_TIMER, S_BURST, S_EFFECT, S_WB, S_SCENE, S_EV, S_BAND, S_GRID, S_SOUND, S_COLOR, S_FONT, S_HELP, S_EXIT};
        if (intentMode == I_VIDEO && vidQOverride >= 0) ids = remove(ids, S_VID);
        if (intentMode != I_NORMAL) ids = remove(ids, S_BURST);
        if (Cam.count() < 2) ids = remove(ids, S_CAM);
        s.ids = ids;
        s.name = new String[ids.length];
        s.value = new String[ids.length];
        for (int i = 0; i < ids.length; i++) s.name[i] = sheetName(ids[i]);
        sheet = s;
        refreshSheet();
    }

    private static int[] remove(int[] a, int v) {
        int n = 0;
        for (int x : a) if (x != v) n++;
        int[] r = new int[n];
        n = 0;
        for (int x : a) if (x != v) r[n++] = x;
        return r;
    }

    private static String sheetName(int id) {
        switch (id) {
            case S_CAM: return "Камера";
            case S_PIC: return "Размер фото";
            case S_JPEG: return "Качество JPEG";
            case S_FLASH: return "Вспышка";
            case S_TIMER: return "Таймер";
            case S_BURST: return "Серия";
            case S_VID: return "Качество видео";
            case S_AUDIO: return "Звук в видео";
            case S_EFFECT: return "Эффект";
            case S_WB: return "Баланс белого";
            case S_SCENE: return "Сюжет";
            case S_EV: return "Экспозиция";
            case S_BAND: return "Антимерцание";
            case S_GRID: return "Сетка";
            case S_SOUND: return "Звуки камеры";
            case S_COLOR: return "Цвет темы";
            case S_FONT: return "Размер шрифта";
            case S_HELP: return "Кнопки";
            default: return "Выход";
        }
    }

    private void refreshSheet() {
        CameraView.Sheet s = sheet;
        if (s == null) return;
        for (int i = 0; i < s.ids.length; i++) s.value[i] = sheetValue(s.ids[i]);
        view.invalidate();
    }

    private String sheetValue(int id) {
        switch (id) {
            case S_CAM: return pr.front ? "Фронтальная" : "Задняя";
            case S_PIC: return Prefs.PIC_NAMES[pr.picSize];
            case S_JPEG: return Prefs.JPEG_NAMES[pr.jpegQ];
            case S_FLASH: return caps != null && !caps.hasFlash() ? "Нет" : Prefs.FLASH_NAMES[pr.flash];
            case S_TIMER: return pr.timer == 0 ? "Выкл" : Prefs.TIMERS[pr.timer] + " с";
            case S_BURST: return pr.burstOn ? Prefs.BURSTS[pr.burst] + " кадров" : "Выкл";
            case S_VID: return Prefs.VID_NAMES[pr.vidQ];
            case S_AUDIO: return pr.audio ? "Вкл" : "Выкл";
            case S_EFFECT: return Prefs.label(Prefs.EFFECT, Prefs.EFFECT_NAMES, pr.effect);
            case S_WB: return Prefs.label(Prefs.WB, Prefs.WB_NAMES, pr.wb);
            case S_SCENE: return Prefs.label(Prefs.SCENE, Prefs.SCENE_NAMES, pr.scene);
            case S_EV: return evText(pr.ev);
            case S_BAND: return Prefs.label(Prefs.BAND, Prefs.BAND_NAMES, pr.band);
            case S_GRID: return pr.grid ? "Вкл" : "Выкл";
            case S_SOUND: return pr.shutter ? "Вкл" : "Выкл";
            case S_COLOR: return ThemeColors.SEED_NAMES[pr.seed];
            case S_FONT: return Prefs.FONT_NAMES[pr.font];
            default: return null;
        }
    }

    /** ←/→ (delta ±1) или OK (delta = 0 → как +1) на пункте меню. */
    private void adjustSheet(int delta, boolean ok) {
        CameraView.Sheet s = sheet;
        if (s == null) return;
        int id = s.ids[s.sel];
        int dd = delta == 0 ? 1 : delta;
        boolean camChange = false;
        switch (id) {
            case S_CAM: switchCamera(); break;
            case S_PIC: pr.picSize = wrap(pr.picSize + dd, Prefs.PIC.length); camChange = true; break;
            case S_JPEG: pr.jpegQ = wrap(pr.jpegQ + dd, Prefs.JPEG_Q.length); camChange = true; break;
            case S_FLASH:
                if (caps != null && !caps.hasFlash()) return;
                pr.flash = wrap(pr.flash + dd, Prefs.FLASH.length);
                camChange = true;
                break;
            case S_TIMER: pr.timer = wrap(pr.timer + dd, Prefs.TIMERS.length); break;
            case S_BURST: {
                // Выкл → 3 → 5 → 10 → Выкл
                int pos = pr.burstOn ? pr.burst + 1 : 0;
                pos = wrap(pos + dd, Prefs.BURSTS.length + 1);
                pr.burstOn = pos > 0;
                if (pos > 0) pr.burst = pos - 1;
                break;
            }
            case S_VID: pr.vidQ = wrap(pr.vidQ + dd, Prefs.VID.length); camChange = true; break;
            case S_AUDIO: pr.audio = !pr.audio; break;
            case S_EFFECT: pr.effect = cycle(Prefs.EFFECT, caps == null ? null : caps.effects, pr.effect, dd); camChange = true; break;
            case S_WB: pr.wb = cycle(Prefs.WB, caps == null ? null : caps.wbs, pr.wb, dd); camChange = true; break;
            case S_SCENE: pr.scene = cycle(Prefs.SCENE, caps == null ? null : caps.scenes, pr.scene, dd); camChange = true; break;
            case S_EV: {
                int lo = caps != null ? Math.max(-3, caps.minEv) : -3, hi = caps != null ? Math.min(3, caps.maxEv) : 3;
                int v = pr.ev + dd;
                pr.ev = v > hi ? lo : v < lo ? hi : v;
                camChange = true;
                break;
            }
            case S_BAND: pr.band = cycle(Prefs.BAND, caps == null ? null : caps.bands, pr.band, dd); camChange = true; break;
            case S_GRID: pr.grid = !pr.grid; break;
            case S_SOUND: pr.shutter = !pr.shutter; camChange = true; break;
            case S_COLOR:
                pr.seed = wrap(pr.seed + dd, ThemeColors.SEEDS.length);
                t = ThemeColors.from(ThemeColors.SEEDS[pr.seed], true);
                break;
            case S_FONT: pr.font = wrap(pr.font + dd, Prefs.FONT.length); view.updateFont(); break;
            case S_HELP:
                if (ok) { sheet = null; help = true; view.invalidate(); }
                return;
            case S_EXIT:
                if (ok) finish();
                return;
        }
        if (camChange) cam.apply(settings());
        pr.save();
        refreshSheet();
    }

    private static int wrap(int v, int n) {
        return ((v % n) + n) % n;
    }

    // ---------------- клавиши ----------------

    private static boolean isNav(int code) {
        return code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    private static boolean isOk(int code) {
        return code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE) return super.onKeyDown(code, e);
        if (e.getRepeatCount() > 0) {
            if (isNav(code)) nav(code, true);
            return true;
        }
        if (countdown > 0) { // любая кнопка отменяет таймер
            cancelCountdown();
            show("Таймер отменён");
            downCode = -1;
            return true;
        }
        downCode = code;
        longFired = false;
        if (isOk(code)) e.startTracking();
        if (isNav(code)) nav(code, false);
        return true;
    }

    @Override
    public boolean onKeyLongPress(int code, KeyEvent e) {
        if (isOk(code) && sheet == null && !help && !reviewing && !recording) {
            longFired = true;
            toggleLock();
            return true;
        }
        return super.onKeyLongPress(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE) return super.onKeyUp(code, e);
        if (code != downCode) return true;
        downCode = -1;
        if (isNav(code) || (isOk(code) && longFired)) return true;
        action(code);
        return true;
    }

    private void nav(int code, boolean repeat) {
        if (help) return;
        if (sheet != null) {
            int n = sheet.ids.length;
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP: sheet.sel = repeat ? Math.max(0, sheet.sel - 1) : wrap(sheet.sel - 1, n); break;
                case KeyEvent.KEYCODE_DPAD_DOWN: sheet.sel = repeat ? Math.min(n - 1, sheet.sel + 1) : wrap(sheet.sel + 1, n); break;
                case KeyEvent.KEYCODE_DPAD_LEFT: adjustSheet(-1, false); break;
                case KeyEvent.KEYCODE_DPAD_RIGHT: adjustSheet(1, false); break;
            }
            view.invalidate();
            return;
        }
        if (reviewing) return;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: zoomBy(1); break;
            case KeyEvent.KEYCODE_DPAD_DOWN: zoomBy(-1); break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (!repeat) switchMode();
                break;
        }
    }

    private void action(int code) {
        boolean back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_SOFT_RIGHT;
        boolean menu = code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SOFT_LEFT;
        boolean fire = isOk(code) || code == KeyEvent.KEYCODE_CALL || code == KeyEvent.KEYCODE_CAMERA;
        if (help) {
            if (back || menu || fire) { help = false; view.invalidate(); }
            return;
        }
        if (sheet != null) {
            if (back || menu) { sheet = null; view.invalidate(); }
            else if (fire) adjustSheet(0, true);
            return;
        }
        if (reviewing) {
            if (busy) return;
            if (fire) accept();
            else if (back) retake();
            return;
        }
        if (fire) { shutter(); return; }
        if (back) {
            if (recording) stopRecord();
            else if (!busy) finish();
            return;
        }
        if (menu) {
            if (recording || busy) { show("Сначала остановите запись"); return; }
            openSheet();
            return;
        }
        if (busy && !recording) return;
        switch (code) {
            case KeyEvent.KEYCODE_1: cycleFlash(); break;
            case KeyEvent.KEYCODE_2: if (!recording) cycleTimer(); break;
            case KeyEvent.KEYCODE_3: switchCamera(); break;
            case KeyEvent.KEYCODE_4: quick(S_EFFECT); break;
            case KeyEvent.KEYCODE_5: focusNow(); break;
            case KeyEvent.KEYCODE_6: quick(S_WB); break;
            case KeyEvent.KEYCODE_7: changeEv(-1); break;
            case KeyEvent.KEYCODE_8: quick(S_SCENE); break;
            case KeyEvent.KEYCODE_9: changeEv(1); break;
            case KeyEvent.KEYCODE_0: if (!recording && intentMode == I_NORMAL) openLast(); break;
            case KeyEvent.KEYCODE_STAR: if (!recording) toggleBurst(); break;
            case KeyEvent.KEYCODE_POUND:
                pr.grid = !pr.grid;
                view.invalidate();
                break;
        }
    }
}
