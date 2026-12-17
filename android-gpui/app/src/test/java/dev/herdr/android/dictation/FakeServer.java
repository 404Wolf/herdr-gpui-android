package dev.herdr.android.dictation;

import static org.junit.Assert.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** The desktop's dictation server, speaking server.py's protocol on a local port. */
public final class FakeServer implements java.io.Closeable {
    /** What the fake desktop says as a final. */
    public static final String DESKTOP_WORDS = "words from the desktop";

    private final ServerSocket socket = new ServerSocket(0);
    private final Behaviour behaviour;
    private final ByteArrayOutputStream audio = new ByteArrayOutputStream();
    private final List<Socket> open = Collections.synchronizedList(new ArrayList<>());
    /** Every session's start message, in order. */
    public final List<JSONObject> starts = Collections.synchronizedList(new ArrayList<>());
    /** Every other text message the phone sent (stop, cancel), in order. */
    public final List<String> texts = Collections.synchronizedList(new ArrayList<>());

    /** A {@link Behaviour#finalWhen} gate was never opened: the final went on its safety timeout. */
    public volatile boolean gateTimedOut;
    private final java.util.concurrent.CountDownLatch finalDone = new java.util.concurrent.CountDownLatch(1);

    /** Waits until the final was sent (or failed: the phone had hung up) and the session closed. */
    public boolean awaitFinalDone(long timeoutMs) throws InterruptedException {
        return finalDone.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    public FakeServer(Behaviour behaviour) throws IOException {
        this.behaviour = behaviour;
        Thread t = new Thread(this::serve, "fake-dictation-server");
        t.setDaemon(true);
        t.start();
    }

    public URI uri() {
        return URI.create("ws://127.0.0.1:" + socket.getLocalPort() + "/v1/dictate");
    }

    public byte[] audio() {
        synchronized (audio) {
            return audio.toByteArray();
        }
    }

    private void serve() {
        while (!socket.isClosed()) {
            try {
                Socket s = socket.accept();
                open.add(s);
                Thread t = new Thread(() -> session(s), "fake-dictation-session");
                t.setDaemon(true);
                t.start();
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void session(Socket s) {
        try {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            handshake(in, out);
            WebSocketFrames.Reader reader = new WebSocketFrames.Reader(in, 1 << 20);
            WebSocketFrames.Message start = reader.next();
            assertEquals("start", new JSONObject(start.text()).getString("type"));
            starts.add(new JSONObject(start.text()));
            if (behaviour.ready == null) {
                while (true) { // never ready: read until the phone gives up
                    WebSocketFrames.Message m = reader.next();
                    if (m.opcode == WebSocketFrames.TEXT) texts.add(m.text());
                }
            }
            send(out, behaviour.ready);
            boolean heard = false;
            while (true) {
                WebSocketFrames.Message m = reader.next();
                if (m.opcode == WebSocketFrames.BINARY) {
                    synchronized (audio) {
                        audio.write(m.payload, 0, m.payload.length);
                    }
                    if (!heard) {
                        heard = true;
                        if (behaviour.errorOnAudio != null) {
                            send(out, behaviour.errorOnAudio);
                            // Held open until the phone hangs up: the error is what ends
                            // the session, never a write failing on a socket closed under
                            // the microphone first.
                            while (true) {
                                WebSocketFrames.Message after = reader.next();
                                if (after.opcode == WebSocketFrames.TEXT) texts.add(after.text());
                            }
                        }
                        if (behaviour.dropOnAudio) {
                            s.close();
                            return;
                        }
                        send(out, "{\"type\":\"partial\",\"text\":\"words\""
                                + (behaviour.cuts == null ? "" : ",\"unverified_cuts\":" + behaviour.cuts) + "}");
                    }
                } else if (m.opcode == WebSocketFrames.TEXT) {
                    texts.add(m.text());
                    if (!new JSONObject(m.text()).getString("type").equals("stop")) continue;
                    if (behaviour.finishing) {
                        send(out, "{\"type\":\"status\",\"state\":\"finishing\",\"tail_s\":12.3}");
                    }
                    Thread.sleep(behaviour.finalDelayMs);
                    if (behaviour.finalGate != null && !behaviour.finalGate.await(
                            behaviour.finalGateSafetyMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        gateTimedOut = true;
                    }
                    try {
                        send(out, behaviour.finalJson != null ? behaviour.finalJson
                                : "{\"type\":\"final\",\"text\":\"" + DESKTOP_WORDS + "\""
                                + (behaviour.cuts == null ? "" : ",\"unverified_cuts\":" + behaviour.cuts) + "}");
                    } finally {
                        s.close();
                        finalDone.countDown();
                    }
                    return;
                }
            }
        } catch (Exception gone) {
            // The phone hung up: that is its right.
        }
    }

    private static void handshake(InputStream in, OutputStream out) throws IOException {
        String key = null;
        for (String line = line(in); !line.isEmpty(); line = line(in)) {
            if (line.startsWith("Sec-WebSocket-Key:")) key = line.substring(18).trim();
        }
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + WebSocketFrames.acceptFor(key) + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** One request line, read a byte at a time so no websocket bytes are taken with it. */
    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0) throw new IOException("closed during the handshake");
            if (c != '\r') b.append((char) c);
        }
        return b.toString();
    }

    /** Unmasked server text frame. */
    private static synchronized void send(OutputStream out, String text) throws IOException {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | WebSocketFrames.TEXT);
        if (b.length < 126) {
            f.write(b.length);
        } else {
            f.write(126);
            f.write(b.length >>> 8);
            f.write(b.length & 0xFF);
        }
        f.write(b, 0, b.length);
        out.write(f.toByteArray());
        out.flush();
    }

    @Override public void close() throws IOException {
        socket.close();
        synchronized (open) {
            for (Socket s : open) s.close();
        }
    }

    /** A URI where no desktop listens: a port that was free a moment ago. */
    static URI closedPort() throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        return URI.create("ws://127.0.0.1:" + port + "/v1/dictate");
    }
}
