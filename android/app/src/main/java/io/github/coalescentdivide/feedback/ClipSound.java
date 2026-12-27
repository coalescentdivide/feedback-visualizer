package io.github.coalescentdivide.feedback;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import java.util.Arrays;

/**
 * Records what the phone plays, for the sound of a clip. PhoneAudio's readings are made for watching,
 * not for listening. This is Android's own way to record other apps: the person says yes first, and an
 * app that doesn't want to be recorded comes out silent.
 */
final class ClipSound {
    /** The page knows these by number, in this order (CLIP in index.html). */
    enum State { OFF, ASKING, QUIET, HEARING, REFUSED, ERROR }

    private static final String TAG = "FeedbackClip";
    private static final int RATE = 48000, CHANNELS = 2;
    private static final int THIN = RATE / SoundLag.RATE;
    /** Right after the first yes a phone may not hand the sound over yet, so there is more than one try. */
    private static final int TRIES = 8, PAUSE_MS = 250;

    private final Object lock = new Object();

    // Guarded by lock.
    private final short[] waiting = new short[RATE * CHANNELS]; // at most a second waits for the page
    private int first, count;
    private final float[] history = new float[SoundLag.RATE * 3 / 2]; // the last 1.5 s, both sides mixed

    private volatile State state = State.OFF;
    private volatile boolean running;
    private AudioRecord record;
    private Thread thread;
    private int round; // goes up with every start and stop, so that a try left over from before does nothing
    private final Handler later = new Handler(Looper.getMainLooper());

    State state() {
        return state;
    }

    /** While Android asks, or after a no. */
    void set(State now) {
        state = now;
    }

    synchronized void start(MediaProjection permission) {
        halt();
        synchronized (lock) {
            first = count = 0;
            Arrays.fill(history, 0);
        }
        open(permission, round, 1);
    }

    /** Until this works or gives up, the state stays as it was: ASKING. */
    private synchronized void open(MediaProjection permission, int started, int attempt) {
        if (started != round) return;
        AudioRecord made = null;
        try {
            made = new AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(permission)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .build())
                    .setBufferSizeInBytes(RATE * CHANNELS * 2 / 4) // room for a quarter of a second
                    .build();
            made.startRecording();
            if (made.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException("it stays off");
        } catch (RuntimeException e) {
            Log.e(TAG, "could not start, try " + attempt, e);
            if (made != null) made.release();
            if (attempt == TRIES) state = State.ERROR;
            else later.postDelayed(() -> open(permission, started, attempt + 1), PAUSE_MS);
            return;
        }
        AudioRecord from = record = made;
        running = true;
        state = State.QUIET;
        thread = new Thread(() -> loop(from), "clip-sound");
        thread.start();
    }

    synchronized void stop() {
        halt();
        state = State.OFF;
    }

    private void halt() {
        round++;
        if (record == null) return;
        running = false;
        record.stop(); // ends a read that is waiting
        try {
            thread.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        record.release();
        record = null;
    }

    private void loop(AudioRecord from) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        short[] block = new short[RATE / 100 * CHANNELS]; // 10 ms
        long began = SystemClock.elapsedRealtime(), taken = 0;
        while (running) {
            int n = from.read(block, 0, block.length);
            if (n < 0) {
                if (running) {
                    Log.e(TAG, "reading failed: " + n);
                    state = State.ERROR;
                }
                break;
            }
            add(block, n);
            taken += n / CHANNELS;
        }
        Log.i(TAG, "took " + taken * 1000 / RATE + " ms of sound in " + (SystemClock.elapsedRealtime() - began) + " ms");
    }

    private void add(short[] block, int n) {
        boolean sound = false;
        float[] mixed = new float[n / CHANNELS / THIN];
        for (int i = 0; i < n; i++) {
            sound |= block[i] != 0;
            if (i / CHANNELS / THIN < mixed.length) mixed[i / CHANNELS / THIN] += block[i] / 32768f;
        }
        synchronized (lock) {
            for (int i = 0; i < n; i++) waiting[(first + count + i) % waiting.length] = block[i];
            count += n;
            if (count > waiting.length) {
                first = (first + count) % waiting.length;
                count = waiting.length;
            }
            System.arraycopy(history, mixed.length, history, 0, history.length - mixed.length);
            System.arraycopy(mixed, 0, history, history.length - mixed.length, mixed.length);
        }
        if (sound && state == State.QUIET) state = State.HEARING;
    }

    /** Everything since the last call: 16-bit samples, left and right in turn, as base64. */
    String read() {
        byte[] out;
        synchronized (lock) {
            out = new byte[count * 2];
            for (int i = 0; i < count; i++) {
                short v = waiting[(first + i) % waiting.length];
                out[2 * i] = (byte) v;
                out[2 * i + 1] = (byte) (v >> 8);
            }
            first = (first + count) % waiting.length;
            count = 0;
        }
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    /**
     * How many milliseconds this runs ahead of what the picture follows, or -1 if that can't be told.
     * Bluetooth plays late, and the picture goes by what is heard. 0 also when it is a little behind.
     */
    int ahead(PhoneAudio phone) {
        byte[] seen = phone.latest();
        if (seen == null || state != State.HEARING) return -1;
        float[] recorded;
        synchronized (lock) {
            recorded = history.clone();
        }
        int lag = SoundLag.find(recorded, SoundLag.thin(seen, phone.rate()));
        if (lag == SoundLag.NONE) return -1;
        Log.i(TAG, "ahead by " + lag + " of " + SoundLag.RATE + " a second");
        return Math.max(0, lag * 1000 / SoundLag.RATE);
    }
}
