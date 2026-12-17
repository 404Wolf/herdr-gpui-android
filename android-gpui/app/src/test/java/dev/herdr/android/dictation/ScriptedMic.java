package dev.herdr.android.dictation;

import java.io.ByteArrayOutputStream;
import java.util.function.BooleanSupplier;

/** A microphone giving a distinct 100 ms chunk every 20 ms until stopped. */
public final class ScriptedMic implements AudioInput.Opener, AudioInput {
    private final ByteArrayOutputStream given = new ByteArrayOutputStream();
    private int index;
    volatile boolean opened;
    volatile boolean failToOpen;
    /** From this chunk on, exact zeros (a silenced microphone); -1 never. */
    volatile int zerosFrom = -1;
    volatile boolean androidSilenced;
    /** Gives nothing until this holds (null: from the start): e.g. until the desktop is ready. */
    volatile BooleanSupplier holdUntil;

    @Override public AudioInput open() throws Microphone.Failure {
        if (failToOpen) throw new Microphone.Failure(Microphone.Failure.Cause.IN_USE, "in use");
        opened = true;
        return this;
    }

    @Override public int read(byte[] chunk, BooleanSupplier stop) {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
        BooleanSupplier hold = holdUntil;
        while (hold != null && !hold.getAsBoolean() && !stop.getAsBoolean()) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 0;
            }
        }
        if (stop.getAsBoolean()) return 0;
        index++;
        boolean zero = zerosFrom >= 0 && index > zerosFrom;
        for (int i = 0; i < chunk.length; i++) chunk[i] = zero ? 0 : (byte) (index * 31 + i);
        synchronized (given) {
            given.write(chunk, 0, chunk.length);
        }
        return chunk.length;
    }

    public byte[] bytes() {
        synchronized (given) {
            return given.toByteArray();
        }
    }

    @Override public boolean androidSilenced() {
        return androidSilenced;
    }

    @Override public void close() { }
}
