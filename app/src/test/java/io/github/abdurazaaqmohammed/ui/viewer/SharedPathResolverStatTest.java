package io.github.abdurazaaqmohammed.ui.viewer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Verifies parsing of the root find stat output used by SharedPathResolver. */
public class SharedPathResolverStatTest {

    @Test
    public void picksSizeMatchOverFirstPath() {
        String out = ""
                + "100::/data/data/a/files/notes.txt\n"
                + "42::/data/user/0/b/cache/notes.txt\n";
        SharedPathResolver.Hit hit = SharedPathResolver.hitFromStatOutput(out, 42L, "notes.txt");
        assertEquals("/data/user/0/b/cache/notes.txt", hit.path);
        assertTrue(hit.sizeMatched);
    }

    @Test
    public void fallsBackToFirstNameMatch() {
        String out = ""
                + "100::/data/data/a/files/notes.txt\n"
                + "200::/data/user/0/b/cache/notes.txt\n";
        SharedPathResolver.Hit hit = SharedPathResolver.hitFromStatOutput(out, 42L, "notes.txt");
        assertEquals("/data/data/a/files/notes.txt", hit.path);
        assertTrue(!hit.sizeMatched);
    }

    @Test
    public void skipsGarbageAndEmptyLines() {
        String out = ""
                + "find: '/data/user_de/0/x': No such file or directory\n"
                + "\n"
                + "not-a-stat-line\n"
                + "55::/data/data/c/d/cfg.json\n";
        SharedPathResolver.Hit hit = SharedPathResolver.hitFromStatOutput(out, 55L, "cfg.json");
        assertEquals("/data/data/c/d/cfg.json", hit.path);
        assertTrue(hit.sizeMatched);
    }

    @Test
    public void prefixVariantWithSameSizeIsNotConfirmed() {
        String out = "42::/data/user/0/com.tencent.mm/cache/a.apk.bak\n";
        SharedPathResolver.Hit hit = SharedPathResolver.hitFromStatOutput(out, 42L, "a.apk");
        assertEquals("/data/user/0/com.tencent.mm/cache/a.apk.bak", hit.path);
        assertTrue(!hit.sizeMatched);
    }

    @Test
    public void weChatRenameSuffixIsConfirmed() {
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk.1", "a.apk"));
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk (1)", "a.apk"));
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk", "a.apk"));
        assertTrue(!SharedPathResolver.isConfirmedNameMatch("a.apk2", "a.apk"));
        assertTrue(!SharedPathResolver.isConfirmedNameMatch("a.apk.bak", "a.apk"));
    }

    @Test
    public void separatorWithArbitraryTailIsNotConfirmed() {
        // Neighbouring versions sharing a prefix (and often the same size).
        assertTrue(!SharedPathResolver.isConfirmedNameMatch("a.apk-old", "a.apk"));
        assertTrue(!SharedPathResolver.isConfirmedNameMatch("a.apk_backup", "a.apk"));
        assertTrue(!SharedPathResolver.isConfirmedNameMatch("a.apk final", "a.apk"));
        assertTrue(!SharedPathResolver.isConfirmedNameMatch("a.apk-1a", "a.apk"));
    }

    @Test
    public void knownRenameSuffixesAreConfirmed() {
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk_1", "a.apk"));
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk-1", "a.apk"));
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk 1", "a.apk"));
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk(1)", "a.apk"));
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk (copy)", "a.apk"));
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk (copy 2)", "a.apk"));
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk（副本）", "a.apk"));
        assertTrue(SharedPathResolver.isConfirmedNameMatch("a.apk - copy", "a.apk"));
    }

    @Test
    public void nullAndNoOutputYieldNull() {
        assertNull(SharedPathResolver.hitFromStatOutput(null, 10L, "x"));
        assertNull(SharedPathResolver.hitFromStatOutput("", 10L, "x"));
    }
}
