package dev.herdr.android.testing;

import static org.junit.Assert.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Cases shared with the desktop (the {@code *-cases.json} files under {@code src/test/resources}):
 * each expected value was computed by the desktop's own code on the same input, so the phone
 * and the desktop answer alike.
 */
public final class Goldens {
    private Goldens() { }

    /** The golden file {@code name}, from the test classpath. */
    public static JSONObject load(String name) throws IOException, JSONException {
        try (InputStream in = Goldens.class.getClassLoader().getResourceAsStream(name)) {
            assertNotNull(name + " is on the test classpath", in);
            return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
