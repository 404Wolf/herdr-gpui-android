package dev.herdr.android;

import dev.herdr.android.composer.InputOwner;

/** Input owners for tests: who a tap types for. */
final class Owners {
    private Owners() { }

    /** A tap on the companion's pane t1 of computer hostA. */
    static final InputOwner TAP = InputOwner.companion("hostA", "rev1", 1, "t1");

    /** A tap on core pane {@code pane}, attach {@code attach}, in input epoch {@code epoch}. */
    static InputOwner core(String pane, long attach, long epoch) {
        return InputOwner.core("hostA", "rev1", 1, 7, pane, attach, epoch);
    }
}
