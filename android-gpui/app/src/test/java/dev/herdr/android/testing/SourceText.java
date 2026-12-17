package dev.herdr.android.testing;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The app's own source, as text. This is the one way a test reads source, so every use is
 * easy to find: each is a pin on wiring that no JVM test reaches yet (listed with its
 * replacement in docs/source-pins.md), or one of the repository-wide rules in
 * SourceRulesTest. New behaviour gets a test on the class that decides it, not a pin.
 *
 * <p>Java source comes without its comments (line and block, never inside a string or char
 * literal), so a pin matches only what runs: commented-out wiring fails it, and rewording a
 * comment does not. A line that held only a comment goes with it, and a comment after code
 * takes the spaces before it.
 *
 * <p>Paths are relative to the app module, the directory Gradle runs unit tests in.
 */
public final class SourceText {
    /** The app's own sources, then the shared ones it builds with (../../android). */
    private static final Path[] ROOTS = {
        Paths.get("src", "main", "java", "dev", "herdr", "android"),
        Paths.get("..", "..", "android", "app", "src", "main", "java", "dev", "herdr", "android"),
    };

    private SourceText() { }

    /** The source of class {@code name} in dev.herdr.android, e.g. "HomeActivity". */
    public static String of(String name) {
        for (Path root : ROOTS) {
            Path file = root.resolve(name + ".java");
            if (Files.isRegularFile(file)) return read(file);
        }
        throw new AssertionError("no source for " + name + " (run from the app module)");
    }

    /** The terminal screen: GpuiTerminalActivity, then the rail it moved out (RailController). */
    public static String terminal() {
        return of("GpuiTerminalActivity") + "\n" + of("RailController");
    }

    /** Any file, by its path from the app module (a drawable, the manifest, the Rust UI). */
    public static String file(String path) {
        Path file = Paths.get(path);
        assertTrue("run from the app module: " + file.toAbsolutePath(), Files.isRegularFile(file));
        return read(file);
    }

    /** The text from {@code start} up to (not including) the next {@code end}; both must be there. */
    public static String section(String source, String start, String end) {
        int first = source.indexOf(start);
        assertTrue("missing: " + start, first >= 0);
        int last = source.indexOf(end, first + start.length());
        assertTrue("missing after " + start + ": " + end, last > first);
        return source.substring(first, last);
    }

    /** The body of method {@code name} (its braces matched outside literals and comments). */
    public static String body(String source, String name) {
        Matcher declared = Pattern.compile(
                "\\n    (?:@Override |public |protected |private |static |final |synchronized )*[\\w.<>\\[\\]]+ "
                        + name + "\\([^)]*\\)[^{;]*\\{")
                .matcher(source);
        assertTrue("no method " + name + "()", declared.find());
        int start = declared.end() - 1, depth = 0;
        for (int i = start; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '"' || c == '\'') {
                for (i++; i < source.length() && source.charAt(i) != c; i++) {
                    if (source.charAt(i) == '\\') i++;
                }
            } else if (c == '/' && i + 1 < source.length() && source.charAt(i + 1) == '/') {
                i = source.indexOf('\n', i);
            } else if (c == '/' && i + 1 < source.length() && source.charAt(i + 1) == '*') {
                i = source.indexOf("*/", i) + 1;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return source.substring(start, i + 1);
            }
        }
        throw new AssertionError(name + "() never closes");
    }

    /** {@code source} without its comments: what runs (as {@link #of} already reads Java). */
    public static String code(String source) {
        return withoutComments(source);
    }

    /** Marks where a comment was, until the lines around it are settled. */
    private static final char GONE = '\u0000';

    /**
     * Java {@code source} without its comments. Each comment becomes one mark while string and
     * char literals are copied as they are; then a line left with only marks and spaces goes,
     * and a mark takes the spaces before it.
     */
    static String withoutComments(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int n = source.length();
        for (int i = 0; i < n; i++) {
            char c = source.charAt(i);
            if (c == '"' || c == '\'') {
                int end = i + 1;
                while (end < n && source.charAt(end) != c && source.charAt(end) != '\n') {
                    if (source.charAt(end) == '\\') end++;
                    end++;
                }
                end = Math.min(end, n - 1);
                out.append(source, i, end + 1);
                i = end;
            } else if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                int end = source.indexOf('\n', i);
                out.append(GONE);
                i = (end < 0 ? n : end) - 1;
            } else if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
                int end = source.indexOf("*/", i + 2);
                out.append(GONE);
                i = end < 0 ? n : end + 1;
            } else {
                out.append(c);
            }
        }
        return out.toString()
                .replaceAll("(?m)^[ \t]*(?:\u0000[ \t]*)+(?:\n|$)", "")
                .replaceAll("[ \t]*\u0000", "");
    }

    private static String read(Path file) {
        try {
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            return file.toString().endsWith(".java") ? withoutComments(text) : text;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
