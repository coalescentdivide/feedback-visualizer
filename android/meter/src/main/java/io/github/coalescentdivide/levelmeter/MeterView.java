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

/** Two level bars, the last 30 seconds, and a plain answer to "can it hear this?". */
class MeterView extends View {
    static final int BACKGROUND = 0xFF101418;
    private static final int TRACK = 0xFF232A31, GREEN = 0xFF3DDC97, YELLOW = 0xFFFFC857, RED = 0xFFFF6B6B,
            TEXT = 0xFFF2F5F7, DIM = 0xFF9AA5B1;
    private static final float FALL_DB_PER_SECOND = 40;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private final Consumer<Boolean> onListeningChanged;
    private final float[] shown = {CaptureService.FLOOR_DB, CaptureService.FLOOR_DB};
    private Boolean listening;
    private long lastFrame;

    MeterView(Context context, Consumer<Boolean> onListeningChanged) {
        super(context);
        this.onListeningChanged = onListeningChanged;
        dp = getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onDraw(Canvas c) {
        CaptureService.State state = CaptureService.state;
        boolean on = MainActivity.isOn();
        if (listening == null || listening != on) {
            listening = on;
            post(() -> onListeningChanged.accept(on));
        }

        long now = SystemClock.elapsedRealtime();
        float fall = FALL_DB_PER_SECOND * Math.min(100, now - lastFrame) / 1000f;
        lastFrame = now;
        shown[0] = Math.max(CaptureService.leftDb, shown[0] - fall);
        shown[1] = Math.max(CaptureService.rightDb, shown[1] - fall);

        float pad = 24 * dp, w = getWidth() - 2 * pad, y = 32 * dp;
        String title, detail;
        int color = DIM;
        switch (state) {
            case HEARING:
                title = "I can hear it";
                detail = "The phone's own audio is coming through.";
                color = GREEN;
                break;
            case BLOCKED:
                title = "Playing, but silent to me";
                detail = "Something is playing, but Android is only giving this app silence. "
                        + "The music app is probably blocking it.";
                color = RED;
                break;
            case VOLUME_ZERO:
                title = "Media volume is at 0";
                detail = "Turn the volume up and check again.";
                color = YELLOW;
                break;
            case WAITING:
                title = "Listening";
                detail = "No sound yet. Play something in your music app, then come back here.";
                color = TEXT;
                break;
            case ERROR:
                title = "Something went wrong";
                detail = CaptureService.error;
                color = RED;
                break;
            default:
                title = "Not listening";
                detail = "Tap Start listening and say yes to both prompts. "
                        + "Nothing is recorded or sent anywhere.";
        }
        y += paragraph(c, title, 28, color, pad, y, w) + 8 * dp;
        y += paragraph(c, detail, 16, DIM, pad, y, w) + 32 * dp;

        for (float level : shown) {
            bar(c, level, pad, y, w, 36 * dp);
            y += 48 * dp;
        }
        float loudest = Math.max(shown[0], shown[1]);
        y += paragraph(c, loudest <= CaptureService.FLOOR_DB ? "Silence" : Math.round(loudest) + " dB",
                16, TEXT, pad, y, w) + 32 * dp;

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
        int end = CaptureService.historyPos, count = Math.min(end, CaptureService.HISTORY);
        float step = w / CaptureService.HISTORY;
        for (int i = 1; i <= count; i++) {
            float top = h * fraction(CaptureService.history[(end - i) % CaptureService.HISTORY]);
            float right = x + w - (i - 1) * step;
            c.drawRect(right - step, y + h - top, right, y + h, paint);
        }
    }

    private static float fraction(float db) {
        return Math.max(0, Math.min(1, 1 - db / CaptureService.FLOOR_DB));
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
