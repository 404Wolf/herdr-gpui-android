package dev.herdr.android;

/**
 * Where held messages go, for tests. {@link #pane} is the common case: profile {@code host} on
 * {@link Machines#of}, session "default". {@link #on} builds any other target, starting from the
 * same defaults; set only what the test is about.
 */
final class Targets {
    private Targets() { }

    /** Pane {@code pane} of profile {@code host} ("computer host"), session "default", label = pane. */
    static Outbox.Target pane(String host, String pane) {
        return on(Machines.of(host)).profile(host, "computer " + host).pane(pane).label(pane).build();
    }

    /** The same pane, live on screen. */
    static Outbox.Live live(String host, String pane) {
        return new Outbox.Live(Machines.of(host), host, pane, null);
    }

    /**
     * Pane {@code pane} of profile {@code profile} ("computer profile") on {@code machine}, in
     * Herdr session {@code session}, the terminal created at 7.
     */
    static Outbox.Target of(MachineKey machine, String profile, String session, String pane) {
        return on(machine).profile(profile, "computer " + profile).session(session).pane(pane).created(7L).build();
    }

    static Builder on(MachineKey machine) {
        return new Builder(machine);
    }

    static final class Builder {
        private final MachineKey machine;
        private String profileId = "p";
        private String profileName = "computer p";
        private String session = "default";
        private String address = "";
        private Long createdMs;
        private String label = "";
        private String status = "";

        private Builder(MachineKey machine) {
            this.machine = machine;
        }

        Builder profile(String id, String name) {
            profileId = id;
            profileName = name;
            return this;
        }

        Builder session(String session) {
            this.session = session;
            return this;
        }

        Builder pane(String address) {
            this.address = address;
            return this;
        }

        Builder created(Long createdMs) {
            this.createdMs = createdMs;
            return this;
        }

        Builder label(String label) {
            this.label = label;
            return this;
        }

        Builder status(String status) {
            this.status = status;
            return this;
        }

        Outbox.Target build() {
            return new Outbox.Target(machine, profileId, profileName, session, address, createdMs, label, status);
        }
    }
}
