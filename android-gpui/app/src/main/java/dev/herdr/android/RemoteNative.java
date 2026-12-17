package dev.herdr.android;

import android.content.Context;

/** Native remote connection boundary. No password is written to storage, logs or Intents. */
final class RemoteNative {
    private static boolean loaded;
    private RemoteNative() { }

    static synchronized void ensureLoaded(Context context) {
        if (loaded) return;
        System.loadLibrary("herdr_gpui_android");
        initialize(context.getApplicationContext());
        loaded = true;
    }

    static native void initialize(Context context);
    static native String discover(long handle);
    /** {"private", "public"} for a new Ed25519 key, or {"error"}. */
    static native String generateIdentity(String comment);
    static native String inspect(String configJson);
    /**
     * {"endpoint_id", "endpoint_ticket", "relay_url"} for a pasted endpoint ID or ticket and an
     * optional relay URL. Parsing only: safe on the UI thread.
     */
    static native String irohTarget(String text, String relayUrl);
    static native long connect(String configJson, String credentialJson);

    /** Reports the client grid; metadata-only host mirrors do not request terminal surfaces. */
    static native long connectGrid(String configJson, String credentialJson, String grid,
            boolean surfaceActive);
    static native String poll(long handle, long sinceRevision, boolean mirror);
    /**
     * Wolf used the phone (item 71, latest-touched device wins): a touch, a
     * key, typing, Herdr in front, the keyboard or a fold. Cheap; any thread.
     */
    static native void used();
    /**
     * Whether the session's terminal is on screen: a hidden one (parked off screen) gives up its
     * pane's size and focus without detaching, and is shown again with a fresh size.
     */
    static native void setVisible(long handle, boolean visible);

    /**
     * Whether the session takes input now (LinkMachine's gate, mirrored). Every close starts a
     * new input epoch. Input (keys, a held message, a send-now press, an action, a file put) is
     * admitted with the epoch it was allowed in, and the session thread writes each part of it
     * (a paste and its submit key separately) only while the gate is open in that same epoch,
     * checked under the session's lock: nothing admitted before a close is ever written after
     * it, even once the gate opens again. Sessions start open (a shell or the companion has no
     * machine). Any thread; takes the session's lock briefly.
     */
    static native void setInputAllowed(long handle, boolean allowed);

    /**
     * The session's input epoch while its gate is open, -1 while it is closed or the session is
     * gone: what input admitted now is stamped with (see {@link #setInputAllowed}).
     */
    static native long inputEpoch(long handle);

    /**
     * Asks for proof number {@code probe} (numbers only grow) that the session's link is alive: the
     * core is refreshed at once, and the poll's {@code proved} reaches {@code probe} when that round
     * trip has completed. A closed session ignores it.
     */
    static native void probe(long handle, long probe);
    /**
     * The phone's network changed: every Iroh connection (a session, a dial in flight, a raw
     * shell) looks for a new path. Cheap; any thread.
     */
    static native void networkChanged();
    /** Paints the native body and returns metadata only; zero tokens refresh frame/navigation. */
    static native String pollTerminal(long handle, long sinceRevision, long sinceChromeRevision,
            long generation, String hostId, String shortcuts);
    static native String input(long handle, String paneId, String commandJson);
    static native String focus(long handle, String paneId);
    static native String focusTab(long handle, String tabId);
    static native String focusWorkspace(long handle, String workspaceId);
    static native String sessionAction(long handle, String action);
    /**
     * A held message typed into the attach {@code attach} (the AttachId the poll reported, on
     * screen at the user's tap): its paste then the key that submits there (Antigravity's Ctrl+Enter,
     * else Enter), on that attach's stream or not at all.
     * Blocks until the session thread wrote it, so only the outbox's thread calls it.
     * {"outcome": written|unwritten|unsure}; written means the bytes left, never that they arrived.
     */
    static native String compose(long handle, long attach, String text);
    /**
     * The send-now key of {@code provider} (its view name) pressed on attach {@code attach} only,
     * and only while that pane still runs it, working, within {@code withinMs}: the native side
     * checks right before it writes. {"outcome": ..} as compose. Blocks.
     */
    static native String press(long handle, long attach, String provider, long withinMs);
    /**
     * Puts {@code data} (at most 8 MB) beside the pane's terminal on its machine over the core
     * connection (terminal.put), named {@code name}; types nothing. {"queued":true,"path"} or
     * {"queued":false,"kind"} (needs_update: the host's Herdr is too old). Blocks up to about a
     * minute, so worker threads only.
     */
    /**
     * A bounded transcript of {@code paneId} for reading offline (terminal.read with max_bytes
     * and stitch false), only from a core whose hello offers read-bounded and incarnation:
     * {"supported":false} otherwise, else {"supported":true,"text","truncated","incarnation"} or
     * {"supported":true,"error"}. Blocks up to about ten seconds: worker threads only.
     */
    static native String readTranscript(long handle, String paneId, int lines, int maxBytes);
    static native String putFile(long handle, String paneId, String name, byte[] data);
    static native String scrollTo(long handle, long offsetFromBottom);
    /**
     * Scrolls the frame held on screen while the link is down (the last
     * closed session's grid), locally: {"local_offset": rows back, "history": rows kept above
     * the screen, "moved"}. A full-screen agent's grid keeps no history, so it never moves.
     */
    static native String scrollHeld(long deltaRows, boolean latest);
    /**
     * Saves {@code paneId}'s grid to {@code path}: the live one when session
     * {@code handle} (0: none) shows it, else the one kept when a switch left
     * it, else the last closed session's. False when the phone holds none. Worker only.
     */
    static native boolean savePane(long handle, String paneId, String path);
    /**
     * Holds a stand-in for a pane with no saved copy: {@code title} and one dim
     * {@code note} line on a cols×rows grid; its render id for nativeAttachShell. Worker only.
     */
    static native long holdNote(String paneId, String title, String note, int cols, int rows);
    /** Reads a saved pane into the held frame; its render id for nativeAttachShell. Worker only. */
    static native long openSaved(String path);
    static native String scrollLocal(long handle, long deltaRows, long generation,
            String title, String status, String shortcuts);
    /**
     * Scrolls session {@code handle}'s live grid on the phone only, sending nothing (no wheel
     * report), while its link is in doubt: {"local_offset", "history", "moved"}.
     */
    static native String scrollLocalOnly(long handle, long deltaRows);
    /**
     * The files session {@code handle}'s pane on screen names, as a tap there would open them
     * (paths, Markdown links, OSC 8 file targets; never URLs): {"pane", "files": [...]}, bounded.
     * Reads the phone's own grid; nothing is sent.
     */
    static native String fileRefs(long handle);
    /**
     * Closes the session: asks its native work to stop, and returns. That work (its runtime,
     * transport and resolver) ends later; see {@link #awaitExit}.
     */
    static native void close(long handle);

    /**
     * Waits up to {@code waitMs} for session {@code handle}'s native work to have ended: its
     * thread returned, its runtime dropped and its transport shut down. True once it has (or it
     * never ran); false while it still runs. Blocks: worker threads only.
     */
    static native boolean awaitExit(long handle, long waitMs);

    /** A raw login shell on a remote PTY, drawn by the Rio terminal. Blocks for SSH: worker only. */
    static native long openShell(String configJson, String credentialJson, int columns, int rows);
    /** Sends one mailbox command; false when the shell's input queue is full. */
    static native boolean shellInput(long handle, String commandJson);
    static native boolean shellAlive(long handle);
    /** After shellAlive turns false: the host ended the shell (it exited), not a lost connection. */
    static native boolean shellExited(long handle);
    /** The shell's screen text for copying, or null once it is closed. */
    static native String shellText(long handle);
    /** Never blocks: the SSH connection ends on a native background thread. */
    static native void closeShell(long handle);
}
