package dev.herdr.android;

import java.util.ArrayDeque;

/**
 * The file page's walk through folders: each entry opened from a folder remembers where the
 * folder was, and Back returns to it. A fresh open from the terminal starts a new walk. Bounded,
 * so a deep walk keeps only its newest {@link #MAX} steps. Main thread.
 *
 * @param <S> what to return to: the folder's document, reader and scroll
 */
final class FileTrail<S> {
    static final int MAX = 32;

    private final ArrayDeque<S> steps = new ArrayDeque<>();

    /** An entry is opened from the folder {@code from}. */
    void enter(S from) {
        steps.push(from);
        while (steps.size() > MAX) steps.removeLast();
    }

    /** Back: the folder to return to, or null when the walk is back where it began. */
    S back() {
        return steps.poll();
    }

    /** A fresh open forgets the walk. */
    void clear() {
        steps.clear();
    }
}
