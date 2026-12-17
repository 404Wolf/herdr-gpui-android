package dev.herdr.android;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

/**
 * The process's source of network hints. Every Iroh connection follows them, whichever screen
 * opened it: Home's list sessions, a host's inspection or connect, a terminal's sessions and
 * dials, a raw shell.
 *
 * <p>Started by the first screen to resume and kept for the life of the process, as the
 * connections it serves may outlive any screen. Each resume reconciles with the phone's networks
 * then, in case callbacks were held back meanwhile ({@link NetworkHints#resume}). Main thread.
 */
final class NetworkWatch {
    private static NetworkWatch process;

    private final LinkNetworks networks;
    private final NetworkHints hints;

    private NetworkWatch(Context application) {
        networks = new LinkNetworks(application, new Handler(Looper.getMainLooper()), this::take);
        hints = new NetworkHints(networks::now, RemoteNative::networkChanged);
    }

    private void take(LinkMachine.Event event) {
        hints.take(event);
    }

    /** A screen is in front: starts the hints if none were, and catches up on them. Main thread. */
    static void resume(Context context) {
        try {
            // The hints go to native code.
            RemoteNative.ensureLoaded(context);
        } catch (RuntimeException | LinkageError unavailable) {
            android.util.Log.w("herdr-link", "network hints unavailable: " + unavailable);
            return;
        }
        if (process == null) {
            process = new NetworkWatch(context.getApplicationContext());
            process.networks.listen(true);
        }
        process.hints.resume();
    }
}
