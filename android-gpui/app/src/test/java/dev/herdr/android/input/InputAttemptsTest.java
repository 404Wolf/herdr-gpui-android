package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Each owned input someone waits on is settled exactly once, and never written once settled. */
public final class InputAttemptsTest {
    private final InputAttempts attempts = new InputAttempts();
    private final List<String> heard = new ArrayList<>();

    private void expect(String attempt, long at) {
        attempts.expect(attempt, at, outcome -> heard.add(attempt + ":" + outcome.kind + ":" + outcome.why));
    }

    @Test public void anAnswerSettlesOnlyItsOwnAttemptAndOnlyOnce() {
        expect("a", 0);
        expect("b", 0);
        assertTrue(attempts.take("a", 1));
        assertTrue(attempts.settle("a", InputOutcome.REACHED));
        assertFalse("a late second answer", attempts.settle("a", InputOutcome.UNSURE));
        assertEquals(List.of("a:REACHED:"), heard);
        assertTrue(attempts.waiting());
    }

    @Test public void oneNeverTakenWasDroppedWithItsQueueAndIsNeverWrittenAfter() {
        expect("a", 0);
        attempts.expire(InputAttempts.TAKE_MS - 1);
        assertTrue(heard.isEmpty());
        attempts.expire(InputAttempts.TAKE_MS);
        assertEquals(List.of("a:UNWRITTEN:retired"), heard);
        assertFalse("the pump must not write it late", attempts.take("a", InputAttempts.TAKE_MS + 1));
        assertFalse(attempts.waiting());
    }

    @Test public void oneTakenAndNeverAnsweredMayHaveBeenWritten() {
        expect("a", 0);
        assertTrue(attempts.take("a", 5));
        attempts.expire(InputAttempts.TAKE_MS + 5);
        assertTrue("taken: not dropped", heard.isEmpty());
        attempts.expire(InputAttempts.ANSWER_MS + 5);
        assertEquals(List.of("a:UNSURE:"), heard);
        assertFalse("a late answer settles nothing", attempts.settle("a", InputOutcome.REACHED));
    }

    @Test public void anAttemptIsTakenOnceAndAForgottenOneIsNeverTold() {
        expect("a", 0);
        assertTrue(attempts.take("a", 1));
        assertFalse(attempts.take("a", 2));
        assertFalse("unknown", attempts.take("z", 2));
        expect("b", 0);
        attempts.forget("b");
        attempts.expire(InputAttempts.ANSWER_MS * 2);
        assertEquals(List.of("a:UNSURE:"), heard);
    }
}
