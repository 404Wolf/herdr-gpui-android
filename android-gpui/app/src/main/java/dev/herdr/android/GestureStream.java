package dev.herdr.android;

import java.util.ArrayList;
import java.util.List;

/**
 * One finger's moves and release on the panel's divider or edge strip, as the
 * activity gets them: moves coalesced to at most one a frame (the latest
 * wins), and a real release after the move still waiting, so a fast swipe
 * whose only move was coalesced still counts. A cancel or a tap drops the
 * waiting move, and tells the activity only if a move was handed on. A new
 * geometry ends the stream ({@link SplitGestures}): its waiting move and
 * everything else it sends until the next finger down are dropped, so a
 * gesture begun in one geometry never changes another's choice. Pure: the
 * view posts the frame callback.
 *
 * @param <T> what a move or release is handed on as
 */
final class GestureStream<T> {
    private T waiting;
    private boolean posted, current, delivered;

    /** A finger down: a new stream. */
    void down() {
        waiting = null;
        current = true;
        delivered = false;
    }

    /** A move; true when the caller must post a frame callback that calls {@link #frame}. */
    boolean move(T move) {
        if (!current) return false;
        waiting = move;
        if (posted) return false;
        posted = true;
        return true;
    }

    /** The frame callback: the latest move to hand on, or null (none waiting, or the stream ended). */
    T frame() {
        posted = false;
        T next = waiting;
        waiting = null;
        if (next != null) delivered = true;
        return next;
    }

    /** The finger let go: what to hand on, in order (the waiting move, then {@code release}), or nothing. */
    List<T> up(T release) {
        List<T> out = new ArrayList<>(2);
        if (!current) return out;
        if (waiting != null) out.add(waiting);
        out.add(release);
        end();
        return out;
    }

    /**
     * A tap, or the system took the finger: the waiting move is dropped, and
     * {@code cancel} is handed on only to undo a move that was.
     */
    List<T> cancel(T cancel) {
        List<T> out = new ArrayList<>(1);
        if (current && delivered) out.add(cancel);
        end();
        return out;
    }

    /** The finger is still down in this geometry. */
    boolean current() {
        return current;
    }

    /** A new geometry (a fold, a turn, new insets): the stream ends here. */
    void end() {
        waiting = null;
        current = false;
        delivered = false;
    }
}
