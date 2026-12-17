package dev.herdr.android;

/**
 * The panel's fingers and the geometry they were made in: the divider's and
 * the edge's {@link GestureStream}s and the reducer's {@link SplitScreen.Motion},
 * ended together, at once, when the geometry changes. The size callback, the
 * insets callback and the orientation all report here, so they agree on what
 * ends a gesture: a new width, orientation, content width or left padding
 * (each moves the coordinates a finger's x and the kept split are in). A
 * change that moves none of them (a theme, a keyboard's height) leaves a
 * live gesture alone. Pure: the activity reports, the views read the streams.
 */
final class SplitGestures {
    /** What a finger's x and the kept split depend on. */
    static final class Geometry {
        /** The configuration's width (the mode) and orientation (the kept split's key). */
        final int widthDp;
        final boolean landscape;
        /** The content inside the root's padding, and that padding's left (the x origin), px. */
        final int contentPx, leftPx;

        Geometry(int widthDp, boolean landscape, int contentPx, int leftPx) {
            this.widthDp = widthDp;
            this.landscape = landscape;
            this.contentPx = contentPx;
            this.leftPx = leftPx;
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof Geometry)) return false;
            Geometry g = (Geometry) o;
            return widthDp == g.widthDp && landscape == g.landscape && contentPx == g.contentPx && leftPx == g.leftPx;
        }

        @Override public int hashCode() {
            return ((widthDp * 31 + (landscape ? 1 : 0)) * 31 + contentPx) * 31 + leftPx;
        }
    }

    final GestureStream<Runnable> divider = new GestureStream<>(), edge = new GestureStream<>();
    private Geometry geometry;
    private SplitScreen.Motion motion = SplitScreen.Motion.NONE;

    /**
     * The geometry now, and {@code split} as it stands (with this motion).
     * The same geometry returns null: nothing ends. A different one (the
     * first included) ends every gesture here, the streams and the motion
     * together, and returns the split a cancel leaves: a live reveal or drag
     * puts the rail back as stored (docked, the strip), as the finger's own
     * cancel would; with no finger down it is {@code split} itself, so a
     * drawer opened by hand stays open. The views drop their own gesture
     * state then, and lay the frame out again.
     */
    SplitScreen.State geometry(Geometry now, SplitScreen.State split) {
        if (now.equals(geometry)) return null;
        geometry = now;
        end();
        return SplitScreen.reduce(split, SplitScreen.Command.CANCEL);
    }

    /** A gesture ends without a new geometry (a fold under a settling page): streams and motion together. */
    void end() {
        divider.end();
        edge.end();
        motion = SplitScreen.Motion.NONE;
    }

    SplitScreen.Motion motion() {
        return motion;
    }

    /** What the reducer left: a finger still dragging or revealing, or none. */
    void motion(SplitScreen.Motion next) {
        motion = next;
    }
}
