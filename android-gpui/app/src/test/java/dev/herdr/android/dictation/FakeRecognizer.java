package dev.herdr.android.dictation;

import java.io.ByteArrayOutputStream;

/**
 * The phone's recognizer: hears the audio, says {@code text} {@code finalDelayMs} after the
 * end of the audio, or fails at the end when {@code text} is null.
 */
public final class FakeRecognizer implements OnDeviceRecognizer {
    /** What the fake phone recognizer says as a final. */
    public static final String PHONE_WORDS = "words from the phone";

    final String text;
    final long finalDelayMs;
    final ByteArrayOutputStream heard = new ByteArrayOutputStream();
    String partial;
    boolean failOnFirstAudio;
    /** The microphone it was started with; it must be open already. */
    ScriptedMic mic;
    volatile boolean startedBeforeTheMic;
    volatile boolean started;
    volatile boolean cancelled;
    volatile boolean ended;
    /** Its final (or failure) has been handed to the engine. */
    volatile boolean answered;
    /** Like the phone's Whisper: works out its final only once the engine says it is needed. */
    boolean lazy;
    boolean streams = true;

    @Override public boolean streams() {
        return streams;
    }
    volatile boolean needed;
    private Callback callback;

    public FakeRecognizer(String text, long finalDelayMs) {
        this.text = text;
        this.finalDelayMs = finalDelayMs;
    }

    OnDeviceRecognizer start(Callback cb) {
        started = true;
        if (mic != null && !mic.opened) startedBeforeTheMic = true;
        callback = cb;
        return this;
    }

    @Override public synchronized void write(byte[] chunk, int length) {
        boolean first = heard.size() == 0;
        heard.write(chunk, 0, length);
        if (first && failOnFirstAudio) callback.onError("scripted failure");
        if (first && partial != null) callback.onPartial(partial);
    }

    @Override public synchronized void needed() {
        needed = true;
        if (lazy && ended) answer();
    }

    @Override public synchronized void endOfAudio() {
        ended = true;
        if (!lazy || needed) answer();
    }

    private void answer() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(finalDelayMs);
            } catch (InterruptedException e) {
                return;
            }
            if (cancelled) return;
            if (text == null) callback.onError("scripted failure");
            else callback.onFinal(text);
            answered = true;
        });
        t.setDaemon(true);
        t.start();
    }

    @Override public void cancel() {
        cancelled = true;
    }
}
