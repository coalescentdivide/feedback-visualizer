package io.github.coalescentdivide.feedback;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.audiofx.Visualizer;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.List;

/**
 * Hears what the phone is playing, using Android's Visualizer effect on the final mix.
 * Music apps can refuse to be recorded, but that does not cover this effect. Nothing is kept: the
 * sound of a clip comes from ClipSound.
 */
final class PhoneAudio {
    /** The page knows these by number, in this order (PHONE_NOTE in index.html). */
    enum State { OFF, WAITING, HEARING, SILENT, VOLUME_ZERO, ERROR, DENIED }

    /** How many samples read and readLong return. The page's PW and SP.x must match. */
    private static final int WINDOW = 2048, LONG_WINDOW = 8192;
    /** What latest needs, long enough to be found back in another recording: about 80 ms. */
    private static final int MIN_STRETCH = 4096;

    private static final String TAG = "FeedbackAudio";
    private static final int GLOBAL_MIX = 0;
    private static final int POLL_MS = 6;
    private static final int DIGITAL_SILENCE_MB = -9000;

    private final AudioManager audio;
    private final Object lock = new Object();

    // Guarded by lock.
    private Visualizer visualizer;
    private SampleWindow window = new SampleWindow(LONG_WINDOW);
    private VolumeGain gain = new VolumeGain();
    private byte[] snapshot = new byte[0];
    private long lastSound;
    private int updates;

    private volatile State state = State.OFF;
    private volatile int rate = 48000, updatesPerSecond;
    private volatile boolean running;
    private Thread thread;

    PhoneAudio(Context context) {
        audio = context.getSystemService(AudioManager.class);
    }

    synchronized void start() {
        if (running) return;
        running = true;
        synchronized (lock) {
            window = new SampleWindow(LONG_WINDOW);
            gain = new VolumeGain();
            lastSound = 0;
            updates = 0;
        }
        state = State.WAITING;
        thread = new Thread(this::loop, "phone-audio");
        thread.start();
    }

    synchronized void stop() {
        if (running) {
            running = false;
            thread.interrupt();
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        updatesPerSecond = 0;
        state = State.OFF;
    }

    void denied() {
        stop();
        state = State.DENIED;
    }

    /** What the page asks for on every frame. The layout is described at readPhone in index.html. */
    String read() {
        return read(WINDOW);
    }

    /** The same with a longer stretch of sound, for the spectrum. */
    String readLong() {
        return read(LONG_WINDOW);
    }

    /** The newest stretch of sound without a gap in it, 8 bits a sample. Null when there isn't a good one. */
    byte[] latest() {
        synchronized (lock) {
            if (visualizer == null) return null;
            try {
                poll();
            } catch (RuntimeException e) {
                return null;
            }
            int all = window.samples.length, good = window.unbroken;
            return good < MIN_STRETCH ? null : Arrays.copyOfRange(window.samples, all - good, all);
        }
    }

    /** Samples per second in all of these. */
    int rate() {
        return rate;
    }

    private String read(int count) {
        char[] out;
        synchronized (lock) {
            if (visualizer == null) {
                out = new char[4];
            } else {
                try {
                    poll();
                } catch (RuntimeException e) {
                    Log.w(TAG, "reading failed", e); // the thread meets the same error and deals with it
                }
                out = new char[4 + count];
                int from = window.samples.length - count;
                for (int i = 0; i < count; i++) out[4 + i] = (char) (window.samples[from + i] & 0xFF);
            }
            out[2] = (char) Math.round(gain.get() * 256);
        }
        out[0] = (char) state.ordinal();
        out[1] = (char) (rate / 10);
        out[3] = (char) updatesPerSecond;
        return new String(out);
    }

    /** Call with the lock held and a visualizer open. */
    private void poll() {
        check(visualizer.getWaveForm(snapshot));
        int fresh = window.add(snapshot);
        int peak = 0;
        for (int i = snapshot.length - fresh; i < snapshot.length; i++) {
            peak = Math.max(peak, Math.abs((snapshot[i] & 0xFF) - 128));
        }
        long now = SystemClock.elapsedRealtime();
        gain.addPeak(peak / 128f, now);
        if (peak > 0) {
            updates++;
            if (peak > 1) lastSound = now;
        }
    }

    private static Visualizer open() {
        Visualizer v = new Visualizer(GLOBAL_MIX);
        try {
            check(v.setCaptureSize(Math.min(1024, Visualizer.getCaptureSizeRange()[1])));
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

    /** Opening takes a while, so it is done without the lock: the page must not wait for it. */
    private void reopen() {
        close();
        Visualizer v = open();
        synchronized (lock) {
            visualizer = v;
            snapshot = new byte[v.getCaptureSize()];
            rate = v.getSamplingRate() / 1000;
        }
    }

    private void close() {
        Visualizer old;
        synchronized (lock) {
            old = visualizer;
            visualizer = null;
        }
        if (old != null) old.release();
    }

    private void loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        long nextCheck = 0, nextSecond = SystemClock.elapsedRealtime() + 1000, silentSince = 0, nextReopen = 0;
        int failures = 0;
        while (running) {
            try {
                if (visualizer == null) reopen();
                Visualizer.MeasurementPeakRms measured = new Visualizer.MeasurementPeakRms();
                while (running) {
                    long now = SystemClock.elapsedRealtime();
                    boolean checkNow = now >= nextCheck;
                    boolean heard;
                    synchronized (lock) {
                        poll();
                        if (checkNow) {
                            check(visualizer.getMeasurementPeakRms(measured));
                            if (measured.mPeak > DIGITAL_SILENCE_MB) lastSound = now;
                            int volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC), output = output();
                            gain.setVolume(volume, output, volumeDb(volume, output), now);
                        }
                        heard = lastSound != 0 && now - lastSound < 1000;
                    }
                    if (checkNow) {
                        failures = 0;
                        nextCheck = now + 250;
                        if (heard || !audio.isMusicActive()) {
                            silentSince = 0;
                        } else if (silentSince == 0) {
                            silentSince = now;
                            nextReopen = now + 1500;
                        }
                        if (heard) state = State.HEARING;
                        else if (silentSince == 0 || now - silentSince < 5000) state = State.WAITING;
                        else if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) state = State.VOLUME_ZERO;
                        else state = State.SILENT;
                        // The effect sits on one output. If the music moved to another, attach again.
                        if (silentSince != 0 && now >= nextReopen) {
                            nextReopen = now + 3000;
                            reopen();
                        }
                    }
                    if (now >= nextSecond) {
                        nextSecond = now + 1000;
                        synchronized (lock) {
                            updatesPerSecond = updates;
                            updates = 0;
                            Log.i(TAG, "state=" + state + " readings=" + updatesPerSecond + " gain=" + gain.get()
                                    + " peak=" + measured.mPeak / 100);
                        }
                    }
                    Thread.sleep(POLL_MS);
                }
            } catch (InterruptedException e) {
                break;
            } catch (RuntimeException e) {
                // Android's sound service can restart under us, so try again before giving up.
                Log.e(TAG, "listening failed", e);
                close();
                if (++failures >= 5) {
                    state = State.ERROR;
                    break;
                }
                SystemClock.sleep(500);
            }
        }
        close();
    }

    /** The kind of output music goes to right now, as an AudioDeviceInfo type. */
    private int output() {
        if (Build.VERSION.SDK_INT >= 33) {
            List<AudioDeviceInfo> devices = audio.getAudioDevicesForAttributes(
                    new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
            if (!devices.isEmpty()) return devices.get(0).getType();
        }
        int best = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = d.getType();
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return type;
            if (type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || type == AudioDeviceInfo.TYPE_USB_HEADSET || type == AudioDeviceInfo.TYPE_USB_DEVICE) best = type;
        }
        return best;
    }

    private float volumeDb(int volume, int output) {
        try {
            return audio.getStreamVolumeDb(AudioManager.STREAM_MUSIC, volume, output);
        } catch (IllegalArgumentException e) {
            return audio.getStreamVolumeDb(AudioManager.STREAM_MUSIC, volume, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
        }
    }
}
