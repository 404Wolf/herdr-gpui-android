package dev.herdr.android.composer;

/**
 * Enter twice in quick succession, with nothing typed between, sends what the agent queued
 * while it works at once: the second Enter becomes its send-now key ({@link PaneProvider}).
 * Both the composer's Enter button and a raw Enter count. The gesture belongs to one attach
 * (one stream of one pane on one connection): a reattach of the same pane starts it afresh.
 */
public final class EnterTwice {
    private String lastAttach = "";
    private long lastAt;

    /**
     * Something other than an Enter went in: the gesture starts again.
     */
    public synchronized void other() {
        lastAt = 0;
    }

    /**
     * An Enter on {@code attach} (any key naming one stream of one pane) at {@code now} ms,
     * within {@code window} ms of the one before (0: off), on a pane running {@code provider}
     * that reports {@code status}: the send-now key's name to press instead, or null when it is
     * an Enter like any other.
     */
    public synchronized String press(String attach, long now, long window, PaneProvider provider, String status) {
        boolean second = window > 0 && lastAt > 0 && now - lastAt <= window && attach.equals(lastAttach);
        String sendNow = second ? provider.sendNowWhile(status) : null;
        lastAttach = attach;
        lastAt = sendNow == null ? now : 0;
        return sendNow;
    }

    /**
     * The last Enter on {@code attach} was not written after all (refused, stale, or unknown):
     * it does not count, so the next Enter there is an Enter like any other.
     */
    public synchronized void undo(String attach) {
        if (attach.equals(lastAttach)) lastAt = 0;
    }
}
