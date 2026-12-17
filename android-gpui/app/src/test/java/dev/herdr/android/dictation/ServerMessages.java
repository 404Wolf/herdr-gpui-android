package dev.herdr.android.dictation;

/** The desktop dictation server's messages, exactly as server.py sends them. */
public final class ServerMessages {
    private ServerMessages() { }

    // The desktop's messages, exactly as server.py sends them.
    public static final String READY_GPU = "{\"type\":\"ready\",\"backend\":\"gpu\"}";
    public static final String READY_CPU = "{\"type\":\"ready\",\"backend\":\"cpu\"}";
    public static final String READY_DOWN = "{\"type\":\"ready\",\"backend\":\"down\"}";
    public static final String READY_OLD = "{\"type\":\"ready\"}";
    public static final String ERROR_SLOW = "{\"type\":\"error\",\"code\":\"backend_slow\","
            + "\"message\":\"transcription backend slow\",\"kind\":\"partial\",\"elapsed_s\":3.0,\"budget_s\":3.0}";
    public static final String ERROR_UNAVAILABLE = "{\"type\":\"error\",\"code\":\"backend_unavailable\","
            + "\"message\":\"transcription backend unavailable\"}";
    public static final String ERROR_BAD_START = "{\"type\":\"error\",\"code\":\"bad_start\","
            + "\"message\":\"expected start at 16000 Hz\"}";
    public static final String ERROR_TOO_LONG = "{\"type\":\"error\",\"code\":\"session_too_long\","
            + "\"message\":\"session too long\"}";

}
