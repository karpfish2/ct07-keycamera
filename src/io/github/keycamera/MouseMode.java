package io.github.keycamera;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;

/**
 * «Режим мыши» прошивки CT07 (MouseObserverController в system_server).
 * Убираем свой пакет из Settings.Global "mouse_support_list", чтобы вместо курсора работали кнопки.
 */
final class MouseMode {
    static final String KEY = "mouse_support_list";
    static final Uri URI = Settings.Global.getUriFor(KEY);

    private MouseMode() {}

    static boolean removeSelf(Context ctx) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            String self = ctx.getPackageName();
            String v = Settings.Global.getString(cr, KEY);
            if (v == null) return false;
            StringBuilder sb = new StringBuilder();
            boolean found = false;
            for (String p : v.split(",")) {
                if (p.trim().equals(self)) { found = true; continue; }
                if (!p.isEmpty()) sb.append(p).append(',');
            }
            if (found) Settings.Global.putString(cr, KEY, sb.toString());
            return found;
        } catch (Exception e) {
            return false;
        }
    }

    public static final class UpdateReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            removeSelf(c);
        }
    }
}
