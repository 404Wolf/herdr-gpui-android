package dev.herdr.android.dictation;




/** What the fake desktop does in a session. */
public final class Behaviour {
    String ready;
    long finalDelayMs;
    String errorOnAudio;
    boolean dropOnAudio;

    public static Behaviour fast(String ready) {
        Behaviour b = new Behaviour();
        b.ready = ready;
        return b;
    }

    public static Behaviour silent() {
        return new Behaviour();
    }

    public Behaviour finalAfter(long ms) {
        finalDelayMs = ms;
        return this;
    }

    java.util.concurrent.CountDownLatch finalGate;
    long finalGateSafetyMs;

    /**
     * The final waits for {@code gate}, not for a time: the test opens it once it has seen what
     * must come first (e.g. the phone's text), so load cannot reorder the two. After
     * {@code safetyMs} unopened, the final goes anyway and {@link FakeServer#gateTimedOut} says so.
     */
    public Behaviour finalWhen(java.util.concurrent.CountDownLatch gate, long safetyMs) {
        finalGate = gate;
        finalGateSafetyMs = safetyMs;
        return this;
    }

    public Behaviour errorOnAudio(String error) {
        errorOnAudio = error;
        return this;
    }

    public Behaviour dropOnAudio() {
        dropOnAudio = true;
        return this;
    }

    /** The desktop's answer to stop, instead of its words. */
    String finalJson;

    /** The desktop's "unverified_cuts" on its partial and final (a JSON list), or null. */
    String cuts;

    public Behaviour cuts(String list) {
        cuts = list;
        return this;
    }

    public Behaviour finalJson(String json) {
        finalJson = json;
        return this;
    }

    boolean finishing;

    /** After stop: {"type":"status","state":"finishing"} before the final. */
    public Behaviour finishing() {
        finishing = true;
        return this;
    }
}
