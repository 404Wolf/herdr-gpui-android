package dev.herdr.android.dictation;

/** Saved clips as {@link ClipStore} lists them, for tests outside this package (no reflection). */
public final class PendingClips {
    private PendingClips() { }

    public static PendingClip of(String id, String target, long createdAt, long durationMs) {
        return new PendingClip(id, target, createdAt, durationMs);
    }
}
