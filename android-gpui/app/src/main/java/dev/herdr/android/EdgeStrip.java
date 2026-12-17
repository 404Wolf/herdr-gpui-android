package dev.herdr.android;

import java.util.function.IntUnaryOperator;

/**
 * Where the left edge's swipe beats the system's Back gesture (Wolf 11-22: left edge = the
 * sidebar, right edge = the Work panel): one strip, vertically centred, no taller than the
 * 200 dp Android honours per edge. Pure.
 */
final class EdgeStrip {
    static final int WIDTH_DP = 24, TALL_DP = 200;

    private EdgeStrip() { }

    /** The strip {left, top, right, bottom} in a view {@code width} x {@code height} px; {@code wide}, {@code tall} in px. */
    static int[] left(int width, int height, int wide, int tall) {
        int h = Math.min(Math.max(0, height), Math.max(0, tall));
        int top = (Math.max(0, height) - h) / 2;
        return new int[] {0, top, Math.min(Math.max(0, width), Math.max(0, wide)), top + h};
    }

    /**
     * Whether a one-finger drag opens the rail: it began in the left half of a {@code width} px
     * terminal, no gesture owns it yet ({@code owned}: a scroll, a pan, the rail open or already
     * claimed), and it pulled right clearly sideways (more than 1.5 times its vertical travel
     * {@code dy}) and far enough: 24 dp from the strip (within 40 dp of the edge, where Back does
     * not take it: buttons navigation, a swipe just inside the edge), else 60 dp. {@code downX},
     * {@code dx}, {@code dy} in px; {@code dp} converts.
     */
    static boolean opensRail(boolean owned, int width, float downX, float dx, float dy, IntUnaryOperator dp) {
        if (owned || width <= 0 || downX >= width / 2f) return false;
        float needed = downX < dp.applyAsInt(40) ? dp.applyAsInt(24) : dp.applyAsInt(60);
        return dx > needed && dx > dy * 1.5f;
    }
}
