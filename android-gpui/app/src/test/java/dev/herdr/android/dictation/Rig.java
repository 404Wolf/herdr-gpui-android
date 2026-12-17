package dev.herdr.android.dictation;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * A real {@link ServerDictationEngine} on its own main thread, with the scripted microphone,
 * an optional fake desktop ({@code behaviour}, null = unreachable) and an optional phone
 * recognizer ({@code phone}, null = none).
 */
public final class Rig implements java.io.Closeable {
    /** The engine's waits, short enough for a test on the wall clock. */
    static final ServerDictationEngine.Timeouts TIMEOUTS =
            new ServerDictationEngine.Timeouts(800, 500, 2500, 1500);

    public final ScriptedMic mic = new ScriptedMic();
    public final FakeRecognizer phone;
    public final FakeServer server;
    public final DictationEngine engine;
    public final List<String> log = Collections.synchronizedList(new ArrayList<>());
    private final ScheduledExecutorService main = Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    final ClipStore store;

    public Rig(File dir, Behaviour behaviour, FakeRecognizer phone) throws IOException {
        this.phone = phone;
        server = behaviour == null ? null : new FakeServer(behaviour);
        URI uri = server == null ? FakeServer.closedPort() : server.uri();
        store = new ClipStore(new File(dir, "pending"));
        PendingDictations pending = new PendingDictations(store, (clip, audio) -> {
            throw new IOException("the courier is not under test");
        }, worker, main::execute);
        if (phone != null) phone.mic = mic;
        engine = new ServerDictationEngine(uri, pending, new TestMain(main), mic, () -> true,
                phone == null ? null : phone::start, TIMEOUTS, log::add);
    }

    /** Recordings saved for the desktop (waiting, not transcribed). */
    public int waitingClips() {
        return store.untranscribed().size();
    }

    /**
     * Runs {@code work} on the engine's main thread and waits for it: a barrier, bounded
     * only against a hang (a loaded host can keep the main thread from running for seconds;
     * a 10 s bound once failed a passing test).
     */
    public <T> T onMain(Callable<T> work) throws Exception {
        return main.submit(work).get(ON_MAIN_BOUND_S, TimeUnit.SECONDS);
    }

    public void onMain(Runnable work) throws Exception {
        main.submit(work).get(ON_MAIN_BOUND_S, TimeUnit.SECONDS);
    }

    /** How long {@link #onMain} waits before calling the main thread hung. */
    static final long ON_MAIN_BOUND_S = 120;

    /** Waits until everything already posted to the main thread has run, {@code ms} from now. */
    public void settle(long ms) throws Exception {
        Thread.sleep(ms);
        onMain(() -> { });
    }

    @Override public void close() throws IOException {
        if (server != null) server.close();
        main.shutdownNow();
        worker.shutdownNow();
    }
}
