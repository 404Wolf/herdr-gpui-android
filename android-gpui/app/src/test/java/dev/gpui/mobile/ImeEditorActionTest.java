package dev.gpui.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import android.view.inputmethod.EditorInfo;
import org.junit.Test;

/** Only an explicit submit action of the IME turns its text into terminal input (was tests/run-ime.sh). */
public final class ImeEditorActionTest {
    @Test public void onlyTheSubmitActionsSubmitAcrossEveryActionNearTheDefinedOnes() {
        for (int action = -1024; action <= 1024; action++) {
            boolean expected = action == EditorInfo.IME_ACTION_UNSPECIFIED
                    || action == EditorInfo.IME_ACTION_NONE || action == EditorInfo.IME_ACTION_GO
                    || action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_SEND;
            assertEquals("action " + action, expected, ImeEditorAction.submits(action));
        }
    }

    @Test public void extremesAndAFlaggedSendNeverSubmit() {
        for (int action : new int[] {Integer.MIN_VALUE, Integer.MAX_VALUE,
                EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_SEND}) {
            assertFalse("action " + action, ImeEditorAction.submits(action));
        }
    }
}
