package dev.herdr.android;

/**
 * Send with an empty draft types the pane's held messages (Wolf 11-22), then presses the agent's
 * send-now key once ({@link dev.herdr.android.composer.PaneProvider#sendNowCommand}), so a busy
 * turn takes what it queued at once. The harnesses' own behaviour, read from their source and
 * binaries (not guessed):
 * <ul>
 *   <li>Codex (openai/codex tui chat_composer): Enter while a turn runs submits the message as a
 *       steer, taken in at once; Tab queues it; Enter on an empty prompt does nothing
 *       ({@code empty_enter_during_task_does_not_queue}). So typing each held message with Enter
 *       is Codex's own send-now; no extra key.
 *   <li>Claude Code 2.1.337: a message typed while it works is queued ("Queued · ctrl+enter to
 *       send now"); Enter on the empty prompt no longer sends it, Ctrl+Enter does.
 *   <li>Antigravity 1.5.21: a message entered while it works is queued ("alt+m to send
 *       immediately"); Alt+M sends it into the running turn.
 * </ul>
 */
final class HeldFlush {
    /** The most held messages one tap types. */
    static final int MAX = 20;
    /**
     * How long after the flush its send-now key may still go: past it the turn the messages
     * were queued for may have ended, and the key would act on whatever is there by then.
     */
    static final long SEND_NOW_WITHIN_NS = 2_000_000_000L;

    private HeldFlush() { }

    /**
     * The send-now key after a flush that typed {@code sent} messages into a pane of
     * {@code provider} reporting {@code status}, or null: only when something was typed and the
     * agent works (idle, the messages were submitted, not queued), and only for an agent that
     * has one (Codex steers each message by itself).
     */
    static String sendNowKey(dev.herdr.android.composer.PaneProvider provider, String status, int sent) {
        return sent > 0 ? provider.sendNowWhile(status) : null;
    }
}
