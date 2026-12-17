package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** The file page's walk: Back returns to the folder an entry was opened from (t2kg 11-23). */
public final class FileTrailTest {
    @Test public void backReturnsThroughTheFoldersWalkedNewestFirst() {
        FileTrail<String> trail = new FileTrail<>();
        trail.enter("/w at row 0");
        trail.enter("/w/docs at row 12");
        assertEquals("/w/docs at row 12", trail.back());
        assertEquals("/w at row 0", trail.back());
        assertNull("back where the walk began: Back closes the page", trail.back());
    }

    @Test public void aFreshOpenForgetsTheWalk() {
        FileTrail<String> trail = new FileTrail<>();
        trail.enter("/w");
        trail.enter("/w/docs");
        trail.clear();
        assertNull(trail.back());
        trail.enter("/other");
        assertEquals("/other", trail.back());
        assertNull(trail.back());
    }

    @Test public void aDeepWalkKeepsItsNewestSteps() {
        FileTrail<Integer> trail = new FileTrail<>();
        // 32 steps are kept: 37 entries walk back to the sixth.
        for (int depth = 0; depth < 37; depth++) trail.enter(depth);
        for (int depth = 36; depth >= 5; depth--) assertEquals(Integer.valueOf(depth), trail.back());
        assertNull("the five oldest were dropped", trail.back());
    }
}
