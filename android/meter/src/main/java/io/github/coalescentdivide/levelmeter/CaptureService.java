package io.github.coalescentdivide.levelmeter;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/** Records what other apps are playing and publishes the level. Nothing is saved or sent. */
public class CaptureService extends Service {
    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";

    static final float FLOOR_DB = -60f;
    static final int HISTORY = 300; // tenths of a second

    private static final String TAG = "LevelMeter";
    private static final String CHANNEL = "capture";
    private static final int RATE = 48000;
    private static final int CHUNK = 480; // frames, 10 ms

    enum State { OFF, WAITING, HEARING, BLOCKED, VOLUME_ZERO, ERROR }

    static volatile State state = State.OFF;
    static volatile String error = "";
    static volatile float leftDb = FLOOR_DB, rightDb = FLOOR_DB;
    static volatile int historyPos;
    static final float[] history = new float[HISTORY];

    private volatile boolean running;
    private MediaProjection projection;
    private Thread thread;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_NOT_STICKY;
        try {
            // Android 14+ requires the foreground service to be up before the projection is taken.
            startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            Intent data = intent.getParcelableExtra(EXTRA_DATA);
            projection = getSystemService(MediaProjectionManager.class)
                    .getMediaProjection(intent.getIntExtra(EXTRA_CODE, 0), data);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    stopSelf();
                }
            }, new Handler(Looper.getMainLooper()));

            AudioRecord record = openRecord();
            java.util.Arrays.fill(history, FLOOR_DB);
            historyPos = 0;
            state = State.WAITING;
            running = true;
            thread = new Thread(() -> loop(record), "capture");
            thread.start();
        } catch (RuntimeException e) {
            fail(e.toString());
        }
        return START_NOT_STICKY;
    }

    private AudioRecord openRecord() {
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord record = new AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(min, CHUNK * 4 * 4))
                .setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build())
                .build();
        record.startRecording();
        if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            record.release();
            throw new IllegalStateException("Android did not start the recording");
        }
        return record;
    }

    private void loop(AudioRecord record) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioManager audio = getSystemService(AudioManager.class);
        short[] buf = new short[CHUNK * 2];
        long now = SystemClock.elapsedRealtime();
        long lastSound = 0, quietPlayingSince = 0, nextCheck = now, nextSlot = now + 100, nextLog = now;
        float slotPeak = FLOOR_DB, logPeak = FLOOR_DB;
        boolean playing = false;
        try {
            while (running) {
                int n = record.read(buf, 0, buf.length);
                if (n < 0) throw new IllegalStateException("Reading the sound failed (" + n + ")");
                int l = 0, r = 0;
                for (int i = 0; i + 1 < n; i += 2) {
                    l = Math.max(l, Math.abs((int) buf[i]));
                    r = Math.max(r, Math.abs((int) buf[i + 1]));
                }
                leftDb = db(l);
                rightDb = db(r);
                float peak = Math.max(leftDb, rightDb);
                slotPeak = Math.max(slotPeak, peak);
                logPeak = Math.max(logPeak, peak);

                now = SystemClock.elapsedRealtime();
                if (peak > FLOOR_DB) lastSound = now;
                if (now >= nextSlot) {
                    history[historyPos % HISTORY] = slotPeak;
                    historyPos++;
                    slotPeak = FLOOR_DB;
                    nextSlot = Math.max(nextSlot + 100, now);
                }
                if (now >= nextCheck) {
                    nextCheck = now + 250;
                    playing = isPlaying(audio);
                    boolean heard = lastSound != 0 && now - lastSound < 1000;
                    if (!playing || heard) quietPlayingSince = 0;
                    else if (quietPlayingSince == 0) quietPlayingSince = now;

                    if (heard) state = State.HEARING;
                    else if (quietPlayingSince == 0 || now - quietPlayingSince < 3000) state = State.WAITING;
                    else if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) state = State.VOLUME_ZERO;
                    else state = State.BLOCKED;
                }
                if (now >= nextLog) {
                    Log.i(TAG, "state=" + state + " peak=" + Math.round(logPeak) + " playing=" + playing);
                    logPeak = FLOOR_DB;
                    nextLog = now + 1000;
                }
            }
        } catch (RuntimeException e) {
            new Handler(Looper.getMainLooper()).post(() -> fail(e.toString()));
        } finally {
            record.release();
        }
    }

    private static boolean isPlaying(AudioManager audio) {
        if (audio.isMusicActive()) return true;
        if (Build.VERSION.SDK_INT > 29) return false;
        // Android 10 can miss apps that block capture above, but still lists them as active players.
        for (AudioPlaybackConfiguration c : audio.getActivePlaybackConfigurations()) {
            int usage = c.getAudioAttributes().getUsage();
            if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME) return true;
        }
        return false;
    }

    private static float db(int peak) {
        return peak == 0 ? FLOOR_DB : Math.max(FLOOR_DB, (float) (20 * Math.log10(peak / 32768.0)));
    }

    private void fail(String message) {
        Log.e(TAG, message);
        error = message;
        state = State.ERROR;
        stopSelf();
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Listening", NotificationManager.IMPORTANCE_LOW));
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Level Meter is listening to phone audio")
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (thread != null) {
            try {
                thread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (projection != null) projection.stop();
        leftDb = rightDb = FLOOR_DB;
        if (state != State.ERROR) state = State.OFF;
        super.onDestroy();
    }
}
