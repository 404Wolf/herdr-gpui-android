package dev.herdr.android.testing;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Pins read Java without its comments: only what runs is matched. */
public final class SourceTextTest {
    @Test public void commentsGoAndLiteralsStay() {
        String source = "    /**\n"
                + "     * A doc.\n"
                + "     */\n"
                + "    void f() {\n"
                + "        // a whole line\n"
                + "        call(); // after code\n"
                + "        /* call(); */\n"
                + "        String url = \"http://x/*y*/\"; char slash = '/';\n"
                + "        char quote = '\\''; String s = \"a \\\" // b\";\n"
                + "        other(/* inline */ 1);\n"
                + "\n"
                + "    }\n";
        assertEquals("    void f() {\n"
                + "        call();\n"
                + "        String url = \"http://x/*y*/\"; char slash = '/';\n"
                + "        char quote = '\\''; String s = \"a \\\" // b\";\n"
                + "        other( 1);\n"
                + "\n"
                + "    }\n", SourceText.withoutComments(source));
    }

    @Test public void commentedOutWiringIsNotFound() {
        String live = "        composer.setPane(host, pane);\n";
        assertEquals("", SourceText.withoutComments("        /*composer.setPane(host, pane);*/\n"));
        assertEquals("", SourceText.withoutComments("        // composer.setPane(host, pane);\n"));
        assertEquals(live, SourceText.withoutComments(live));
    }
}
