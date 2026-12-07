package io.github.keycamera;

import android.content.Context;
import android.content.SharedPreferences;

/** Настройки камеры (SharedPreferences "camera"). Значения параметров камеры хранятся строками, как в Camera.Parameters. */
final class Prefs {
    static final int MODE_PHOTO = 0, MODE_VIDEO = 1;

    static final float[] FONT = {0.88f, 1f, 1.12f, 1.25f};
    static final String[] FONT_NAMES = {"Мелкий", "Обычный", "Крупный", "Очень крупный"};

    static final int[] TIMERS = {0, 3, 10};
    static final int[] BURSTS = {3, 5, 10};

    static final int[][] PIC = {{640, 480}, {320, 240}};
    static final String[] PIC_NAMES = {"640×480", "320×240"};
    static final int[] JPEG_Q = {85, 92, 97};
    static final String[] JPEG_NAMES = {"Среднее", "Высокое", "Наилучшее"};

    static final int[][] VID = {{320, 240}, {640, 480}, {1280, 720}};
    static final String[] VID_NAMES = {"320×240", "640×480", "1280×720"};
    static final int[] VID_BITRATE = {700000, 2000000, 4000000};

    static final String[] FLASH = {"off", "auto", "on"};
    static final String[] FLASH_NAMES = {"Выкл", "Авто", "Вкл"};

    static final String[] EFFECT = {"none", "mono", "negative", "sepia", "aqua", "whiteboard", "blackboard"};
    static final String[] EFFECT_NAMES = {"Нет", "Ч/б", "Негатив", "Сепия", "Аква", "Белая доска", "Чёрная доска"};
    static final String[] WB = {"auto", "daylight", "cloudy-daylight", "shade", "twilight", "incandescent",
            "fluorescent", "warm-fluorescent"};
    static final String[] WB_NAMES = {"Авто", "Дневной свет", "Облачно", "Тень", "Сумерки", "Лампа накаливания",
            "Люминесцентный", "Тёплый люминесц."};
    static final String[] SCENE = {"auto", "portrait", "landscape", "night", "night-portrait", "sports", "party",
            "candlelight", "sunset", "beach", "snow", "fireworks", "theatre", "steadyphoto"};
    static final String[] SCENE_NAMES = {"Авто", "Портрет", "Пейзаж", "Ночь", "Ночной портрет", "Спорт", "Вечеринка",
            "Свечи", "Закат", "Пляж", "Снег", "Фейерверк", "Театр", "Без дрожания"};
    static final String[] BAND = {"50hz", "60hz", "auto", "off"};
    static final String[] BAND_NAMES = {"50 Гц", "60 Гц", "Авто", "Выкл"};

    private final SharedPreferences sp;
    int mode, flash, timer, burst, picSize, jpegQ, vidQ, ev, seed, font;
    boolean burstOn, audio, grid, shutter, front;
    String effect, wb, scene, band;

    Prefs(Context c) {
        sp = c.getSharedPreferences("camera", Context.MODE_PRIVATE);
        mode = clamp(sp.getInt("mode", MODE_PHOTO), 0, 1);
        flash = clamp(sp.getInt("flash", 1), 0, FLASH.length - 1);
        timer = clamp(sp.getInt("timer", 0), 0, TIMERS.length - 1);
        burst = clamp(sp.getInt("burst", 0), 0, BURSTS.length - 1);
        picSize = clamp(sp.getInt("pic", 0), 0, PIC.length - 1);
        jpegQ = clamp(sp.getInt("jpeg", 1), 0, JPEG_Q.length - 1);
        vidQ = clamp(sp.getInt("vid", 1), 0, VID.length - 1);
        ev = clamp(sp.getInt("ev", 0), -3, 3);
        seed = clamp(sp.getInt("seed", ThemeColors.defaultSeed(c, 0)), 0, ThemeColors.SEEDS.length - 1);
        font = clamp(sp.getInt("font", 1), 0, FONT.length - 1);
        burstOn = sp.getBoolean("burstOn", false);
        audio = sp.getBoolean("audio", true);
        grid = sp.getBoolean("grid", false);
        shutter = sp.getBoolean("shutter", true);
        front = sp.getBoolean("front", false);
        effect = sp.getString("effect", "none");
        wb = sp.getString("wb", "auto");
        scene = sp.getString("scene", "auto");
        band = sp.getString("band", "50hz");
    }

    void save() {
        sp.edit().putInt("mode", mode).putInt("flash", flash).putInt("timer", timer).putInt("burst", burst)
                .putInt("pic", picSize).putInt("jpeg", jpegQ).putInt("vid", vidQ).putInt("ev", ev)
                .putInt("seed", seed).putInt("font", font).putBoolean("burstOn", burstOn).putBoolean("audio", audio)
                .putBoolean("grid", grid).putBoolean("shutter", shutter).putBoolean("front", front)
                .putString("effect", effect).putString("wb", wb).putString("scene", scene).putString("band", band)
                .apply();
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : v > hi ? hi : v;
    }

    /** Подпись значения: keys[i] → names[i], неизвестное — как есть. */
    static String label(String[] keys, String[] names, String v) {
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(v)) return names[i];
        return v;
    }
}
