package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class GpuiDisplayOptionsTest {
    @Test public void autoChoosesCompactOnSmallOrShortMeasuredViewportsOnly() {
        GpuiDisplayOptions auto = new GpuiDisplayOptions(0, 0, 0);
        assertTrue("1080x1200 at density 400 chooses compact", auto.compact(432, 480));
        assertTrue("Pixel 9 Pro Fold cover viewport chooses compact", auto.compact(443, 993));
        assertFalse("large nearly-square inner viewport stays standard", auto.compact(800, 840));
        assertTrue("fold-cover width threshold is inclusive", auto.compact(480, 900));
        assertTrue("short wide layout chooses compact", auto.compact(480, 432));
        assertTrue("narrow portrait chooses compact", auto.compact(360, 900));
        assertFalse("above both compact thresholds stays standard", auto.compact(481, 501));
        assertTrue("height threshold is inclusive", auto.compact(500, 500));
        assertFalse("unmeasured width does not select compact", auto.compact(0, 480));
        assertFalse("unmeasured height does not select compact", auto.compact(432, 0));
        assertFalse("negative geometry is not compact", auto.compact(-1, 480));
        assertFalse("NaN geometry is not compact", auto.compact(Float.NaN, 480));
        assertTrue("explicit compact overrides large geometry", new GpuiDisplayOptions(1, 0, 0).compact(900, 1200));
        assertFalse("explicit standard overrides small geometry", new GpuiDisplayOptions(2, 0, 0).compact(320, 240));
    }

    @Test public void theFontFollowsTheLayoutAndTheSystemScaleWithinBounds() {
        GpuiDisplayOptions auto = new GpuiDisplayOptions(0, 0, 0);
        assertEquals("compact auto font", 12f, auto.effectiveFont(true, 1), 0f);
        assertEquals("standard auto font", 13f, auto.effectiveFont(false, 1), 0f);
        assertEquals("system accessibility font scale applies", 24f, auto.effectiveFont(true, 2), 0f);
        assertEquals("effective font has readable minimum", 9f, auto.effectiveFont(true, 0.5f), 0f);
        assertEquals("effective font is bounded", 36f, auto.effectiveFont(false, 10), 0f);
        for (float invalid : new float[] {0, -1, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            assertEquals("invalid system font scale uses 1: " + invalid, 12f, auto.effectiveFont(true, invalid), 0f);
        }
        for (int font = 9; font <= 24; font++) {
            GpuiDisplayOptions explicit = new GpuiDisplayOptions(0, font, 0);
            assertEquals("every supported font is preserved", font, explicit.effectiveFont(true, 1), 0f);
            assertEquals("explicit font respects accessibility scale", Math.min(36, font * 2),
                    explicit.effectiveFont(false, 2), 0f);
        }
    }

    @Test public void storedValuesOutOfRangeResetToAuto() {
        for (int invalid : new int[] {-1, 1, 8, 25, Integer.MAX_VALUE}) {
            assertEquals("invalid font resets to Auto", 0, new GpuiDisplayOptions(invalid, invalid, invalid).fontSize);
        }
        for (int invalid : new int[] {-1, 3, Integer.MAX_VALUE}) {
            GpuiDisplayOptions options = new GpuiDisplayOptions(invalid, 0, invalid);
            assertEquals("invalid profile resets to Auto", GpuiDisplayOptions.AUTO, options.mode);
            assertEquals("invalid Alt resets to Auto", GpuiDisplayOptions.ALT_AUTO, options.altMode);
        }
    }

    @Test public void altUsesSymbolsUnlessSetToTheTerminalWhateverTheLayout() {
        assertTrue("Auto Alt uses device symbols", new GpuiDisplayOptions(0, 0, 0).altUsesSymbols());
        assertTrue("layout never changes Auto Alt semantics", new GpuiDisplayOptions(1, 0, 0).altUsesSymbols()
                && new GpuiDisplayOptions(2, 0, 0).altUsesSymbols());
        assertTrue("device symbol override is independent of profile",
                new GpuiDisplayOptions(0, 0, GpuiDisplayOptions.ALT_SYMBOLS).altUsesSymbols());
        assertFalse("terminal Alt override is independent of profile",
                new GpuiDisplayOptions(0, 0, GpuiDisplayOptions.ALT_TERMINAL).altUsesSymbols());
    }

    @Test public void followingTheSystemPairsLatteWithMochaAndFixedThemesIgnoreIt() {
        assertEquals(GpuiDisplayOptions.PALETTE_LATTE,
                GpuiDisplayOptions.palette(GpuiDisplayOptions.THEME_SYSTEM, false));
        assertEquals(GpuiDisplayOptions.PALETTE_MOCHA,
                GpuiDisplayOptions.palette(GpuiDisplayOptions.THEME_SYSTEM, true));
        // A chosen palette stays chosen whatever the system theme does.
        for (int fixed = 0; fixed < GpuiDisplayOptions.THEME_SYSTEM; fixed++) {
            assertEquals(fixed, GpuiDisplayOptions.palette(fixed, false));
            assertEquals(fixed, GpuiDisplayOptions.palette(fixed, true));
        }
        // A stored choice this build does not know paints Default rather than failing.
        assertEquals(0, GpuiDisplayOptions.palette(-1, true));
        assertEquals(0, GpuiDisplayOptions.palette(GpuiDisplayOptions.THEME_SYSTEM + 1, false));
    }
}
