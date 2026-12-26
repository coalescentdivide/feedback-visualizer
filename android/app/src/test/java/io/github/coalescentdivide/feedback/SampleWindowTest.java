package io.github.coalescentdivide.feedback;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

public class SampleWindowTest {
    private static final int SNAP = 1024, SIZE = 2048;

    /** Something like music: a bass note, a higher note and hiss, in 8-bit steps. */
    private static byte[] music(int n, double loudness) {
        Random random = new Random(1);
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            double v = .6 * Math.sin(i * .0072) + .3 * Math.sin(i * .061) + .1 * random.nextGaussian();
            out[i] = (byte) ((int) Math.round(Math.max(-1, Math.min(1, v * loudness)) * 127) + 128);
        }
        return out;
    }

    private static byte[] snap(byte[] sound, int end) {
        return Arrays.copyOfRange(sound, end - SNAP, end);
    }

    @Test
    public void knowsHowMuchIsUnbroken() {
        byte[] sound = music(20000, 1);
        SampleWindow window = new SampleWindow(SIZE);
        window.add(snap(sound, SNAP));
        assertEquals(SNAP, window.unbroken);
        window.add(snap(sound, SNAP + 300));
        window.add(snap(sound, SNAP + 300));
        assertEquals(SNAP + 300, window.unbroken);
        window.add(snap(sound, SNAP + 800));
        window.add(snap(sound, SNAP + 1500));
        assertEquals(SIZE, window.unbroken);
        window.add(snap(sound, 9000)); // too late to join up
        assertEquals(SNAP, window.unbroken);
    }

    @Test
    public void joinsOverlappingSnapshotsWithoutGaps() {
        for (double loudness : new double[] {1, .1, .03}) {
            byte[] sound = music(200000, loudness);
            SampleWindow window = new SampleWindow(SIZE);
            Random random = new Random(2);
            int end = SNAP;
            window.add(snap(sound, end));
            while (end + 800 < sound.length) {
                int step = random.nextInt(800);
                end += step;
                assertEquals(step, window.add(snap(sound, end)));
                if (end >= SIZE) {
                    assertArrayEquals(Arrays.copyOfRange(sound, end - SIZE, end), window.samples);
                }
            }
        }
    }

    @Test
    public void joinsALongWindowToo() {
        byte[] sound = music(60000, .1);
        SampleWindow window = new SampleWindow(4 * SIZE);
        for (int end = SNAP; end <= sound.length; end += 288) {
            window.add(snap(sound, end));
            if (end >= 4 * SIZE) {
                assertArrayEquals(Arrays.copyOfRange(sound, end - 4 * SIZE, end), window.samples);
            }
        }
    }

    @Test
    public void musicThatRepeatsIsNotAnOlderSnapshot() {
        byte[] bar = music(3000, 1), sound = new byte[12000];
        for (int i = 0; i < sound.length; i++) sound[i] = bar[i % bar.length];
        SampleWindow window = new SampleWindow(4 * SIZE);
        for (int end = SNAP; end <= 9216; end += 512) window.add(snap(sound, end));
        // Too late to overlap, and the same as what played 3000 samples before.
        assertEquals(SNAP, window.add(snap(sound, 9216 + 1200)));
    }

    @Test
    public void ignoresAnOlderSnapshot() {
        byte[] sound = music(10000, 1);
        SampleWindow window = new SampleWindow(SIZE);
        for (int end = SNAP; end <= 5000; end += 500) window.add(snap(sound, end));
        byte[] before = window.samples.clone();
        assertEquals(0, window.add(snap(sound, 4300)));
        assertArrayEquals(before, window.samples);
    }

    @Test
    public void startsAgainAfterAGap() {
        byte[] sound = music(20000, 1);
        SampleWindow window = new SampleWindow(SIZE);
        window.add(snap(sound, 4000));
        assertEquals(SNAP, window.add(snap(sound, 12000)));
        assertArrayEquals(snap(sound, 12000), Arrays.copyOfRange(window.samples, SIZE - SNAP, SIZE));
    }

    @Test
    public void silenceClearsTheWholeWindow() {
        byte[] silent = new byte[SNAP];
        Arrays.fill(silent, SampleWindow.SILENCE);
        SampleWindow window = new SampleWindow(SIZE);
        window.add(snap(music(4000, 1), 4000));
        window.add(silent);
        window.add(silent);
        byte[] expected = new byte[SIZE];
        Arrays.fill(expected, SampleWindow.SILENCE);
        assertArrayEquals(expected, window.samples);
    }
}
