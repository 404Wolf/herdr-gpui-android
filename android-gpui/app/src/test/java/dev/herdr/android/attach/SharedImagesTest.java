package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** A share waiting for its confirmation: only its own files, and a refusal said once. */
public final class SharedImagesTest {
    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    @Test public void aConfirmationTakesOnlyTheFilesOfItsOwnShare() throws Exception {
        File a = tmp.newFile("a.bin");
        File b = tmp.newFile("b.bin");
        SharedImages.discard();
        SharedImages.offer(new ArrayList<>(Arrays.asList(a)), 0, 100);
        int older = SharedImages.generation();
        SharedImages.offer(new ArrayList<>(Arrays.asList(b)), 0, 200);
        // The older dialog's Attach finds a newer share: it takes nothing and leaves B waiting.
        assertTrue(SharedImages.take(300, older).isEmpty());
        assertTrue(SharedImages.waiting(300));
        assertEquals(Arrays.asList(b), SharedImages.take(300, SharedImages.generation()));
        b.delete();
    }

    @Test public void aRefusalNoticeIsTakenOnceWhenNothingWaits() {
        SharedImages.discard();
        SharedImages.offer(new ArrayList<File>(), 2, 10);
        assertTrue(SharedImages.takeNotice(10).contains("2 shared items could not be used"));
        assertEquals(null, SharedImages.takeNotice(10));
    }
}
