package io.github.coalescentdivide.feedback;

import java.util.Arrays;

/**
 * The newest stretch of sound, joined together from Visualizer snapshots.
 *
 * A snapshot is at most 1024 samples, too short to measure bass well. Snapshots taken a few
 * milliseconds apart are cut from the same recording, so they overlap byte for byte. Finding the
 * overlap tells how much is new, and only that is added.
 */
final class SampleWindow {
    static final byte SILENCE = (byte) 0x80;
    private static final int MIN_OVERLAP = 128;
    /** How far back a snapshot can be and still count as old. Further back it is the music repeating. */
    private static final int MAX_STEP_BACK = 1024;

    final byte[] samples;
    /** How many samples at the end are known to follow each other without a gap. */
    int unbroken;

    SampleWindow(int size) {
        samples = new byte[size];
        Arrays.fill(samples, SILENCE);
    }

    /** Adds what is new in the snapshot. Returns how many samples that was, taken from its end. */
    int add(byte[] snapshot) {
        int n = snapshot.length, fresh = n;
        if (!isSilent(snapshot)) {
            for (int d = 0; d <= n - MIN_OVERLAP; d++) {
                if (matches(snapshot, 0, samples.length - (n - d), n - d)) {
                    fresh = d;
                    break;
                }
            }
            if (fresh == n) {
                // The phone's clock can step back a little between two sound buffers. Nothing is new then.
                for (int back = 1; back <= Math.min(MAX_STEP_BACK, samples.length - n); back++) {
                    if (matches(snapshot, 0, samples.length - n - back, n)) return 0;
                }
            }
        }
        unbroken = fresh == n ? n : Math.min(samples.length, unbroken + fresh);
        System.arraycopy(samples, fresh, samples, 0, samples.length - fresh);
        System.arraycopy(snapshot, n - fresh, samples, samples.length - fresh, fresh);
        return fresh;
    }

    private boolean matches(byte[] snapshot, int from, int at, int count) {
        // From the end, because that is where two stretches of music differ soonest after a quiet start.
        for (int i = count - 1; i >= 0; i--) {
            if (snapshot[from + i] != samples[at + i]) return false;
        }
        return true;
    }

    static boolean isSilent(byte[] snapshot) {
        for (byte b : snapshot) if (b != SILENCE) return false;
        return true;
    }
}
