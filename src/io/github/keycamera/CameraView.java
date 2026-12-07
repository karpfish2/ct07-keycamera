package io.github.keycamera;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.View;

/**
 * Оверлей поверх SurfaceView превью: всё, кроме самого кадра, рисует этот View.
 * Состояние читает прямо из CameraActivity (один пакет, один поток).
 */
final class CameraView extends View {

    static final class Sheet {
        String title;
        int[] ids;
        String[] name, value;
        int sel, top;
    }

    private static final String[] WB_SHORT = {"Авто", "День", "Облачно", "Тень", "Сумерки", "Лампа", "Люмин.", "Тёпл. люм."};
    private static final String[][] HELP = {
            {"OK", "снять / запись / стоп"},
            {"Зелёная", "то же, что OK"},
            {"↑ ↓", "зум"},
            {"← →", "фото ⇄ видео"},
            {"1", "вспышка (в видео — подсветка)"},
            {"2", "таймер: 3 с / 10 с"},
            {"3", "задняя ⇄ фронтальная"},
            {"4", "эффект"},
            {"5", "навести фокус"},
            {"6", "баланс белого"},
            {"7 / 9", "экспозиция − / +"},
            {"8", "сюжет"},
            {"*", "серия снимков"},
            {"#", "сетка"},
            {"0", "последний снимок"},
            {"Долгое OK", "заблокировать фокус и экспозицию"},
            {"Левая", "меню"},
            {"Правая", "назад / стоп"},
    };

    private final CameraActivity a;
    private final float d;
    private float sp;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmp = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint clear = new Paint();
    private final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
    private final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final Path path = new Path();
    private final RectF r = new RectF();
    private final RectF r2 = new RectF();

    CameraView(CameraActivity a) {
        super(a);
        this.a = a;
        d = getResources().getDisplayMetrics().density;
        stroke.setStyle(Paint.Style.STROKE);
        setFocusable(false);
        setWillNotDraw(false);
        updateFont();
    }

    void updateFont() {
        sp = getResources().getDisplayMetrics().scaledDensity * Prefs.FONT[a.pr.font];
        invalidate();
    }

    int thumbPx() {
        return Math.round(40 * d);
    }

    private float softH() {
        return Math.max(28 * d, 15 * sp * 1.9f);
    }

    private float topH() {
        return Math.max(24 * d, 13 * sp * 1.9f);
    }

    /** Где на экране кадр превью: целиком, по центру, с сохранением пропорций. */
    RectF previewRect(int w, int h) {
        Cam.Caps k = a.caps;
        float pw = 3, ph = 4;
        if (k != null && k.prevW > 0) {
            boolean swap = k.orientation % 180 != 0;
            pw = swap ? k.prevH : k.prevW;
            ph = swap ? k.prevW : k.prevH;
        }
        float s = Math.min(w / pw, h / ph);
        float sw = pw * s, sh = ph * s;
        return new RectF(Math.round((w - sw) / 2), Math.round((h - sh) / 2), Math.round((w + sw) / 2), Math.round((h + sh) / 2));
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        long now = SystemClock.uptimeMillis();
        ThemeColors t = a.t;
        RectF pv = previewRect(w, h);
        fill.setStyle(Paint.Style.FILL);
        text.setShadowLayer(0, 0, 0, 0);

        if (a.error != null || a.caps == null) {
            c.drawColor(0xFF000000);
            String msg = a.error != null ? a.error : "Камера запускается…";
            text.setTypeface(medium);
            text.setTextSize(16 * sp);
            text.setColor(0xFFFFFFFF);
            c.drawText(msg, (w - text.measureText(msg)) / 2, h / 2f - 10 * d, text);
            if (a.error != null) {
                text.setTypeface(regular);
                text.setTextSize(14 * sp);
                text.setColor(0xB3FFFFFF);
                String s = "OK — попробовать ещё раз";
                c.drawText(s, (w - text.measureText(s)) / 2, h / 2f + 14 * sp, text);
            }
            softBar(c, w, h, "", a.error != null ? "Повторить" : "", "Назад");
            return;
        }

        // всё вокруг кадра — чёрное; в кадре просвечивает SurfaceView
        fill.setColor(0xFF000000);
        if (a.reviewing && a.reviewBmp != null) {
            c.drawColor(0xFF000000);
            Bitmap b = a.reviewBmp;
            float s = Math.min(w / (float) b.getWidth(), h / (float) b.getHeight());
            r.set((w - b.getWidth() * s) / 2, (h - b.getHeight() * s) / 2, (w + b.getWidth() * s) / 2, (h + b.getHeight() * s) / 2);
            c.drawBitmap(b, null, r, bmp);
        } else {
            path.reset();
            path.setFillType(Path.FillType.EVEN_ODD);
            path.addRect(0, 0, w, h, Path.Direction.CW);
            path.addRect(pv, Path.Direction.CW);
            c.drawPath(path, fill);
            // Android 7 в программной отрисовке сам дырку под SurfaceView не пробивает: чистим кадр явно,
            // иначе чёрный фон окна закрывает превью
            if (clear.getXfermode() == null) clear.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            c.drawRect(pv, clear);
        }

        boolean overlay = a.sheet != null || a.help;
        if (a.pr.grid && !a.reviewing) {
            stroke.setStrokeWidth(Math.max(1, d));
            stroke.setColor(0x66FFFFFF);
            for (int i = 1; i < 3; i++) {
                float x = pv.left + pv.width() * i / 3, y = pv.top + pv.height() * i / 3;
                c.drawLine(x, pv.top, x, pv.bottom, stroke);
                c.drawLine(pv.left, y, pv.right, y, stroke);
            }
        }
        if (a.focus != CameraActivity.F_NONE && !a.reviewing) drawFocus(c, pv);
        if (now < a.flashUntil) c.drawColor(0xCCFFFFFF);

        drawTop(c, w, t);
        if (a.countdown > 0) {
            text.setTypeface(medium);
            text.setTextSize(72 * sp);
            text.setShadowLayer(4 * d, 0, 0, 0xCC000000);
            text.setColor(0xFFFFFFFF);
            String s = String.valueOf(a.countdown);
            c.drawText(s, (w - text.measureText(s)) / 2, pv.centerY() - (text.ascent() + text.descent()) / 2, text);
            text.setShadowLayer(0, 0, 0, 0);
        }
        if (now < a.zoomUntil && a.caps.maxZoom > 0 && !overlay) drawZoom(c, w, h, t);
        if (a.busy && a.shotsTotal > 1 && a.pr.mode == Prefs.MODE_PHOTO) {
            pill(c, Math.min(a.shotsDone + 1, a.shotsTotal) + " / " + a.shotsTotal, w / 2f, topH() + 18 * d, 0xCC000000, 0xFFFFFFFF);
        }
        if (a.recording) {
            long s = (now - a.recStart) / 1000;
            boolean blink = ((now - a.recStart) / 500) % 2 == 0;
            String time = (blink ? "● " : "   ") + s / 60 + ":" + (s % 60 < 10 ? "0" : "") + s % 60;
            pill(c, time, w / 2f, topH() + 18 * d, 0xE6B3261E, 0xFFFFFFFF);
        }
        if (a.reviewing) {
            String q;
            if (a.intentMode == CameraActivity.I_VIDEO) {
                long s = a.reviewMs / 1000;
                q = "Видео " + s / 60 + ":" + (s % 60 < 10 ? "0" : "") + s % 60 + " — отправить?";
            } else q = "Отправить снимок?";
            pill(c, q, w / 2f, topH() + 18 * d, 0xE6000000, 0xFFFFFFFF);
        }

        float softTop = h - softH();
        if (!a.reviewing && !overlay) drawBottom(c, w, softTop, t);

        if (a.snack != null && now < a.snackUntil && !overlay) {
            float y = softTop - (a.intentMode == CameraActivity.I_NORMAL && !a.recording ? thumbPx() + 22 * d : 22 * d);
            pill(c, a.snack, w / 2f, y, 0xE6000000, 0xFFFFFFFF);
        }

        String left = "Меню", center, right = "Назад";
        if (a.help) { left = ""; center = "OK"; }
        else if (a.sheet != null) {
            left = "";
            center = a.sheet.value[a.sheet.sel] == null ? "Открыть" : "Изменить";
        } else if (a.reviewing) { left = ""; center = a.busy ? "…" : "Готово"; right = "Переснять"; }
        else if (a.recording) { left = ""; center = "Стоп"; right = "Стоп"; }
        else if (a.countdown > 0) { left = ""; center = "Отмена"; right = "Отмена"; }
        else if (a.busy) { center = "…"; }
        else center = a.pr.mode == Prefs.MODE_VIDEO ? "Запись" : "Снять";
        softBar(c, w, h, left, center, right);

        if (a.sheet != null) drawSheet(c, w, softTop, t);
        if (a.help) drawHelp(c, w, softTop, t);
    }

    // ---------------- верхняя строка ----------------

    private void drawTop(Canvas c, int w, ThemeColors t) {
        float th = topH();
        fill.setColor(0x80000000);
        c.drawRect(0, 0, w, th, fill);
        float x = 6 * d, cy = th / 2;
        float icon = 13 * sp * 1.05f;
        text.setTypeface(medium);
        text.setTextSize(13 * sp);
        text.setColor(0xFFFFFFFF);
        float base = cy - (text.ascent() + text.descent()) / 2;
        Cam.Caps k = a.caps;
        boolean photo = a.pr.mode == Prefs.MODE_PHOTO;

        // справа — зум
        float rightEdge = w - 6 * d;
        if (a.zoom > 0) {
            String z = "×" + fmtRatio(k.zoomRatio(a.zoom));
            float zw = text.measureText(z);
            text.setColor(t.primary);
            c.drawText(z, rightEdge - zw, base, text);
            text.setColor(0xFFFFFFFF);
            rightEdge -= zw + 8 * d;
        }

        if (k.hasFlash() && (photo || a.torch)) {
            String mode = photo ? Prefs.FLASH[a.pr.flash] : "on";
            boolean on = !"off".equals(mode);
            bolt(c, x, cy - icon / 2, icon, on ? (a.torch || "on".equals(mode) ? t.primary : 0xFFFFFFFF) : 0x99FFFFFF);
            if ("off".equals(mode)) {
                stroke.setColor(0xFFFFFFFF);
                stroke.setStrokeWidth(1.5f * d);
                c.drawLine(x, cy - icon / 2, x + icon * 0.9f, cy + icon / 2, stroke);
            }
            x += icon * 0.9f;
            if ("auto".equals(mode)) {
                text.setTextSize(10 * sp);
                c.drawText("A", x, cy + icon / 2 - 1 * d, text);
                x += text.measureText("A");
                text.setTextSize(13 * sp);
            }
            x += 7 * d;
        }
        if (a.pr.timer > 0) {
            stroke.setColor(0xFFFFFFFF);
            stroke.setStrokeWidth(1.5f * d);
            float rr = icon * 0.42f;
            c.drawCircle(x + rr, cy, rr, stroke);
            c.drawLine(x + rr, cy, x + rr, cy - rr * 0.6f, stroke);
            c.drawLine(x + rr, cy, x + rr * 1.5f, cy, stroke);
            x += rr * 2 + 3 * d;
            x = chip(c, Prefs.TIMERS[a.pr.timer] + "с", x, base, rightEdge);
        }
        if (photo && a.pr.burstOn && a.intentMode == CameraActivity.I_NORMAL) x = chip(c, "×" + Prefs.BURSTS[a.pr.burst], x, base, rightEdge);
        if (a.pr.ev != 0) x = chip(c, "EV" + CameraActivity.evText(a.pr.ev), x, base, rightEdge);
        if (a.locked) x = chip(c, "AE/AF", x, base, rightEdge);
        if (!"none".equals(a.pr.effect)) x = chip(c, Prefs.label(Prefs.EFFECT, Prefs.EFFECT_NAMES, a.pr.effect), x, base, rightEdge);
        if (!"auto".equals(a.pr.wb)) x = chip(c, Prefs.label(Prefs.WB, WB_SHORT, a.pr.wb), x, base, rightEdge);
        if (!"auto".equals(a.pr.scene)) x = chip(c, Prefs.label(Prefs.SCENE, Prefs.SCENE_NAMES, a.pr.scene), x, base, rightEdge);
        if (!photo && !a.pr.audio) chip(c, "Без звука", x, base, rightEdge);
    }

    private float chip(Canvas c, String s, float x, float base, float maxX) {
        if (x >= maxX) return x;
        String e = ellipsize(s, text, maxX - x);
        c.drawText(e, x, base, text);
        return x + text.measureText(e) + 8 * d;
    }

    private static String fmtRatio(float v) {
        int tenths = Math.round(v * 10);
        return tenths % 10 == 0 ? String.valueOf(tenths / 10) : (tenths / 10) + "," + (tenths % 10);
    }

    /** Молния вспышки в квадрате size. */
    private void bolt(Canvas c, float x, float y, float size, int color) {
        path.reset();
        path.setFillType(Path.FillType.WINDING);
        float s = size;
        path.moveTo(x + 0.58f * s, y);
        path.lineTo(x + 0.10f * s, y + 0.58f * s);
        path.lineTo(x + 0.44f * s, y + 0.58f * s);
        path.lineTo(x + 0.34f * s, y + s);
        path.lineTo(x + 0.86f * s, y + 0.40f * s);
        path.lineTo(x + 0.52f * s, y + 0.40f * s);
        path.lineTo(x + 0.66f * s, y);
        path.close();
        fill.setColor(color);
        c.drawPath(path, fill);
    }

    // ---------------- фокус, зум ----------------

    private void drawFocus(Canvas c, RectF pv) {
        float side = 56 * d, cx = pv.centerX(), cy = pv.centerY();
        float l = cx - side / 2, tp = cy - side / 2, rt = cx + side / 2, b = cy + side / 2, k = side / 4;
        int color = a.focus == CameraActivity.F_OK ? 0xFF81C784 : a.focus == CameraActivity.F_FAIL ? 0xFFE57373 : 0xFFFFFFFF;
        stroke.setColor(color);
        stroke.setStrokeWidth(2 * d);
        path.reset();
        path.moveTo(l, tp + k); path.lineTo(l, tp); path.lineTo(l + k, tp);
        path.moveTo(rt - k, tp); path.lineTo(rt, tp); path.lineTo(rt, tp + k);
        path.moveTo(rt, b - k); path.lineTo(rt, b); path.lineTo(rt - k, b);
        path.moveTo(l + k, b); path.lineTo(l, b); path.lineTo(l, b - k);
        c.drawPath(path, stroke);
    }

    private void drawZoom(Canvas c, int w, int h, ThemeColors t) {
        float x = w - 14 * d, top = topH() + 40 * d, bottom = h - softH() - thumbPx() - 24 * d;
        if (bottom - top < 40 * d) return;
        stroke.setStrokeWidth(3 * d);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setColor(0x80FFFFFF);
        c.drawLine(x, top, x, bottom, stroke);
        float y = bottom - (bottom - top) * a.zoom / (float) a.caps.maxZoom;
        stroke.setColor(t.primary);
        c.drawLine(x, bottom, x, y, stroke);
        stroke.setStrokeCap(Paint.Cap.BUTT);
        fill.setColor(t.primary);
        c.drawCircle(x, y, 5 * d, fill);
        String s = "×" + fmtRatio(a.caps.zoomRatio(a.zoom));
        text.setTypeface(medium);
        text.setTextSize(14 * sp);
        text.setShadowLayer(2 * d, 0, 0, 0xCC000000);
        text.setColor(0xFFFFFFFF);
        c.drawText(s, x - 10 * d - text.measureText(s), y - (text.ascent() + text.descent()) / 2, text);
        text.setShadowLayer(0, 0, 0, 0);
    }

    // ---------------- низ: миниатюра и режимы ----------------

    private void drawBottom(Canvas c, int w, float softTop, ThemeColors t) {
        if (a.intentMode != CameraActivity.I_NORMAL || a.recording) return;
        float tp = thumbPx();
        float y = softTop - tp - 6 * d;
        float cy = y + tp / 2;
        // миниатюра последнего снимка (кнопка 0)
        r.set(6 * d, y, 6 * d + tp, y + tp);
        if (a.last != null && a.last.thumb != null) {
            c.save();
            path.reset();
            path.setFillType(Path.FillType.WINDING);
            path.addRoundRect(r, 8 * d, 8 * d, Path.Direction.CW);
            c.clipPath(path);
            c.drawBitmap(a.last.thumb, null, r, bmp);
            c.restore();
            stroke.setColor(0xCCFFFFFF);
            stroke.setStrokeWidth(1.5f * d);
            c.drawRoundRect(r, 8 * d, 8 * d, stroke);
            if (a.last.mime != null && a.last.mime.startsWith("video/")) {
                fill.setColor(0xE6FFFFFF);
                path.reset();
                float px = r.centerX(), py = r.centerY(), s = tp * 0.18f;
                path.moveTo(px - s * 0.7f, py - s);
                path.lineTo(px + s, py);
                path.lineTo(px - s * 0.7f, py + s);
                path.close();
                c.drawPath(path, fill);
            }
        }
        // переключатель режимов Фото · Видео (← →)
        text.setTypeface(medium);
        text.setTextSize(13 * sp);
        String p = "Фото", v = "Видео";
        float pw = text.measureText(p) + 16 * d, vw = text.measureText(v) + 16 * d, ph = 13 * sp * 1.9f;
        float x0 = (w - pw - vw - 4 * d) / 2;
        r2.set(x0 - 3 * d, cy - ph / 2 - 3 * d, x0 + pw + vw + 4 * d + 3 * d, cy + ph / 2 + 3 * d);
        fill.setColor(0x99000000);
        c.drawRoundRect(r2, r2.height() / 2, r2.height() / 2, fill);
        boolean photo = a.pr.mode == Prefs.MODE_PHOTO;
        r.set(photo ? x0 : x0 + pw + 4 * d, cy - ph / 2, photo ? x0 + pw : x0 + pw + 4 * d + vw, cy + ph / 2);
        fill.setColor(t.primaryContainer);
        c.drawRoundRect(r, ph / 2, ph / 2, fill);
        float base = cy - (text.ascent() + text.descent()) / 2;
        text.setColor(photo ? t.onPrimaryContainer : 0xCCFFFFFF);
        c.drawText(p, x0 + 8 * d, base, text);
        text.setColor(!photo ? t.onPrimaryContainer : 0xCCFFFFFF);
        c.drawText(v, x0 + pw + 4 * d + 8 * d, base, text);

        // Быстрое переключение задней и фронтальной камеры одной клавишей.
        if (Cam.count() > 1) {
            String sw = "3 ⇄";
            float swW = text.measureText(sw) + 16 * d;
            r.set(w - 6 * d - swW, cy - ph / 2 - 3 * d, w - 6 * d, cy + ph / 2 + 3 * d);
            fill.setColor(0x99000000);
            c.drawRoundRect(r, r.height() / 2, r.height() / 2, fill);
            text.setColor(0xFFFFFFFF);
            c.drawText(sw, r.left + 8 * d, base, text);
        }
    }

    private void pill(Canvas c, String s, float cx, float cy, int bg, int fg) {
        text.setTypeface(medium);
        text.setTextSize(14 * sp);
        String e = ellipsize(s, text, getWidth() - 32 * d);
        float tw = text.measureText(e), ph = 14 * sp * 1.9f;
        r.set(cx - tw / 2 - 10 * d, cy - ph / 2, cx + tw / 2 + 10 * d, cy + ph / 2);
        fill.setColor(bg);
        c.drawRoundRect(r, ph / 2, ph / 2, fill);
        text.setColor(fg);
        c.drawText(e, cx - tw / 2, cy - (text.ascent() + text.descent()) / 2, text);
    }

    private void softBar(Canvas c, int w, int h, String left, String center, String right) {
        float sh = softH(), top = h - sh;
        fill.setColor(0xB3000000);
        c.drawRect(0, top, w, h, fill);
        text.setTextSize(14.5f * sp);
        float base = top + sh / 2 - (text.ascent() + text.descent()) / 2;
        text.setTypeface(regular);
        text.setColor(0xD9FFFFFF);
        if (!left.isEmpty()) c.drawText(left, 8 * d, base, text);
        if (!right.isEmpty()) c.drawText(right, w - 8 * d - text.measureText(right), base, text);
        text.setTypeface(medium);
        text.setColor(a.recording && "Стоп".equals(center) ? 0xFFFF8A80 : a.t.primary);
        c.drawText(center, (w - text.measureText(center)) / 2, base, text);
    }

    // ---------------- меню и справка ----------------

    private void drawSheet(Canvas c, int w, float bottom, ThemeColors t) {
        Sheet sheet = a.sheet;
        float rowH = Math.max(34 * d, 15 * sp * 2.2f);
        float headH = Math.max(32 * d, 16 * sp * 2.0f);
        int n = sheet.ids.length;
        int maxVis = Math.max(2, (int) ((bottom - 16 * d - headH) / rowH));
        int vis = Math.min(n, maxVis);
        if (sheet.sel < sheet.top) sheet.top = sheet.sel;
        if (sheet.sel >= sheet.top + vis) sheet.top = sheet.sel - vis + 1;
        if (sheet.top < 0) sheet.top = 0;
        float sheetH = headH + vis * rowH + 6 * d;
        float top = bottom - sheetH;
        r.set(0, top, w, bottom + 16 * d);
        fill.setColor(t.surfaceContainer);
        c.drawRoundRect(r, 20 * d, 20 * d, fill);
        text.setTypeface(medium);
        text.setTextSize(16 * sp);
        text.setColor(t.onSurface);
        c.drawText(sheet.title, 16 * d, top + headH * 0.66f, text);
        if (n > vis) {
            String pos = (sheet.sel + 1) + "/" + n;
            text.setTypeface(regular);
            text.setTextSize(12 * sp);
            text.setColor(t.onSurfaceVariant);
            c.drawText(pos, w - 16 * d - text.measureText(pos), top + headH * 0.66f, text);
        }
        float y = top + headH;
        for (int i = sheet.top; i < sheet.top + vis && i < n; i++) {
            boolean sel = i == sheet.sel;
            r.set(6 * d, y + 2 * d, w - 6 * d, y + rowH - 2 * d);
            if (sel) {
                fill.setColor(t.primaryContainer);
                c.drawRoundRect(r, 12 * d, 12 * d, fill);
            }
            text.setTextSize(15 * sp);
            float base = r.centerY() - (text.ascent() + text.descent()) / 2;
            String val = sheet.value[i];
            float valW = 0;
            if (val != null) {
                String dv = sel ? "◂ " + val + " ▸" : val;
                text.setTypeface(medium);
                text.setTextSize(14 * sp);
                text.setColor(sel ? t.primary : t.onSurfaceVariant);
                float maxV = r.width() * 0.55f;
                dv = ellipsize(dv, text, maxV);
                valW = text.measureText(dv) + 8 * d;
                c.drawText(dv, r.right - 10 * d - text.measureText(dv), base, text);
            }
            text.setTypeface(sel ? medium : regular);
            text.setTextSize(15 * sp);
            text.setColor(sel ? t.onPrimaryContainer : t.onSurface);
            c.drawText(ellipsize(sheet.name[i], text, r.width() - 20 * d - valW), r.left + 10 * d, base, text);
            y += rowH;
        }
    }

    private void drawHelp(Canvas c, int w, float bottom, ThemeColors t) {
        fill.setColor(t.surfaceContainer);
        c.drawRect(0, 0, w, bottom, fill);
        text.setTypeface(medium);
        text.setTextSize(16 * sp);
        text.setColor(t.onSurface);
        float y = 8 * d - text.ascent();
        c.drawText("Кнопки камеры", 12 * d, y, text);
        y += 10 * d;
        text.setTextSize(13 * sp);
        float rowH = 13 * sp * 1.55f;
        float keyW = 0;
        text.setTypeface(medium);
        for (String[] row : HELP) keyW = Math.max(keyW, text.measureText(row[0]));
        keyW = Math.min(keyW, w * 0.36f);
        int vis = (int) ((bottom - y - 4 * d) / rowH);
        // справка не листается кнопками: если не влезает — мельче шрифт
        float scale = vis >= HELP.length ? 1f : Math.max(0.75f, vis / (float) HELP.length);
        text.setTextSize(13 * sp * scale);
        rowH *= scale;
        for (String[] row : HELP) {
            y += rowH;
            if (y > bottom - 2 * d) break;
            text.setTypeface(medium);
            text.setColor(t.primary);
            c.drawText(ellipsize(row[0], text, keyW), 12 * d, y, text);
            text.setTypeface(regular);
            text.setColor(t.onSurface);
            c.drawText(ellipsize(row[1], text, w - 24 * d - keyW - 8 * d), 12 * d + keyW + 8 * d, y, text);
        }
    }

    private static String ellipsize(String s, TextPaint p, float maxW) {
        if (s == null) return "";
        if (p.measureText(s) <= maxW) return s;
        float ew = p.measureText("…");
        int end = s.length();
        while (end > 0 && p.measureText(s, 0, end) + ew > maxW) end--;
        return s.substring(0, end) + "…";
    }
}
