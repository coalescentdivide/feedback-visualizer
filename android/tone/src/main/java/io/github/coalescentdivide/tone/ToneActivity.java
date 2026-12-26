package io.github.coalescentdivide.tone;

import android.app.Activity;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;

import java.util.Random;

/** Stands in for a music app in the automated test. Plays until it is force-stopped. */
public class ToneActivity extends Activity {
    private static AudioTrack track; // held here, or garbage collection stops the tone

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        boolean blocked = getIntent().getBooleanExtra("blocked", false);
        // One note, or something like music: other notes all the time, so that no two moments sound the same.
        boolean tune = getIntent().getBooleanExtra("tune", false);
        short[] pcm = new short[tune ? 5 * 48000 : 48000];
        Random random = new Random(1);
        double hz = 440, phase = 0;
        for (int i = 0; i < pcm.length; i++) {
            if (tune && i % 6000 == 0) hz = 80 + random.nextInt(900);
            phase += 2 * Math.PI * hz / 48000;
            pcm[i] = (short) (Math.sin(phase) * 16384);
        }
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setAllowedCapturePolicy(blocked
                                ? AudioAttributes.ALLOW_CAPTURE_BY_NONE : AudioAttributes.ALLOW_CAPTURE_BY_ALL)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(48000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.length * 2)
                .build();
        track.write(pcm, 0, pcm.length);
        track.setLoopPoints(0, pcm.length, -1);
        track.play();
    }
}
