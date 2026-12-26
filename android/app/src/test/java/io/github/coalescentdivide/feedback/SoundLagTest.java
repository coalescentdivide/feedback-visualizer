package io.github.coalescentdivide.feedback;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Random;

public class SoundLagTest {
    private static final int RATE = 48000, WINDOW = 8192;

    /** A beat every half second over a wandering tune and hiss, from -1 to 1. */
    private static float[] music(int n) {
        Random random = new Random(1);
        float[] out = new float[n];
        double phase = 0, tune = 0;
        for (int i = 0; i < n; i++) {
            if (i % 12000 == 0) tune = 200 + random.nextInt(600);
            phase += 2 * Math.PI * tune / RATE;
            double beat = Math.exp(-(i % 24000) / 3000.) * Math.sin(2 * Math.PI * 60 * (i % 24000) / RATE);
            out[i] = (float) (.5 * beat + .25 * Math.sin(phase) + .05 * random.nextGaussian());
        }
        return out;
    }

    /** What the phone's watching side gives for the sound up to end: 8 bits, at its own rate and volume. */
    private static byte[] seen(float[] sound, int end, int rate, double volume) {
        byte[] out = new byte[WINDOW];
        for (int i = 0; i < WINDOW; i++) {
            float v = sound[end - 1 - (int) ((long) (WINDOW - 1 - i) * RATE / rate)];
            out[i] = (byte) (128 + (int) Math.floor(v * volume * 128));
        }
        return out;
    }

    private static float[] recorded(float[] sound, int end) {
        int thin = RATE / SoundLag.RATE;
        float[] out = new float[SoundLag.RATE * 3 / 2];
        for (int i = 0; i < out.length; i++) {
            for (int j = 0; j < thin; j++) out[i] += sound[end - (out.length - i) * thin + j];
        }
        return out;
    }

    @Test
    public void findsHowFarOneRunsAhead() {
        float[] sound = music(RATE * 4);
        for (int rate : new int[] {48000, 44100}) {
            for (double volume : new double[] {1, .05}) {
                for (int ms : new int[] {-80, -45, -20, -5, 0, 35, 180, 420, 900}) {
                    int end = RATE * 3, lag = SoundLag.find(recorded(sound, end),
                            SoundLag.thin(seen(sound, end - ms * RATE / 1000, rate, volume), rate));
                    assertEquals(rate + " Hz, volume " + volume, ms, lag * 1000. / SoundLag.RATE, 6);
                }
            }
        }
    }

    @Test
    public void takesTheNearestPlaceInMusicThatRepeats() {
        float[] sound = music(RATE * 4);
        for (int i = 23040; i < sound.length; i++) sound[i] = sound[i - 23040]; // every 480 ms
        for (int ms : new int[] {-80, -30, 0, 60, 200}) {
            int end = RATE * 3, lag = SoundLag.find(recorded(sound, end),
                    SoundLag.thin(seen(sound, end - ms * RATE / 1000, RATE, .5), RATE));
            assertEquals(ms, lag * 1000. / SoundLag.RATE, 6);
        }
    }

    @Test
    public void saysSoWhenItIsNotThere() {
        float[] sound = music(RATE * 6);
        float[] recorded = recorded(sound, RATE * 2);
        assertEquals(SoundLag.NONE, SoundLag.find(recorded, SoundLag.thin(seen(sound, RATE * 5 + 7000, RATE, 1), RATE)));
        assertEquals(SoundLag.NONE, SoundLag.find(recorded, SoundLag.thin(seen(new float[RATE], RATE, RATE, 1), RATE)));
        assertEquals(SoundLag.NONE, SoundLag.find(new float[SoundLag.RATE], SoundLag.thin(seen(sound, RATE * 2, RATE, 1), RATE)));
    }
}
