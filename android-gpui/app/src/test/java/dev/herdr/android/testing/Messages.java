package dev.herdr.android;

import java.util.List;
import java.util.UUID;

/** Held messages for tests: typed at a given time, added to a pane of {@link Targets#pane}. */
final class Messages {
    private Messages() { }

    /** Typed at wall time {@code wallMs}, on this boot (elapsed = wall, boot 1). */
    static Outbox.Composed at(long wallMs) {
        return new Outbox.Composed(wallMs, wallMs, 1);
    }

    static Outbox.Message add(OutboxCourier courier, String host, String pane, String text) {
        return courier.add(UUID.randomUUID().toString(), Targets.pane(host, pane), text, at(System.currentTimeMillis()));
    }

    static Outbox.Message add(Outbox outbox, String host, String pane, String text, long now) {
        return outbox.add(UUID.randomUUID().toString(), Targets.pane(host, pane), text, at(now));
    }

    /** What the queue shows for that pane. */
    static List<Outbox.Message> shown(Outbox outbox, String host, String pane) {
        return outbox.shown(Machines.of(host), host, pane);
    }
}
