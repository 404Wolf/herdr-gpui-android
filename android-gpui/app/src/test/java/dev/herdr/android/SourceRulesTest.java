package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * Lint, not behaviour: rules that hold for every line of the app's source, which no test of a
 * class can check. A rule belongs here only when it is a property of the whole codebase (an API
 * level, a kind of call that is never made); a check of one screen's wiring does not (see
 * docs/source-pins.md). Each failure names the file and line that breaks the rule.
 */
public final class SourceRulesTest {
    /** The app's Java sources and the shared ones it builds with, from the app module. */
    private static final String[] JAVA_ROOTS = {"src/main/java", "../../android/app/src/main/java"};

    /** Every line of every Java source under {@link #JAVA_ROOTS}: (file, its lines). */
    private static void eachJavaFile(BiConsumer<Path, List<String>> check) throws IOException {
        for (String root : JAVA_ROOTS) {
            Path dir = Paths.get(root);
            assertTrue("run from the app module: " + dir.toAbsolutePath(), Files.isDirectory(dir));
            try (Stream<Path> files = Files.walk(dir)) {
                files.filter(p -> p.toString().endsWith(".java")).forEach(f -> {
                    try {
                        check.accept(f, Files.readAllLines(f, StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }
        }
    }

    // ---- The app runs from Android 10 (minSdk 29) ----
    //
    // The JVM the unit tests run on has the newer Java library, so a call Android only has from
    // a later API passes them and crashes on the phone (review of #35: String.repeat, API 33).
    // Android lint's NewApi check runs in CI; this catches the ones that slipped through before.

    /** Calls a minSdk 29 device does not have, with the API level that added them. */
    private static final String[][] NEWER = {
            {"\\.repeat\\(", "String.repeat (API 33)"},
            {"\\.isBlank\\(\\)", "String.isBlank (API 33)"},
            {"\\.strip(Leading|Trailing)?\\(\\)", "String.strip (API 33)"},
            {"\\b(List|Set|Map)\\.of(Entries)?\\(", "List/Set/Map.of (API 30)"},
            {"\\bList\\.copyOf\\(", "List.copyOf (API 30)"},
    };

    @Test public void noJavaLibraryCallNewerThanMinSdk29() throws Exception {
        List<String> found = new ArrayList<>();
        eachJavaFile((f, lines) -> {
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).replaceAll("//.*", "");
                if (line.trim().startsWith("*")) continue;
                for (String[] api : NEWER) {
                    if (Pattern.compile(api[0]).matcher(line).find()) found.add(f + ":" + (i + 1) + " " + api[1]);
                }
            }
        });
        assertTrue("calls newer than minSdk 29:\n" + String.join("\n", found), found.isEmpty());
    }

    /** View.setStateDescription is API 30: every call sits behind an SDK_INT >= 30 check (on its line or just above). */
    @Test public void stateDescriptionIsGuardedForApi29() throws Exception {
        List<String> found = new ArrayList<>();
        eachJavaFile((f, lines) -> {
            for (int i = 0; i < lines.size(); i++) {
                if (!lines.get(i).replaceAll("//.*", "").contains("setStateDescription(")) continue;
                String near = String.join("\n", lines.subList(Math.max(0, i - 2), i + 1));
                if (!near.matches("(?s).*SDK_INT >= (30|Build\\.VERSION_CODES\\.R).*")) found.add(f + ":" + (i + 1));
            }
        });
        assertTrue("setStateDescription without an API 30 guard:\n" + String.join("\n", found), found.isEmpty());
    }

    // ---- No toasts or snackbars ----
    //
    // Wolf: "kill all notifications and popups always". Anything worth saying goes in place: the
    // status line (the terminal's note()), a row's state, or the hosts screen's status.

    private static final Pattern POPUP = Pattern.compile(
            "\\bToast\\s*\\.\\s*makeText\\b|\\bSnackbar\\s*\\.\\s*make\\b|import\\s+android\\.widget\\.Toast\\b"
                    + "|import\\s+com\\.google\\.android\\.material\\.snackbar\\b");

    @Test public void theAppSourcesMakeNoToastsOrSnackbars() throws IOException {
        List<String> found = new ArrayList<>();
        eachJavaFile((f, lines) -> {
            for (int i = 0; i < lines.size(); i++) {
                if (POPUP.matcher(lines.get(i)).find()) found.add(f + ":" + (i + 1) + ": " + lines.get(i).trim());
            }
        });
        assertEquals("Use note() or in-place UI, not a pop-up:\n" + String.join("\n", found), 0, found.size());
    }

    @Test public void thePopupRuleCatchesTheUsualSpellings() {
        assertTrue(POPUP.matcher("Toast.makeText(this, \"x\", Toast.LENGTH_SHORT).show();").find());
        assertTrue(POPUP.matcher("android.widget.Toast.makeText(c, m, 0)").find());
        assertTrue(POPUP.matcher("Snackbar.make(view, \"x\", Snackbar.LENGTH_LONG)").find());
        assertTrue(POPUP.matcher("import android.widget.Toast;").find());
    }

    // ---- Offline never dims the screen ----
    //
    // Wolf: offline "should be a small indicator in a top corner, NEVER gray/dim the screen".
    // The screens that show a held, cached or offline pane (the terminal's GPUI view, the
    // terminal activity, Home) fade no content, and nothing the link runs covers the terminal.

    /** Colour math on one cell (a glyph's own alpha) is not fading the screen. */
    private static final Pattern ELEMENT_OPACITY = Pattern.compile("\\.opacity\\(");
    private static final Pattern COLOR_OPACITY = Pattern.compile("colou?r\\.opacity\\(");
    private static final Pattern SET_ALPHA = Pattern.compile("\\bsetAlpha\\(");

    /** Every setAlpha allowed in the activities: none is about the link. */
    private static final List<String> ALLOWED_ALPHA = Arrays.asList(
            // A project with no PM is a quieter row, online or not.
            "HomeActivity: line.setAlpha(0.65f);",
            "GpuiTerminalActivity: header.row.setAlpha(0.65f);",
            // The + is disabled where nothing can be asked.
            "GpuiTerminalActivity: header.plus.setAlpha(canAsk ? 1f : 0.4f);");

    @Test public void theGpuiViewFadesNoElement() {
        List<String> found = new ArrayList<>();
        String[] ui = SourceText.file("../rust/src/ui.rs").split("\n", -1);
        for (int i = 0; i < ui.length; i++) {
            String line = ui[i];
            if (line.trim().startsWith("//")) continue;
            if (ELEMENT_OPACITY.matcher(line).find() && !COLOR_OPACITY.matcher(line).find()) {
                found.add("ui.rs:" + (i + 1) + ": " + line.trim());
            }
        }
        assertEquals("Offline keeps full colour; say it with the corner indicator:\n"
                + String.join("\n", found), 0, found.size());
    }

    @Test public void theTerminalAndHomeSetNoAlphaButTheListed() {
        List<String> found = new ArrayList<>();
        for (String name : new String[] {"GpuiTerminalActivity", "HomeActivity"}) {
            String[] source = SourceText.of(name).split("\n", -1);
            for (int i = 0; i < source.length; i++) {
                String line = source[i].trim();
                if (line.startsWith("//") || !SET_ALPHA.matcher(line).find()) continue;
                if (!ALLOWED_ALPHA.contains(name + ": " + line)) found.add(name + ".java:" + (i + 1) + ": " + line);
            }
        }
        assertEquals("Offline keeps full colour; say it with the corner indicator:\n"
                + String.join("\n", found), 0, found.size());
    }

    /**
     * Every method the link runs when it drops, fails, comes back or ends a shell, and the
     * indicator's own in-place actions and touch routing.
     */
    private static final List<String> LINK_PATH = Arrays.asList(
            "fail", "showLinkProblem", "showShellEnd", "clearLinkProblem", "showLinkDown", "showLinkUp",
            "linkStep", "perform", "dropLiveLink", "closeParkedLink", "updateLinkBadge", "toggleLinkActions", "useLinkAction", "renderLinkActions",
            "linkTouch", "linkRegions", "linkRowBottom", "postLinkCollapse", "linkAccessibilityFocused",
            "pumpShell");

    /**
     * What the link path may never do: open a dialog, sheet or pop-up, put a view over (or a
     * foreground, scrim or alpha on) the screen, or add any view at all; the indicator and its
     * actions are built once, with the tab row.
     */
    private static final Pattern COVERS_THE_SCREEN = Pattern.compile(
            "Dialog|ActionSheet|PopupWindow|PopupMenu|GestureHint|WindowManager|showRailOverlay"
            + "|setForeground|addView\\(|removeView|new [\\w.]*(View|Layout)\\("
            + "|setAlpha\\(|ColorDrawable|setBackgroundColor\\(|setClickable\\(true|setDim|FLAG_DIM");

    @Test public void theLinkPathOpensNoDialogScrimOrOverlay() {
        String terminal = SourceText.of("GpuiTerminalActivity");
        List<String> found = new ArrayList<>();
        for (String name : LINK_PATH) {
            for (String line : SourceText.body(terminal, name).split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue;
                if (COVERS_THE_SCREEN.matcher(trimmed).find()) found.add(name + "(): " + trimmed);
            }
        }
        assertEquals("Offline is only the corner indicator: no dialog, scrim, overlay or new view:\n"
                + String.join("\n", found), 0, found.size());
    }
}
