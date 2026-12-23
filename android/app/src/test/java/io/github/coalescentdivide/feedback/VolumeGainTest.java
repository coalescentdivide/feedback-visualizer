package io.github.coalescentdivide.feedback;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VolumeGainTest {
    private static final int SPEAKER = 2, BLUETOOTH = 8;

    private static long play(VolumeGain gain, float peak, long from, long ms) {
        for (long t = from; t < from + ms; t += 10) gain.addPeak(peak, t);
        return from + ms;
    }

    @Test
    public void undoesTheVolumeExactly() {
        VolumeGain gain = new VolumeGain();
        gain.setVolume(8, SPEAKER, -20, 0);
        play(gain, .09f, 0, 5000);
        assertEquals(10, gain.get(), .01);
    }

    @Test
    public void leavesFullVolumeAlone() {
        VolumeGain gain = new VolumeGain();
        gain.setVolume(15, SPEAKER, 0, 0);
        play(gain, .5f, 0, 5000);
        assertEquals(1, gain.get(), .001);
    }

    @Test
    public void neverOverdrivesWhenTheSpeakerDoesItsOwnVolume() {
        VolumeGain gain = new VolumeGain();
        gain.setVolume(5, BLUETOOTH, -30, 0);
        play(gain, .9f, 0, 5000);
        assertTrue(gain.get() * .9f <= 1.001);
    }

    @Test
    public void turningDownIsNotHeldBackByTheOldLoudSound() {
        VolumeGain gain = new VolumeGain();
        gain.setVolume(15, SPEAKER, 0, 0);
        long t = play(gain, .9f, 0, 5000);
        gain.setVolume(8, SPEAKER, -20, t);
        t = play(gain, .9f, t, 200); // still on its way through
        play(gain, .09f, t, 2000);
        assertEquals(10, gain.get(), .01);
    }

    @Test
    public void recoversAfterALoudNotification() {
        VolumeGain gain = new VolumeGain();
        gain.setVolume(8, SPEAKER, -20, 0);
        long t = play(gain, .09f, 0, 2000);
        t = play(gain, 1, t, 300);
        assertEquals(1, gain.get(), .05);
        play(gain, .09f, t, 30000);
        assertEquals(10, gain.get(), .01);
    }

    @Test
    public void silentVolumeDoesNotBlowUp() {
        VolumeGain gain = new VolumeGain();
        gain.setVolume(0, SPEAKER, Float.NEGATIVE_INFINITY, 0);
        assertEquals(VolumeGain.MAX, gain.get(), 0);
    }
}
