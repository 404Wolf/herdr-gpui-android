package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** What the exported share target and the camera's file provider may open. */
public final class ShareUrisTest {
    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    private static final String OWN = "dev.wolf.herdrgpui";

    @Test public void contentSchemesAreAcceptedCaseInsensitively() {
        assertTrue(ShareUris.allowed("content", "com.android.providers.media.documents", OWN));
        assertTrue(ShareUris.allowed("CONTENT", "media", OWN));
    }

    @Test public void fileAndOtherSchemesAreRefused() {
        assertFalse(ShareUris.allowed("file", "", OWN));
        assertFalse(ShareUris.allowed("file", "host", OWN));
        assertFalse(ShareUris.allowed("http", "example.com", OWN));
        assertFalse(ShareUris.allowed("android.resource", "x", OWN));
        assertFalse(ShareUris.allowed(null, "media", OWN));
        assertFalse(ShareUris.allowed("content", null, OWN));
        assertFalse(ShareUris.allowed("content", "", OWN));
    }

    @Test public void herdrsOwnProviderAuthoritiesAreRefused() {
        assertFalse(ShareUris.allowed("content", OWN + ".capture", OWN));
        assertFalse(ShareUris.allowed("content", OWN, OWN));
        assertFalse(ShareUris.allowed("content", "DEV.WOLF.HERDRGPUI.capture", OWN));
        // A lookalike that merely starts with the same letters is another app's.
        assertTrue(ShareUris.allowed("content", OWN + "x.files", OWN));
    }

    @Test public void captureFilesAreOnePlainNameInsideTheCaptureFolder() throws Exception {
        File cache = tmp.newFolder();
        File shot = CaptureFiles.create(cache, 7);
        assertEquals("herdr-camera-7.jpg", shot.getName());
        assertEquals(shot, CaptureFiles.resolve(cache, "herdr-camera-7.jpg"));
        for (String bad : new String[] {null, "", "..", "../x.jpg", "a/b.jpg", "a\\b", ".hidden/../x", "x y", "%2e%2e"}) {
            assertNull(String.valueOf(bad), CaptureFiles.resolve(cache, bad));
        }
        CaptureFiles.clear(cache);
        assertFalse(shot.exists());
        shot.getParentFile().delete();
        cache.delete();
    }

    @Test public void eachUriIsAuthorizedOnItsOwnBeforeItIsOpened() {
        List<String[]> uris = Arrays.asList(
                new String[] {"content", "media"}, new String[] {"content", "other"},
                new String[] {"file", ""}, new String[] {"content", "10@dev.wolf.herdrgpui.capture"});
        // Only "media" holds the sender's grant; "other" is a content URI the sender was not granted.
        List<Integer> ok = ShareUris.filter(uris, "dev.wolf.herdrgpui", i -> i == 0);
        assertEquals(Arrays.asList(0), ok);
        assertFalse(ShareUris.filter(uris, "dev.wolf.herdrgpui", i -> false).contains(0));
    }

    @Test public void senderReadableShareDoesNotNeedASeparateGrantForAPublicProvider() {
        assertEquals("sender authorization must work without an intent-wide grant flag",
                Arrays.asList(0), ShareUris.filter(Arrays.asList(
                        new String[] {"content", "public.images"}, new String[] {"content", "herdr.only"},
                        new String[] {"file", ""}, new String[] {"content", "10@dev.wolf.herdrgpui.capture"}),
                        "dev.wolf.herdrgpui", i -> i != 1));
    }
}
