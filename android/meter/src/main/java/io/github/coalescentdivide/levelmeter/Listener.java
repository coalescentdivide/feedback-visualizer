package io.github.coalescentdivide.levelmeter;

import android.content.Context;
import android.media.AudioManager;
import android.media.audiofx.Visualizer;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;

/**
 * Measures the sound the phone is playing, using Android's Visualizer effect on the final mix.
 * Apps can opt out of playback capture, but that opt-out does not cover this effect.
 */
class Listener {
    enum State { OFF, WAITING, HEARING, SILENT, VOLUME_ZERO, ERROR }

    static final float FLOOR_DB = -60f;
    static final int HISTORY = 300; // tenths of a second

    private static final String TAG = "LevelMeter";
    private static final int GLOBAL_MIX = 0;
    private static final int SAMPLES = 512; // about 10 ms
    private static final int POLL_MS = 4;
    // The snapshots have 8 bits, so quieter levels than this come from the slower measurement.
    private static final float SNAPSHOT_MIN_DB = -36f;
    private static final int DIGITAL_SILENCE_MB = -9000;

    volatile State state = State.OFF;
    volatile String error = "";
    volatile float levelDb = FLOOR_DB;
    volatile int updatesPerSecond;
    volatile int historyPos;
    final float[] history = new float[HISTORY];

    private final AudioManager audio;
    private volatile boolean running;
    private Thread thread;

    Listener(Context context) {
        audio = context.getSystemService(AudioManager.class);
        Arrays.fill(history, FLOOR_DB);
    }

    void start() {
        if (running) return;
        running = true;
        state = State.WAITING;
        thread = new Thread(this::loop, "listener");
        thread.start();
    }

    void stop() {
        if (!running) return;
        running = false;
        try {
            thread.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        levelDb = FLOOR_DB;
        updatesPerSecond = 0;
        if (state != State.ERROR) state = State.OFF;
    }

    private static Visualizer open() {
        Visualizer v = new Visualizer(GLOBAL_MIX);
        try {
            int[] range = Visualizer.getCaptureSizeRange();
            check(v.setCaptureSize(Math.max(range[0], Math.min(range[1], SAMPLES))));
            // The real loudness, not a version stretched to full scale.
            check(v.setScalingMode(Visualizer.SCALING_MODE_AS_PLAYED));
            check(v.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS));
            check(v.setEnabled(true));
            return v;
        } catch (RuntimeException e) {
            v.release();
            throw e;
        }
    }

    private static void check(int result) {
        if (result != Visualizer.SUCCESS) throw new IllegalStateException("Visualizer error " + result);
    }

    private void loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        Visualizer v = null;
        try {
            v = open();
            byte[] wave = new byte[v.getCaptureSize()], last = new byte[wave.length];
            Visualizer.MeasurementPeakRms measured = new Visualizer.MeasurementPeakRms();
            long now = SystemClock.elapsedRealtime();
            long lastSound = 0, silentSince = 0, nextCheck = now, nextSlot = now + 100, nextSecond = now + 1000;
            long nextReopen = 0;
            float slotPeak = FLOOR_DB, logPeak = FLOOR_DB;
            int updates = 0;
            while (running) {
                check(v.getWaveForm(wave));
                check(v.getMeasurementPeakRms(measured));
                if (!Arrays.equals(wave, last)) {
                    updates++;
                    System.arraycopy(wave, 0, last, 0, wave.length);
                }
                int max = 0;
                for (byte b : wave) max = Math.max(max, Math.abs((b & 0xFF) - 128));
                float level = max == 0 ? FLOOR_DB : (float) (20 * Math.log10(max / 128.0));
                if (level < SNAPSHOT_MIN_DB) level = Math.min(SNAPSHOT_MIN_DB, measured.mPeak / 100f);
                level = Math.max(FLOOR_DB, level);
                levelDb = level;
                slotPeak = Math.max(slotPeak, level);
                logPeak = Math.max(logPeak, level);

                now = SystemClock.elapsedRealtime();
                if (max > 1 || measured.mPeak > DIGITAL_SILENCE_MB) lastSound = now;
                if (now >= nextSlot) {
                    history[historyPos % HISTORY] = slotPeak;
                    historyPos++;
                    slotPeak = FLOOR_DB;
                    nextSlot = Math.max(nextSlot + 100, now);
                }
                if (now >= nextCheck) {
                    nextCheck = now + 250;
                    boolean heard = lastSound != 0 && now - lastSound < 1000;
                    if (heard || !audio.isMusicActive()) silentSince = 0;
                    else if (silentSince == 0) {
                        silentSince = now;
                        nextReopen = now + 1500;
                    }
                    if (heard) state = State.HEARING;
                    else if (silentSince == 0 || now - silentSince < 4000) state = State.WAITING;
                    else if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) state = State.VOLUME_ZERO;
                    else state = State.SILENT;

                    // The effect sits on one output. If the music moved to another, attach again.
                    if (silentSince != 0 && now >= nextReopen) {
                        nextReopen = now + 3000;
                        v.release();
                        v = null;
                        v = open();
                    }
                }
                if (now >= nextSecond) {
                    updatesPerSecond = updates;
                    Log.i(TAG, "state=" + state + " peak=" + Math.round(logPeak) + " updates=" + updates);
                    updates = 0;
                    logPeak = FLOOR_DB;
                    nextSecond = now + 1000;
                }
                SystemClock.sleep(POLL_MS);
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "listening failed", e);
            error = e.toString();
            state = State.ERROR;
        } finally {
            if (v != null) v.release();
        }
    }
}
