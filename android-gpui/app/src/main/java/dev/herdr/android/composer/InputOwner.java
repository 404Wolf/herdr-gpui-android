package dev.herdr.android.composer;

/**
 * Who a gesture typed for, read once when it is made (a key, Send, Enter, a held message's
 * Send here) and carried to the write: nothing read later (a pane picked or attached since, a
 * link that fell in doubt and came back) can take it. One kind per transport, since each binds
 * input differently:
 *
 * <ul>
 *   <li>{@link Kind#CORE}: a Herdr pane on the core's attach {@link #attach} (0: the pane was
 *       not the attached one), in the session's input epoch {@link #epoch}. The native side
 *       writes it only while both still hold, under the lock its write takes.
 *   <li>{@link Kind#SHELL}: a raw SSH shell, bound by its connection alone.
 *   <li>{@link Kind#COMPANION}: the companion's one pane, bound by its connection.
 * </ul>
 */
public final class InputOwner {
    public enum Kind { CORE, SHELL, COMPANION }

    public final Kind kind;
    /** The saved profile and the revision of it that opened the connection. */
    public final String host, revision;
    /** The connection (its generation) and, for the core, its native session. */
    public final long generation, handle;
    /** The pane typed for; "" for a raw shell. */
    public final String pane;
    /** The core's attach of {@link #pane} at the gesture, 0 when it was not the attached one. */
    public final long attach;
    /** The core session's input epoch at the gesture. */
    public final long epoch;

    private InputOwner(Kind kind, String host, String revision, long generation, long handle, String pane,
            long attach, long epoch) {
        this.kind = kind;
        this.host = host == null ? "" : host;
        this.revision = revision == null ? "" : revision;
        this.generation = generation;
        this.handle = handle;
        this.pane = pane == null ? "" : pane;
        this.attach = attach;
        this.epoch = epoch;
    }

    /** A Herdr pane on the core: {@code attach} 0 or {@code epoch} below 0 is not writable now. */
    public static InputOwner core(String host, String revision, long generation, long handle, String pane,
            long attach, long epoch) {
        boolean writable = attach > 0 && epoch >= 0 && handle > 0 && pane != null && !pane.isEmpty();
        return new InputOwner(Kind.CORE, host, revision, generation, handle, pane, writable ? attach : 0,
                writable ? epoch : 0);
    }

    /**
     * The core pane {@code pane} as a gesture finds it on screen: its attach and input epoch only
     * when it is the pane the core attached ({@code corePane}) with no pick waiting
     * ({@code pick}), the session ready, painted and its link's input open; else not writable,
     * and {@code epoch} (the session's, -1 while closed) is never read.
     */
    public static InputOwner onScreen(String host, String revision, long generation, long handle, String pane,
            String corePane, PanePick pick, boolean ready, boolean painted, long attach, boolean inputOpen,
            java.util.function.LongSupplier epoch) {
        boolean attached = ready && painted && attach > 0 && inputOpen && !pick.waiting() && pane != null
                && pane.equals(corePane);
        return core(host, revision, generation, handle, pane, attach, attached ? epoch.getAsLong() : -1);
    }

    public static InputOwner shell(String host, String revision, long generation) {
        return new InputOwner(Kind.SHELL, host, revision, generation, 0, "", 0, 0);
    }

    public static InputOwner companion(String host, String revision, long generation, String pane) {
        return new InputOwner(Kind.COMPANION, host, revision, generation, 0, pane, 0, 0);
    }

    /** Whether live input may be written for it: a core pane that was attached, or a connection. */
    public boolean writable() {
        return kind != Kind.CORE || attach > 0;
    }

    /**
     * Whether it is still the connection {@code generation} of {@code host} at {@code revision}
     * (and, for the core, its session {@code handle}): the Java side's check before anything is
     * queued; the native side checks the attach and the epoch at the write.
     */
    public boolean matches(String host, String revision, long generation, long handle) {
        return this.host.equals(host == null ? "" : host) && this.revision.equals(revision == null ? "" : revision)
                && this.generation == generation && (kind != Kind.CORE || this.handle == handle);
    }

    /** Whether a message for its pane may be held through a link to {@code host}. */
    public boolean sameComputer(String host) {
        return this.host.equals(host == null ? "" : host);
    }
}
