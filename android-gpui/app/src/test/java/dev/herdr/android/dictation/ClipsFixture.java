package dev.herdr.android.dictation;

import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.FakeClock;
import dev.herdr.android.testing.FakeScheduler;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * A real {@link ClipStore} and {@link PendingDictations} over one directory, for tests outside
 * this package that hold and release saved clips (the clear's recovery). Uploads always answer
 * "speech"; delayed courier work never runs, as its clock never moves.
 */
public final class ClipsFixture {
    final ClipStore store;
    final PendingDictations pending;

    public ClipsFixture(File root) {
        store = new ClipStore(root);
        pending = new PendingDictations(store, (clip, audio) -> "speech", new FakeScheduler(new FakeClock(0)),
                Runnable::run);
    }

    /** Records and keeps a short clip; its id. */
    public String record() {
        ClipStore.Recording recording = store.record("A", 1);
        assertTrue(recording.write(new byte[32], 32));
        return recording.keep().id;
    }

    public boolean hold(List<String> ids) {
        return pending.hold(ids);
    }

    public boolean release(List<String> ids) {
        return pending.release(ids);
    }

    /** Every clip waiting for or parked from the courier. */
    public List<String> loose() {
        List<String> ids = new ArrayList<>();
        for (PendingClip c : pending.waiting()) ids.add(c.id);
        for (PendingClip c : pending.parked()) ids.add(c.id);
        return ids;
    }

    public boolean held(String id) {
        return store.isHeld(id);
    }

    public boolean audio(String id) {
        return store.audio(id).isFile();
    }
}
