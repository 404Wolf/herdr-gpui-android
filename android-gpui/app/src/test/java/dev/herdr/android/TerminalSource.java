package dev.herdr.android;

import dev.herdr.android.testing.SourceText;

/**
 * The terminal screen's source, for the pins that other open work owns (panel, bar layout).
 * Use {@link SourceText} in new code; this goes when those pins move to it.
 */
final class TerminalSource {
    private TerminalSource() {}

    static String text() {
        return SourceText.terminal();
    }

    static String rail() {
        return SourceText.of("RailController");
    }
}
