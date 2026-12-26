package io.github.coalescentdivide.feedback;

/** Finds one stretch of sound inside another recording of it, to tell how far apart the two run. */
final class SoundLag {
    /** Samples per second in here: enough to place a beat well, and few enough to search quickly. */
    static final int RATE = 6000;
    /** How alike the two must be to count as the same sound, where 1 is identical. */
    private static final double ALIKE = .8;
    /** Music repeats, so of two places that fit about equally well the nearest one wins. */
    private static final double BETTER = .01;
    /** How far behind early may be: 100 ms. */
    private static final int BEHIND = RATE / 10;
    /** The least there must be of late to compare: 80 ms. In less, one bass note looks like any other. */
    private static final int ENOUGH = RATE * 8 / 100;

    static final int NONE = Integer.MIN_VALUE;

    /** Turns 8-bit sound (128 is silence) at this rate into RATE, by averaging. Both end at the same moment. */
    static float[] thin(byte[] sound, int rate) {
        double step = (double) rate / RATE;
        float[] out = new float[(int) (sound.length / step)];
        double start = sound.length - out.length * step;
        for (int i = 0; i < out.length; i++) {
            int from = (int) (start + i * step), to = Math.max(from + 1, (int) (start + (i + 1) * step));
            float sum = 0;
            for (int j = from; j < to; j++) sum += (sound[j] & 0xFF) - 128;
            out[i] = sum / (to - from);
        }
        return out;
    }

    /**
     * How many samples before the end of early the stretch late ends, or NONE if it isn't in there.
     * Less than 0 if early is a little behind and late has something at its end that early hasn't yet.
     */
    static int find(float[] early, float[] late) {
        int n = late.length, found = NONE, behind = Math.max(0, Math.min(BEHIND, n - ENOUGH));
        double best = ALIKE - BETTER;
        for (int far = 0; far <= Math.max(behind, early.length - n); far++) {
            for (int lag = far; lag >= -far; lag -= Math.max(1, 2 * far)) {
                if (lag < -behind) continue;
                double alike = alike(early, early.length - n - lag, late, Math.min(n, n + lag));
                if (alike > best + BETTER) {
                    best = alike;
                    found = lag;
                }
            }
        }
        return found;
    }

    /** How alike the first n of late are to the n in early that start there: 1 is the same, 0 has nothing in common. */
    private static double alike(float[] early, int from, float[] late, int n) {
        if (from < 0) return 0;
        double both = 0, sumA = 0, sumB = 0, squaresA = 0, squaresB = 0;
        for (int i = 0; i < n; i++) {
            float a = early[from + i], b = late[i];
            both += a * b;
            sumA += a;
            sumB += b;
            squaresA += a * a;
            squaresB += b * b;
        }
        double powerA = squaresA - sumA * sumA / n, powerB = squaresB - sumB * sumB / n;
        // Under 1 it is too quiet to go by: late is in steps of 1.
        return powerA > 0 && powerB / n >= 1 ? (both - sumA * sumB / n) / Math.sqrt(powerA * powerB) : 0;
    }

    private SoundLag() {
    }
}
