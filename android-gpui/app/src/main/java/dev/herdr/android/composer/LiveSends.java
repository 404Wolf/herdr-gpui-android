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
    private final GiveBack giveBack;

    public LiveSends(GiveBack giveBack) {
        this.giveBack = giveBack;
    }

    /** {@code owner}'s message {@code text} is in the mailbox of {@code generation} now. */
    public synchronized void queued(long generation, SendOwner owner, String text) {
        if (waiting.size() == MAX) giveBack(waiting.removeFirst());
        waiting.addLast(new Sent(generation, owner.host, owner.pane, text));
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
        java.util.List<Sent> dropped = new java.util.ArrayList<>();
        synchronized (this) {
            for (Iterator<Sent> it = waiting.iterator(); it.hasNext(); ) {
                Sent sent = it.next();
                if (sent.generation > generation) continue;
                it.remove();
                dropped.add(sent);
            }
        }
        for (Sent sent : dropped) giveBack(sent);
    }

    /**
     * Retires the mailbox of {@code generation} for good (the connection stops, the window goes):
     * it is closed through {@code mailbox}, which discards its commands, and then every message
     * of it, or of an older generation, still waiting here goes back to its draft, before the
     * caller saves the drafts.
     */
    public void retire(long generation, Mailbox mailbox) {
        mailbox.deactivate(generation);
        drained(generation);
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
        if (sent != null) giveBack.unsent(sent.host, sent.pane, sent.text);
    }
}
