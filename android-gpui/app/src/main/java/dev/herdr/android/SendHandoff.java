package dev.herdr.android;

import java.util.function.Predicate;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The durable handoff of a Send from the composer to the outbox (§3.2 of the offline design).
 * A tap on Send does, in order, before anything else:
 *
 * <ol>
 *   <li>saves the draft's exact text with a new submission id, synchronously;
 *   <li>holds the outbox message under that id, and fsyncs it; on failure the draft stays;
 *   <li>clears the draft and the submission record, synchronously;
 *   <li>only then acts on the message.
 * </ol>
 *
 * <p>So a kill after step 1 leaves the exact text on disk as a draft or as a message, never both
 * and never neither: at the next start {@link #reconcile} clears a draft whose submission is
 * already held, and offers one that is not ("not sent: tap Send again"). A kill before step 1
 * loses at most the words typed since the last draft save. Pure: the steps are the caller's.
 */
final class SendHandoff {
    private SendHandoff() { }

    /** The composer's preference key for the submission in progress. */
    static final String KEY = "composer_send_handoff";
    /** The note for a draft whose Send did not reach the outbox before the app stopped. */
    static final String NOT_SENT = "not sent: tap Send again";
    /** What a start says of a Send it stopped in the middle of writing. */
    static final String MAY_HAVE_SENT = "A message may have been sent as the app stopped; its draft is kept: check the pane";

    /**
     * A Send in progress: which draft it took, and exactly what it took. {@link #writing}: a
     * live write of it may have begun (saved before it is queued), so a start that finds it
     * does not know whether it went.
     */
    static final class Record {
        final String id;
        /** The draft's key ({@link ComposerDrafts#key}). */
        final String owner;
        final String text;
        final boolean writing;

        Record(String id, String owner, String text) {
            this(id, owner, text, false);
        }

        private Record(String id, String owner, String text, boolean writing) {
            this.id = id;
            this.owner = owner;
            this.text = text;
            this.writing = writing;
        }

        /** This record once its live write is about to be queued. */
        Record writing() {
            return new Record(id, owner, text, true);
        }

        String encode() {
            try {
                JSONObject value = new JSONObject().put("id", id).put("owner", owner).put("text", text);
                if (writing) value.put("phase", "writing");
                return value.toString();
            } catch (JSONException impossible) {
                return "";
            }
        }

        static Record decode(String saved) {
            if (saved == null || saved.isEmpty()) return null;
            try {
                JSONObject value = new JSONObject(saved);
                String id = value.optString("id", "");
                String owner = value.optString("owner", "");
                if (id.isEmpty() || owner.isEmpty()) return null;
                return new Record(id, owner, value.optString("text", ""),
                        "writing".equals(value.optString("phase", "")));
            } catch (JSONException damaged) {
                return null;
            }
        }
    }

    /** The steps a Send takes; each is synchronous and says whether it is on disk. */
    interface Steps {
        /** Step 1: the drafts and {@code record}, in one synchronous commit. */
        boolean commitDraft(Record record);
        /**
         * Step 2: the outbox message under {@code record.id}, fsynced ({@link Hold#HELD}); or,
         * for a pane nothing can be held for, its live write queued ({@link Hold#WRITING}),
         * once {@code record.writing()} is on disk.
         */
        Hold holdMessage(Record record);
        /** Step 3: the draft cleared and the record removed, in one synchronous commit. */
        boolean clearDraft(Record record);
        /** The record removed (the message was not held: the draft stays as it is). */
        void forget(Record record);
        /**
         * Step 4: act on the held message (type it at once in its live pane). Only once the
         * draft's clear is on disk: a draft that may still be there must never sit beside a
         * message that was typed, which a restart would offer to send again.
         */
        void act(Record record);
    }

    /** What step 2 did with the message. */
    enum Hold {
        HELD,
        /** Neither held nor queued: the draft stays. */
        NOT_HELD,
        /** Queued to be written live: the draft stays until its outcome. */
        WRITING
    }

    /** How a Send ended. */
    enum Result {
        /** Held: act on it now. */
        HELD,
        /** Held, not acted on: the draft could not be cleared on disk (the next start clears it). */
        HELD_DRAFT_STALE,
        /** The draft could not be saved: nothing was held, the draft stays. */
        DRAFT_NOT_SAVED,
        /** The message could not be held (bounds, no machine, a failed save): the draft stays. */
        NOT_HELD,
        /** Queued live: the draft and the record stay until the write's outcome. */
        WRITING
    }

    static Result run(Record record, Steps steps) {
        if (!steps.commitDraft(record)) return Result.DRAFT_NOT_SAVED;
        Hold hold = steps.holdMessage(record);
        if (hold == Hold.WRITING) return Result.WRITING;
        if (hold != Hold.HELD) {
            steps.forget(record);
            return Result.NOT_HELD;
        }
        if (!steps.clearDraft(record)) return Result.HELD_DRAFT_STALE;
        steps.act(record);
        return Result.HELD;
    }

    /** What a start does with a record left behind. */
    enum Recovery {
        /** No record. */
        NONE,
        /** Its message is held: the draft that still holds its text is cleared. */
        CLEAR_DRAFT,
        /** Its message is not held: the draft stays, with {@link #NOT_SENT}. */
        OFFER_AGAIN,
        /**
         * It was being written live when the app stopped: it may have been sent. The draft stays
         * and is in doubt (composer.SendDoubts): only a second tap sends it again.
         */
        UNCERTAIN
    }

    /** Decided only once the outbox has been read: {@code held} says whether an id is a message. */
    static Recovery reconcile(Record record, Predicate<String> held) {
        if (record == null) return Recovery.NONE;
        if (record.writing) return Recovery.UNCERTAIN;
        return held.test(record.id) ? Recovery.CLEAR_DRAFT : Recovery.OFFER_AGAIN;
    }
}
