package dev.herdr.android.composer;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Iterator;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The live-only composer messages queued for a core pane and not yet written. Each is the text of
 * a draft that was cleared when it was queued, so exactly one end settles it: written (the native
 * write path took it for its owner's pane and attach), or given back to its own pane's draft
 * (refused there as stale, dropped with the mailbox, or lost with the link).
 *
 * <p>{@link #queued} runs under the same lock as the mailbox enqueue, and {@link #take} with
 * {@link #drained} under the same lock as the mailbox take, so an entry is never judged dropped
 * while its command still waits in the mailbox.
 */
public final class LiveSends {
    /** Puts {@code text} back at the end of the draft of {@code pane} on {@code host}. */
    public interface GiveBack {
        void unsent(String host, String pane, String text);
    }

    /** The mailbox's side of a retirement: closes it, discarding what it held. */
    public interface Mailbox {
        void deactivate(long generation);
    }

    /** The native write of {@code raw}, for {@code terminal} as the caller shows it: its reply JSON. */
    public interface Write {
        String input(String terminal, String raw) throws IOException;
    }

    /** One queued message. */
    public static final class Sent {
        final long generation;
        final String host, pane, text;

        Sent(long generation, String host, String pane, String text) {
            this.generation = generation;
            this.host = host;
            this.pane = pane;
            this.text = text;
        }
    }

    /** The mailbox holds at most this many commands, so no more can wait here. */
    private static final int MAX = 64;
    private final ArrayDeque<Sent> waiting = new ArrayDeque<>();
    /**
     * Messages given back and not yet applied to their drafts. Whichever {@link #apply} on the
     * main thread comes first takes them, each once: a retirement or the window going applies
     * them before the drafts are saved, and a later posted {@link #apply} finds nothing left.
     */
    private final ArrayDeque<Sent> returned = new ArrayDeque<>();
    /** Asks for {@link #apply} on the main thread: at once when already there, else posted. */
    private final Runnable wake;

    public LiveSends(Runnable wake) {
        this.wake = wake;
    }

    /**
     * Applies every message given back and not yet applied, oldest first, each exactly once.
     * Whether there was any.
     */
    public boolean apply(GiveBack to) {
        java.util.List<Sent> now;
        synchronized (this) {
            now = new java.util.ArrayList<>(returned);
            returned.clear();
        }
        for (Sent sent : now) to.unsent(sent.host, sent.pane, sent.text);
        return !now.isEmpty();
    }

    /** {@code owner}'s message {@code text} is in the mailbox of {@code generation} now. */
    public void queued(long generation, SendOwner owner, String text) {
        Sent oldest = null;
        synchronized (this) {
            if (waiting.size() == MAX) oldest = waiting.removeFirst();
            waiting.addLast(new Sent(generation, owner.host, owner.pane, text));
        }
        giveBack(oldest);
    }

    /**
     * The pump took an owned message ({@code ownerPane}, {@code text}) from the mailbox of
     * {@code generation}: the oldest of that generation, which nothing else settles now. Null
     * for any other command.
     */
    public synchronized Sent take(long generation, String ownerPane, String text) {
        if (ownerPane == null || text == null) return null;
        for (Iterator<Sent> it = waiting.iterator(); it.hasNext(); ) {
            Sent sent = it.next();
            if (sent.generation != generation) continue;
            if (!sent.pane.equals(ownerPane) || !sent.text.equals(text)) return null;
            it.remove();
            return sent;
        }
        return null;
    }

    /**
     * The mailbox of {@code generation} is empty (or gone): whatever of it, or of an older
     * generation, is still waiting here was dropped unwritten, and goes back to its draft.
     */
    public void drained(long generation) {
        if (drop(generation)) wake.run();
    }

    /** Moves what of {@code generation} or older still waits to {@link #returned}: whether any. */
    private synchronized boolean drop(long generation) {
        boolean any = false;
        for (Iterator<Sent> it = waiting.iterator(); it.hasNext(); ) {
            Sent sent = it.next();
            if (sent.generation > generation) continue;
            it.remove();
            returned.addLast(sent);
            any = true;
        }
        return any;
    }

    /**
     * Retires the mailbox of {@code generation} for good (the connection stops, the window goes):
     * it is closed through {@code mailbox}, which discards its commands, and every message of it,
     * or of an older generation, still waiting here goes back. Then {@link #apply} is asked for
     * even when nothing was waiting: a message a worker gave back, whose posted apply has not run
     * yet, is applied by a retirement on the main thread before the caller saves the drafts.
     */
    public void retire(long generation, Mailbox mailbox) {
        mailbox.deactivate(generation);
        drop(generation);
        wake.run();
    }

    /**
     * Writes {@code raw}, taken from the mailbox as {@code taken} (null when it is no queued
     * message), through {@code write}, if the link's input is {@code open}; if not, nothing is
     * written and the message goes back. An owned command ({@code ownerPane} not null) is written
     * for its owner's pane, not the one the caller shows: native decides once, and a stale one
     * is refused, its message given back. Native admits a message whole or not at all, so a
     * refusal or a {@code queued:false} means none of it was typed. True when it was written;
     * false when refused. A failed write gives the message back and throws: the link fails as
     * before.
     */
    public boolean write(Sent taken, boolean open, String ownerPane, String shownPane, String raw, Write write)
            throws IOException {
        if (!open) {
            giveBack(taken);
            return false;
        }
        JSONObject reply;
        try {
            reply = new JSONObject(write.input(ownerPane != null ? ownerPane : shownPane, raw));
        } catch (IOException | JSONException | RuntimeException failed) {
            if (taken != null) giveBack(taken);
            throw failed instanceof IOException ? (IOException) failed : new IOException("Input was not queued", failed);
        }
        if (ownerPane != null && "stale".equals(reply.optString("why"))) {
            if (taken != null) giveBack(taken);
            return false;
        }
        if (reply.optBoolean("queued", false)) return true;
        if (taken != null) giveBack(taken);
        throw new IOException("Input was not queued");
    }

    /** {@code sent} (taken, then refused before its write) goes back to its draft; null is nothing. */
    public void giveBack(Sent sent) {
        if (sent == null) return;
        synchronized (this) {
            returned.addLast(sent);
        }
        wake.run();
    }
}
