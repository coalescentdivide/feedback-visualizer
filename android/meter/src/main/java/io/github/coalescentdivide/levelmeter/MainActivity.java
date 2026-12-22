package io.github.coalescentdivide.levelmeter;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Toast;

public class MainActivity extends Activity {
    private static final int REQ_AUDIO = 1;
    private static final int REQ_CAPTURE = 2;

    private AudioTrack beep;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // On newer phones locking the screen ends the capture, so don't let it time out here.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(MeterView.BACKGROUND);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });

        Button start = new Button(this);
        start.setOnClickListener(v -> toggle());
        MeterView meter = new MeterView(this, on -> start.setText(on ? "Stop listening" : "Start listening"));
        root.addView(meter, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(start, new LinearLayout.LayoutParams(-1, -2));

        Button test = new Button(this);
        test.setText("Play test beep");
        test.setOnClickListener(v -> beep());
        root.addView(test, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
    }

    private void toggle() {
        if (isOn()) {
            stopService(new Intent(this, CaptureService.class));
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            askForCapture();
        } else {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
        }
    }

    static boolean isOn() {
        return CaptureService.state != CaptureService.State.OFF
                && CaptureService.state != CaptureService.State.ERROR;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (code != REQ_AUDIO) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            askForCapture();
        } else {
            Toast.makeText(this, "Android needs the microphone permission for this, even though the mic isn't used. "
                    + "You can allow it in the phone's app settings.", Toast.LENGTH_LONG).show();
        }
    }

    private void askForCapture() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        // Sharing a single app would limit what we hear, so ask for the whole screen.
        startActivityForResult(Build.VERSION.SDK_INT >= 34
                ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : manager.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request != REQ_CAPTURE || result != RESULT_OK || data == null) return;
        startForegroundService(new Intent(this, CaptureService.class)
                .putExtra(CaptureService.EXTRA_CODE, result)
                .putExtra(CaptureService.EXTRA_DATA, data));
    }

    /** One second of tone, so a flat meter can be told apart from a broken app. */
    private void beep() {
        if (beep != null) beep.release();
        int rate = 48000;
        short[] pcm = new short[rate];
        for (int i = 0; i < pcm.length; i++) {
            double fade = Math.min(1, Math.min(i, pcm.length - i) / 480.0);
            pcm[i] = (short) (Math.sin(2 * Math.PI * 440 * i / rate) * fade * 16384);
        }
        beep = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.length * 2)
                .build();
        beep.write(pcm, 0, pcm.length);
        beep.play();
        // Without an explicit stop Android keeps listing a finished track as playing.
        AudioTrack playing = beep;
        getWindow().getDecorView().postDelayed(() -> {
            if (playing == beep && playing.getState() == AudioTrack.STATE_INITIALIZED) playing.stop();
        }, 1200);
    }

    @Override
    protected void onDestroy() {
        if (beep != null) beep.release();
        super.onDestroy();
    }
}
