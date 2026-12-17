package dev.herdr.android;

import dev.herdr.android.composer.EnterTwice;
import dev.herdr.android.composer.PaneProvider;
import java.io.IOException;
import java.util.Map;
import org.json.JSONException;

/**
 * What a connection's pump does with one mailbox command, whatever carries it: a raw shell, the
 * companion or a core session ({@link Transport}). The mailbox is the one write order: each
 * command goes to its transport as it is taken, in turn. Owned input ({@code {"type":"owned"}})
 * names its target and the input epoch of its gesture, and its attempt, whose outcome settles in
 * {@link InputAttempts}; one settled before its turn (its wait ran out) is never written. A core
 * takes nothing untargeted: a key typed with no pane attached is refused, never sent to whatever
 * is attached later. Not thread-safe: one pump thread.
 */
final class InputPump {
    /** One connection's writer. */
    interface Transport {
        /** Whether it takes untargeted input: a raw shell and the companion have one target. */
        boolean takesPlain();

        /** Writes untargeted input; a failure fails the connection (it may have been written). */
        void writePlain(String raw) throws IOException;

        /**
         * Hands owned input to the writer, in turn: its outcome now, or null when the writer
         * answers it later through {@link #answered}.
         */
        InputOutcome writeOwned(GpuiTerminalProtocol.Owned owned) throws IOException;

        /** The outcomes its writer answered since the last call, by attempt. */
        Map<String, InputOutcome> answered() throws IOException;
    }

    /** What the pump's caller does after a command. */
    enum Step {
        /** Nothing was taken. */
        IDLE,
        /** A close: the connection ends. */
        CLOSE,
        /** Input went to the writer: echo is due. */
        TYPED,
        /** Input nobody waits on was refused: say so (a key means what the screen showed). */
        REFUSED,
        /** Input someone waits on was settled already, or refused: its owner was told. */
        SETTLED
    }

    /** The pane's agent and its status, for a double Enter. */
    interface Panes {
        PaneProvider provider(String pane);

        String status(String pane);
    }

    /** How long a double Enter's send-now intent holds, from the second Enter. */
    static final long SEND_NOW_WITHIN_MS = 5_000;

    private final InputAttempts attempts;
    private final EnterTwice enterTwice;
    private long enters;

    InputPump(InputAttempts attempts, EnterTwice enterTwice) {
        this.attempts = attempts;
        this.enterTwice = enterTwice;
    }

    /** Settles what {@code transport}'s writer answered. */
    void drain(Transport transport) throws IOException {
        for (Map.Entry<String, InputOutcome> answer : transport.answered().entrySet()) {
            attempts.settle(answer.getKey(), answer.getValue());
        }
    }

    /**
     * One mailbox command {@code raw} (null: none) for {@code transport}, taken at {@code nowMs}
     * by session {@code handle} (0: none). {@code window}: a double Enter's window (0: off).
     */
    Step take(String raw, Transport transport, long handle, long nowMs, long window, Panes panes)
            throws IOException {
        if (raw == null) return Step.IDLE;
        GpuiTerminalProtocol.Owned owned;
        try {
            owned = GpuiTerminalProtocol.owned(raw);
        } catch (JSONException invalid) {
            throw new IOException("Invalid input command", invalid);
        }
        if (owned == null) return plain(raw, transport);
        if (!owned.attempt.isEmpty() && !attempts.take(owned.attempt, nowMs)) return Step.SETTLED;
        boolean enter = owned.enter();
        if (!enter) enterTwice.other();
        GpuiTerminalProtocol.Owned writing = enter ? enter(owned, handle, nowMs, window, panes) : owned;
        InputOutcome now;
        try {
            now = transport.writeOwned(writing);
        } catch (IOException | RuntimeException failure) {
            if (!writing.attempt.isEmpty()) attempts.settle(writing.attempt, InputOutcome.UNSURE);
            throw failure;
        }
        if (now == null) return Step.TYPED;
        if (!writing.attempt.isEmpty()) attempts.settle(writing.attempt, now);
        if (owned.attempt.isEmpty()) return now.sent() ? Step.TYPED : Step.REFUSED;
        return Step.SETTLED;
    }

    private Step plain(String raw, Transport transport) throws IOException {
        String type;
        try {
            type = new org.json.JSONObject(raw).optString("type", "");
        } catch (JSONException invalid) {
            throw new IOException("Invalid input command", invalid);
        }
        if ("close".equals(type)) return Step.CLOSE;
        enterTwice.other();
        if (!transport.takesPlain()) return Step.REFUSED;
        transport.writePlain(raw);
        return Step.TYPED;
    }

    /**
     * An Enter on its owner's attach: the second of two within {@code window} becomes the pane's
     * send-now (its agent's key while it works, else its submit key, decided at the write). It
     * counts once its writer took it; an outcome that says it was not written undoes that, so
     * a refused or stale Enter never makes the next one a send-now. What is written for it,
     * under an attempt of its own when nobody waits on it.
     */
    private GpuiTerminalProtocol.Owned enter(GpuiTerminalProtocol.Owned owned, long handle, long nowMs, long window,
            Panes panes) throws IOException {
        String key = handle + "/" + owned.attach;
        PaneProvider provider = panes.provider(owned.pane);
        String status = panes.status(owned.pane);
        String sendNow = enterTwice.press(key, nowMs, window, provider, status);
        String attempt = owned.attempt.isEmpty() ? "enter-" + handle + "-" + (++enters) : owned.attempt;
        try {
            String command = sendNow == null ? owned.command
                    : GpuiTerminalProtocol.sendNowCommand(provider.name.wire, SEND_NOW_WITHIN_MS, false);
            GpuiTerminalProtocol.Owned writing = GpuiTerminalProtocol.owned(owned.with(command, attempt));
            if (owned.attempt.isEmpty()) {
                attempts.expect(attempt, nowMs, outcome -> {
                    if (!outcome.sent()) enterTwice.undo(key);
                });
                attempts.take(attempt, nowMs);
            }
            return writing;
        } catch (JSONException invalid) {
            throw new IOException("Invalid input command", invalid);
        }
    }
}
