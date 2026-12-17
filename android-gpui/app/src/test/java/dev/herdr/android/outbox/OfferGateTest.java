package dev.herdr.android;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** A held message is typed only into the pane, session and attach its Send was tapped over. */
public final class OfferGateTest {
    @Test public void aSendShownOverOneAttachNeverTypesIntoItsReplacement() {
        assertTrue(OfferGate.mayType(41, 41, true, false));
        assertFalse("the holder died and the pane reattached", OfferGate.mayType(41, 42, true, false));
        assertFalse("the file page covers the terminal", OfferGate.mayType(41, 41, true, true));
        assertFalse("not live", OfferGate.mayType(41, 41, false, false));
        assertFalse("no attach", OfferGate.mayType(0, 0, true, false));
    }

    @Test public void aSendTypesOnlyIntoThePaneAndAttachItWasTappedOver() {
        OfferGate.Tap tap = new OfferGate.Tap("t1", 7, 41);
        assertTrue(OfferGate.mayType(tap, "t1", 7, 41, true, false));
        assertFalse("switched to t2 while the outbox saved", OfferGate.mayType(tap, "t2", 7, 42, true, false));
        assertFalse("same pane, reattached", OfferGate.mayType(tap, "t1", 7, 42, true, false));
        assertFalse("another session", OfferGate.mayType(tap, "t1", 8, 41, true, false));
    }
}
