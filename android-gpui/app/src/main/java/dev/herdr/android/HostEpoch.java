package dev.herdr.android;

/**
 * Which computer pick is current, and the session a switch opened until the main thread
 * decides on it. An attempt to reach a computer takes {@link #now()} when it starts; every new
 * pick calls {@link #change()}, and leaving the screen calls {@link #leave()}. An attempt whose
 * token is {@link #stale(int)} is for a computer no longer picked, or picked before the screen
 * was left: it must not open a session, focus a pane, adopt its host, change the link state or
 * start the monitor over.
 *
 * <p>A switch's session is owned by exactly one party at a time: its worker until
 * {@link #hold(int, long)}, then this fence, until either {@link #take(int, long)} (the main
 * thread's decision) or {@link #leave()} (which hands it to the caller to close). So a session
 * opened before the screen was left is closed, never adopted, wherever its worker was then.
 * Written on the main thread, read from workers.
 */
final class HostEpoch {
    /** The main thread's decision on a switch's session. */
    enum Claim {
        /** Its pick is current: adopt it. */
        ADOPT,
        /** Its pick is not current: close it. */
        CLOSE,
        /** Leaving the screen took it (and closes it): neither adopt nor close it. */
        GONE
    }

    private int epoch;
    /** The switch session this fence holds, 0 for none. */
    private long held;

    synchronized int now() {
        return epoch;
    }

    /** Another computer was picked (or the same one again, from scratch). */
    synchronized void change() {
        epoch++;
    }

    /**
     * The screen was left: every attempt begun before is stale. Returns the switch session held
     * then, the caller's to close (0 for none).
     */
    synchronized long leave() {
        epoch++;
        long out = held;
        held = 0;
        return out;
    }

    synchronized boolean stale(int token) {
        return token != epoch;
    }

    /**
     * The switch begun at {@code token} opened {@code handle}: true when it is still current and
     * this fence now holds the session; false when it is the caller's to close.
     */
    synchronized boolean hold(int token, long handle) {
        if (token != epoch || held != 0) return false;
        held = handle;
        return true;
    }

    /** Runs {@code step} (a focus) only while {@code token} is current: leaving waits for it. */
    synchronized boolean whileCurrent(int token, Runnable step) {
        if (token != epoch) return false;
        step.run();
        return true;
    }

    /**
     * The main thread acts on {@code claim}: a current switch is adopted ({@code adopt}, false when
     * the screen refuses it, finishing, and then closes it) and only then shown, so a session the
     * screen rejects is never shown; a stale one is closed; one the pause took is left alone (the
     * pause closes it).
     */
    static void decide(Claim claim, java.util.function.BooleanSupplier adopt, Runnable show, Runnable close) {
        switch (claim) {
            case ADOPT:
                if (adopt.getAsBoolean()) show.run();
                return;
            case CLOSE:
                close.run();
                return;
            case GONE:
                return;
        }
    }

    /** The decision on {@code handle}, held for the switch begun at {@code token}; the fence lets go of it. */
    synchronized Claim take(int token, long handle) {
        if (held != handle) return Claim.GONE;
        held = 0;
        return token == epoch ? Claim.ADOPT : Claim.CLOSE;
    }
}
