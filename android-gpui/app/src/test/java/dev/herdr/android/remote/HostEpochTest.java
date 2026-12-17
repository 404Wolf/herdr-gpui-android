package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** Review #22 finding 1: a reconnect begun for A must not adopt A after B was picked offline. */
public final class HostEpochTest {
    @Test public void anAttemptBegunBeforeAnotherPickIsStaleAndOneBegunAfterIsNot() {
        HostEpoch picks = new HostEpoch();
        int reconnectA = picks.now();
        assertFalse(picks.stale(reconnectA));
        // Wolf picks B offline while A is still connecting.
        picks.change();
        assertTrue("A's late success must be ignored", picks.stale(reconnectA));
        // The next attempt is for B, and it is current.
        int reconnectB = picks.now();
        assertFalse(picks.stale(reconnectB));
        // Each pick invalidates every attempt before it, however many.
        picks.change();
        picks.change();
        assertTrue(picks.stale(reconnectB));
    }

    private static final long SESSION = 42;

    /** The reviewer's ordering: the screen is left while the switch reads its credentials, then comes back. */
    @Test public void aSwitchFromBeforeTheScreenWasLeftOpensNothingAfterItComesBack() {
        HostEpoch fence = new HostEpoch();
        int pick = fence.now();
        // onPause, with no session open yet: nothing to close.
        assertEquals(0, fence.leave());
        // onResume; the worker goes on, and must not open a session.
        assertTrue("checked before the native open", fence.stale(pick));
        // Had it opened one regardless, the fence refuses it: the worker closes it.
        assertFalse(fence.hold(pick, SESSION));
        assertEquals(0, fence.leave());
    }

    /** Left while the session lands: pause closes it, and neither the worker nor the main thread touches it again. */
    @Test public void aSessionHeldWhenTheScreenIsLeftIsClosedByThePauseAndNeverAdopted() {
        HostEpoch fence = new HostEpoch();
        int pick = fence.now();
        assertTrue(fence.hold(pick, SESSION));
        assertEquals("pause takes it to close", SESSION, fence.leave());
        List<String> focused = new ArrayList<>();
        assertFalse("no focus after leaving", fence.whileCurrent(pick, () -> focused.add("focus")));
        assertTrue(focused.isEmpty());
        // The main thread's decision, posted before the pause and run after the resume.
        assertEquals(HostEpoch.Claim.GONE, fence.take(pick, SESSION));
    }

    /** On screen throughout: the session is focused and adopted, once. */
    @Test public void aSwitchOnScreenThroughoutIsAdoptedOnce() {
        HostEpoch fence = new HostEpoch();
        int pick = fence.now();
        assertTrue(fence.hold(pick, SESSION));
        List<String> focused = new ArrayList<>();
        assertTrue(fence.whileCurrent(pick, () -> focused.add("focus")));
        assertEquals(List.of("focus"), focused);
        assertEquals(HostEpoch.Claim.ADOPT, fence.take(pick, SESSION));
        // Adopted: leaving now closes the link's own session, not this fence's.
        assertEquals(0, fence.leave());
    }

    /** Another computer picked while it lands: the main thread closes it. */
    @Test public void aSwitchOvertakenByAnotherPickIsClosedByItsDecision() {
        HostEpoch fence = new HostEpoch();
        int pick = fence.now();
        assertTrue(fence.hold(pick, SESSION));
        fence.change();
        assertFalse(fence.whileCurrent(pick, () -> { }));
        assertEquals(HostEpoch.Claim.CLOSE, fence.take(pick, SESSION));
        assertEquals("let go of", 0, fence.leave());
    }
}
