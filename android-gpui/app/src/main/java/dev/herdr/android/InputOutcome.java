package dev.herdr.android;

/**
 * What one owned input's write did, as its transport reports it at the write, never as a
 * queue's admission:
 *
 * <ul>
 *   <li>{@link Kind#ACCEPTED}: the far end acknowledged this input itself (the companion's
 *       replies; herdr-core acknowledges no input on its own).
 *   <li>{@link Kind#REACHED}: every byte left for its target and, for the core, herdr-core read
 *       them (a ping after them came back). The normal success of a core or shell send: the
 *       core may still drop a retired viewer's input, a limit only an upstream ack could lift.
 *   <li>{@link Kind#UNWRITTEN}: definitely nothing was written ({@link #why}).
 *   <li>{@link Kind#UNSURE}: some or all of it may have been written.
 * </ul>
 */
final class InputOutcome {
    enum Kind { ACCEPTED, REACHED, UNWRITTEN, UNSURE }

    static final InputOutcome ACCEPTED = new InputOutcome(Kind.ACCEPTED, "");
    static final InputOutcome REACHED = new InputOutcome(Kind.REACHED, "");
    static final InputOutcome UNSURE = new InputOutcome(Kind.UNSURE, "");

    final Kind kind;
    /** Why nothing was written: "stale", "closed", "busy", "full", "retired" or "refused". */
    final String why;

    private InputOutcome(Kind kind, String why) {
        this.kind = kind;
        this.why = why == null ? "" : why;
    }

    static InputOutcome unwritten(String why) {
        return new InputOutcome(Kind.UNWRITTEN, why);
    }

    /**
     * The native writer's word ({@code remote::outcomes}, {@code shell::outcomes}): written is
     * {@link Kind#REACHED}; anything this build does not know may have been written.
     */
    static InputOutcome ofNative(String word, String why) {
        if ("written".equals(word)) return REACHED;
        if ("unwritten".equals(word)) return unwritten(why);
        return UNSURE;
    }

    /** It went: the draft or message it carried may be cleared (to the recently-sent trace). */
    boolean sent() {
        return kind == Kind.ACCEPTED || kind == Kind.REACHED;
    }

    /** As the outbox records a held message's write. */
    Outbox.Outcome forOutbox() {
        if (sent()) return Outbox.Outcome.WRITTEN;
        return kind == Kind.UNWRITTEN ? Outbox.Outcome.UNWRITTEN : Outbox.Outcome.UNSURE;
    }

    /** Words for a note: why nothing was written. */
    String notSentWords() {
        switch (why) {
            case "stale": return "Not sent: another pane is attached now";
            case "closed": return "Not sent: the link fell in doubt before it was written";
            case "busy": case "full": return "Not sent: the input queue was full";
            case "retired": return "Not sent: the connection was replaced first";
            default: return "Not sent";
        }
    }
}
