package dev.herdr.android;

import java.util.ArrayList;
import java.util.List;

/**
 * One finger's moves and release on the panel's divider or edge strip, as the
 * activity gets them: moves coalesced to at most one a frame (the latest
 * wins), and the release after the move still waiting, so a fast swipe whose
 * only move was coalesced still counts. A new layout ends the stream: its
 * waiting move and everything else it sends until the next finger down are
 * dropped, so a gesture begun on one layout never changes another's choice.
 * Pure: the view posts the frame callback.
 *
 * @param <T> what a move or release is handed on as
 */
final class GestureStream<T> {
    private T waiting;
    private boolean posted, current;

    /** A finger down: a new stream. */
    void down() {
        waiting = null;
        current = true;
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
        return next;
    }

    /** The finger up or cancelled: what to hand on, in order (the waiting move, then {@code end}), or nothing. */
    List<T> up(T end) {
        List<T> out = new ArrayList<>(2);
        if (!current) return out;
        if (waiting != null) out.add(waiting);
        out.add(end);
        waiting = null;
        current = false;
        return out;
    }

    /** The finger is still down on this layout. */
    boolean current() {
        return current;
    }

    /** A new layout (a fold, a turn, a resize): the stream ends here. */
    void end() {
        waiting = null;
        current = false;
    }
}
