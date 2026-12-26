package io.github.coalescentdivide.feedback;

/** Finds one stretch of sound inside another recording of it, to tell how far apart the two run. */
final class SoundLag {
    /** Samples per second in here: enough to place a beat well, and few enough to search quickly. */
    static final int RATE = 6000;
    /** How alike the two must be to count as the same sound, where 1 is identical. */
    private static final double ALIKE = .8;
    /** Music repeats, so of two places that fit about equally well the nearest one wins. */
    private static final double BETTER = .01;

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

    /** How many samples before the end of early the stretch late ends, or -1 if it isn't in there. */
    static int find(float[] early, float[] late) {
        int n = late.length;
        double mean = 0, power = 0;
        for (float v : late) mean += v / n;
        for (float v : late) power += (v - mean) * (v - mean);
        if (n == 0 || power / n < 1) return -1; // too quiet to go by
        double best = ALIKE - BETTER;
        int found = -1;
        for (int lag = 0; lag <= early.length - n; lag++) {
            int from = early.length - n - lag;
            double both = 0, sum = 0, squares = 0;
            for (int i = 0; i < n; i++) {
                float v = early[from + i];
                both += v * (late[i] - mean);
                sum += v;
                squares += v * v;
            }
            double there = squares - sum * sum / n;
            double alike = there > 0 ? both / Math.sqrt(there * power) : 0;
            if (alike > best + BETTER) {
                best = alike;
                found = lag;
            }
        }
        return found;
    }

    private SoundLag() {
    }
}
