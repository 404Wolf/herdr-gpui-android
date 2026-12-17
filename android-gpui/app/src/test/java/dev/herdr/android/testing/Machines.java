package dev.herdr.android;

/**
 * Proven machines for tests. {@link #of} gives a distinct, valid key per host name; {@link #MACRO}
 * has the shape of a real core id and SSH host key (the Fold's "Macro" computer).
 */
final class Machines {
    static final MachineKey MACRO = MachineKey.of("024fdee722d4c37364d1c785e88f40b8",
            "SHA256:A0pfzyx/dGvoAHppqp0uwgQl7Ek3agUSrijJC7/n8zQ");

    private Machines() { }

    /** The machine behind host {@code host}: core "core-host", host key "SHA256:key-host". */
    static MachineKey of(String host) {
        return MachineKey.of("core-" + host, "SHA256:key-" + host);
    }
}
