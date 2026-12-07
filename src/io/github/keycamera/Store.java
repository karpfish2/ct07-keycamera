package io.github.keycamera;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Файлы снимков и видео в DCIM/Camera, медиатека, миниатюры. Всё, кроме newFile, — не в главном потоке. */
final class Store {
    static final String TAG = "KeyCamera";
    private static final SimpleDateFormat FMT = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);

    interface Scanned {
        void done(Uri uri);
    }

    /** Последний снимок или видео камеры. */
    static final class Last {
        Uri uri;
        String mime;
        Bitmap thumb;
    }

    private Store() {}

    static File dir() {
        File d = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera");
        d.mkdirs();
        return d;
    }

    /** IMG_20261207_153000.jpg, при совпадении — IMG_20261207_153000_1.jpg и т. д. (серия в одну секунду). */
    static synchronized File newFile(String prefix, String ext) {
        File d = dir();
        String base = prefix + "_" + FMT.format(new Date());
        File f = new File(d, base + ext);
        for (int i = 1; f.exists(); i++) f = new File(d, base + "_" + i + ext);
        return f;
    }

    /** Свободно на томе с DCIM. Для подкаталога MTK не подделывает statvfs (подделка — только для корня тома). */
    static long free() {
        try {
            return dir().getUsableSpace();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    static File writeJpeg(byte[] jpg) {
        File f = newFile("IMG", ".jpg");
        try {
            FileOutputStream o = new FileOutputStream(f);
            o.write(jpg);
            o.getFD().sync();
            o.close();
            return f;
        } catch (Exception e) {
            Log.e(TAG, "save: " + e);
            f.delete();
            return null;
        }
    }

    static void scan(Context c, File f, String mime, final Scanned cb) {
        MediaScannerConnection.scanFile(c.getApplicationContext(), new String[]{f.getAbsolutePath()}, new String[]{mime},
                new MediaScannerConnection.OnScanCompletedListener() {
                    @Override
                    public void onScanCompleted(String path, Uri uri) {
                        if (cb != null) cb.done(uri);
                    }
                });
    }

    /** Квадратная миниатюра из JPEG без декодирования полного кадра. */
    static Bitmap thumb(byte[] jpg, int size) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpg, 0, jpg.length, o);
        int s = 1;
        while (Math.min(o.outWidth, o.outHeight) / (s * 2) >= size) s *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = s;
        Bitmap b = BitmapFactory.decodeByteArray(jpg, 0, jpg.length, o);
        return square(b, size);
    }

    static Bitmap square(Bitmap b, int size) {
        if (b == null) return null;
        int side = Math.min(b.getWidth(), b.getHeight());
        Bitmap c = Bitmap.createBitmap(b, (b.getWidth() - side) / 2, (b.getHeight() - side) / 2, side, side);
        Bitmap r = Bitmap.createScaledBitmap(c, size, size, true);
        if (c != b && c != r) c.recycle();
        if (b != r) b.recycle();
        return r;
    }

    /** Самый новый снимок/видео из DCIM/Camera по медиатеке. */
    static Last findLast(Context c, int size) {
        ContentResolver cr = c.getContentResolver();
        long[] img = newest(cr, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
        long[] vid = newest(cr, MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
        if (img == null && vid == null) return null;
        Last l = new Last();
        Bitmap b;
        if (vid == null || (img != null && img[1] >= vid[1])) {
            l.uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, img[0]);
            l.mime = "image/jpeg";
            b = MediaStore.Images.Thumbnails.getThumbnail(cr, img[0], MediaStore.Images.Thumbnails.MICRO_KIND, null);
        } else {
            l.uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, vid[0]);
            l.mime = "video/mp4";
            b = MediaStore.Video.Thumbnails.getThumbnail(cr, vid[0], MediaStore.Video.Thumbnails.MICRO_KIND, null);
        }
        l.thumb = square(b, size);
        return l;
    }

    /** Миниатюра только что снятого видео (uri из сканера). */
    static Bitmap videoThumb(Context c, Uri uri, int size) {
        try {
            long id = ContentUris.parseId(uri);
            return square(MediaStore.Video.Thumbnails.getThumbnail(c.getContentResolver(), id,
                    MediaStore.Video.Thumbnails.MICRO_KIND, null), size);
        } catch (Exception e) {
            return null;
        }
    }

    /** {_id, date_added} самой новой записи в DCIM/Camera. */
    private static long[] newest(ContentResolver cr, Uri table) {
        Cursor q = null;
        try {
            q = cr.query(table, new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED},
                    MediaStore.MediaColumns.DATA + " LIKE ?", new String[]{"%/DCIM/Camera/%"},
                    MediaStore.MediaColumns.DATE_ADDED + " DESC, " + MediaStore.MediaColumns._ID + " DESC LIMIT 1");
            if (q != null && q.moveToFirst()) return new long[]{q.getLong(0), q.getLong(1)};
        } catch (Exception e) {
            Log.e(TAG, "query: " + e);
        } finally {
            if (q != null) q.close();
        }
        return null;
    }
}
