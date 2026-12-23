package io.github.coalescentdivide.levelmeter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.View;

import java.util.function.Consumer;

/** A level bar, the last 30 seconds, and a plain answer to "can it hear this?". */
class MeterView extends View {
    static final int BACKGROUND = 0xFF101418;
    private static final int TRACK = 0xFF232A31, GREEN = 0xFF3DDC97, YELLOW = 0xFFFFC857, RED = 0xFFFF6B6B,
            TEXT = 0xFFF2F5F7, DIM = 0xFF9AA5B1;
    private static final float FALL_DB_PER_SECOND = 40;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private final Consumer<Boolean> onListeningChanged;
    private final Listener listener;
    private float shown = Listener.FLOOR_DB;
    private Boolean listening;
    private long lastFrame;

    MeterView(Context context, Listener listener, Consumer<Boolean> onListeningChanged) {
        super(context);
        this.listener = listener;
        this.onListeningChanged = onListeningChanged;
        dp = getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onDraw(Canvas c) {
        Listener.State state = listener.state;
        boolean on = state != Listener.State.OFF && state != Listener.State.ERROR;
        if (listening == null || listening != on) {
            listening = on;
            post(() -> onListeningChanged.accept(on));
        }

        long now = SystemClock.elapsedRealtime();
        float fall = FALL_DB_PER_SECOND * Math.min(100, now - lastFrame) / 1000f;
        lastFrame = now;
        shown = Math.max(listener.levelDb, shown - fall);

        float pad = 24 * dp, w = getWidth() - 2 * pad, y = 32 * dp;
        String title, detail;
        int color = DIM;
        switch (state) {
            case HEARING:
                title = "I can hear it";
                detail = "The phone's own audio is coming through.";
                color = GREEN;
                break;
            case SILENT:
                title = "Playing, but silent to me";
                detail = "Something is playing, but this phone is only giving me silence, even this way.";
                color = RED;
                break;
            case VOLUME_ZERO:
                title = "Media volume is at 0";
                detail = "Turn the volume up and check again.";
                color = YELLOW;
                break;
            case WAITING:
                title = "Listening";
                detail = "No sound yet. Play something in your music app, then come back here. Keep the volume up.";
                color = TEXT;
                break;
            case ERROR:
                title = "Something went wrong";
                detail = listener.error;
                color = RED;
                break;
            default:
                title = "Not listening";
                detail = "Tap Start listening and allow the audio permission. "
                        + "Android calls it recording, but the mic isn't used and nothing is saved or sent.";
        }
        y += paragraph(c, title, 28, color, pad, y, w) + 8 * dp;
        y += paragraph(c, detail, 16, DIM, pad, y, w) + 32 * dp;

        bar(c, shown, pad, y, w, 56 * dp);
        y += 68 * dp;
        String reading = shown <= Listener.FLOOR_DB ? "Silence" : Math.round(shown) + " dB";
        if (state == Listener.State.HEARING) reading += ", " + listener.updatesPerSecond + " updates a second";
        y += paragraph(c, reading, 16, TEXT, pad, y, w) + 32 * dp;

        y += paragraph(c, "Last 30 seconds", 14, DIM, pad, y, w) + 8 * dp;
        float h = Math.min(140 * dp, getHeight() - y - 16 * dp);
        if (h > 24 * dp) history(c, pad, y, w, h);

        postInvalidateOnAnimation();
    }

    private void bar(Canvas c, float level, float x, float y, float w, float h) {
        paint.setColor(TRACK);
        c.drawRect(x, y, x + w, y + h, paint);
        paint.setColor(level > -3 ? RED : level > -12 ? YELLOW : GREEN);
        c.drawRect(x, y, x + w * fraction(level), y + h, paint);
    }

    private void history(Canvas c, float x, float y, float w, float h) {
        paint.setColor(TRACK);
        c.drawRect(x, y, x + w, y + h, paint);
        paint.setColor(GREEN);
        int end = listener.historyPos, count = Math.min(end, Listener.HISTORY);
        float step = w / Listener.HISTORY;
        for (int i = 1; i <= count; i++) {
            float top = h * fraction(listener.history[(end - i) % Listener.HISTORY]);
            float right = x + w - (i - 1) * step;
            c.drawRect(right - step, y + h - top, right, y + h, paint);
        }
    }

    private static float fraction(float db) {
        return Math.max(0, Math.min(1, 1 - db / Listener.FLOOR_DB));
    }

    private float paragraph(Canvas c, String s, float size, int color, float x, float y, float w) {
        text.setTextSize(size * getResources().getDisplayMetrics().scaledDensity);
        text.setColor(color);
        StaticLayout layout = StaticLayout.Builder.obtain(s, 0, s.length(), text, Math.max(1, (int) w))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).build();
        c.save();
        c.translate(x, y);
        layout.draw(c);
        c.restore();
        return layout.getHeight();
    }
}
