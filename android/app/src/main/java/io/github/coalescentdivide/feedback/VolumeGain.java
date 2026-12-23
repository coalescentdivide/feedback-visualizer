package io.github.coalescentdivide.feedback;

/**
 * Undoes the media volume, so the picture reacts the same whether the music is loud or quiet.
 *
 * The phone reports how far the volume turns the sound down. That is not always applied before the
 * point where we listen (many Bluetooth speakers do it themselves), so the gain is also held back
 * by the loudest recent peak: the result never goes above full scale.
 */
final class VolumeGain {
    /** Beyond 24 dB the 8-bit samples have too little left in them to be worth raising. */
    static final float MAX = 16;
    private static final float HALF_LIFE_MS = 8000;
    private static final long SETTLE_MS = 500;

    private int volume = -1, output = -1;
    private float wanted = 1, peak;
    private long peaksFrom, last;

    /** @param db how far the current volume turns the sound down, 0 or less */
    void setVolume(int volume, int output, float db, long now) {
        if (volume != this.volume || output != this.output) {
            this.volume = volume;
            this.output = output;
            peak = 0;
            // Sound from before the change is still coming through. Its peaks say nothing about the new volume.
            peaksFrom = now + SETTLE_MS;
        }
        wanted = Float.isNaN(db) ? 1 : (float) Math.max(1, Math.min(MAX, Math.pow(10, -db / 20)));
    }

    /** @param newPeak the loudest new sample, 0 to 1 */
    void addPeak(float newPeak, long now) {
        // An alarm or notification can be far louder than the music, so old peaks fade.
        peak *= (float) Math.pow(0.5, Math.max(0, now - last) / HALF_LIFE_MS);
        last = now;
        if (now >= peaksFrom) peak = Math.max(peak, newPeak);
    }

    float get() {
        return Math.max(1, Math.min(wanted, 1 / Math.max(peak, 1 / MAX)));
    }
}
