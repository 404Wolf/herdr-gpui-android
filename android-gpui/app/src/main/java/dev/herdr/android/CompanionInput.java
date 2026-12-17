package dev.herdr.android;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

/**
 * Owned input over the companion, whose replies acknowledge each request on its own: the only
 * transport with an {@link InputOutcome.Kind#ACCEPTED}. A message is its text, then Enter, in one
 * turn. A request refused before it could apply ({@link Refused}), or invalid before it was
 * sent, wrote nothing; any other failure, or an answer that is not a plain yes, may have
 * applied. Enter never follows an uncertain text or a replaced connection: the text may then sit
 * unsent in the input box.
 */
final class CompanionInput {
    private CompanionInput() { }

    /** A request the companion refused before it could apply. */
    static final class Refused extends IOException {
        private static final long serialVersionUID = 1L;

        Refused(Throwable cause) {
            super("Refused before it applied", cause);
        }
    }

    /**
     * The companion's requests for the pane; each returns once its reply acknowledged it, and
     * throws when it did not (an answer that is not a plain yes, or none).
     */
    interface Requests {
        void text(String text) throws IOException;

        void keys(List<String> keys) throws IOException;

        /** Whether the connection is still the one on screen. */
        boolean current();
    }

    /** Writes {@code owned}'s command through {@code requests}: what the companion acknowledged. */
    static InputOutcome write(GpuiTerminalProtocol.Owned owned, Requests requests) {
        boolean message = "submit".equals(owned.type) || "compose".equals(owned.type);
        try {
            if (message || "text".equals(owned.type)) {
                if (owned.text == null) return InputOutcome.unwritten("refused");
                requests.text(owned.text);
            } else {
                // The companion knows no provider: Enter and a double Enter's send-now are Enter.
                requests.keys("keys".equals(owned.type) ? owned.keys : Collections.singletonList("enter"));
            }
        } catch (Refused | IllegalArgumentException refused) {
            // Refused before it applied, or invalid before it was sent.
            return InputOutcome.unwritten("refused");
        } catch (IOException uncertain) {
            return InputOutcome.UNSURE;
        }
        if (!message) return InputOutcome.ACCEPTED;
        if (!requests.current()) return InputOutcome.UNSURE;
        try {
            requests.keys(Collections.singletonList("enter"));
        } catch (IOException | IllegalArgumentException uncertain) {
            // The text went: whatever became of Enter, it may sit in the box or have been sent.
            return InputOutcome.UNSURE;
        }
        return InputOutcome.ACCEPTED;
    }
}
