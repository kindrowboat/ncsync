package town.kind.ncsync.engine

import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IgnoreTest {
    private fun rules(vararg p: String) = IgnoreRules(p.map { IgnoreRule(it) })

    @Test fun suggestsEachTrashFolderButIgnoresNothingOnItsOwn() {
        val local = listOf(
            LocalEntry(".trash", true), LocalEntry(".trash/old.md", false),
            LocalEntry(".trash/.trash", true),
            LocalEntry("vault/.trash", true),
            LocalEntry("notes/.trash", false), // a file, not a folder
            LocalEntry("done/.trash", true),
        )
        val got = IgnoreSuggestions.find(local, rules("done/"))
        assertEquals(listOf("/.trash/", "/vault/.trash/"), got.map { it.rule.pattern })
        assertTrue(got.all { it.rule.home == RuleHome.DEVICE })
        val picked = IgnoreRules(got.map { it.rule })
        assertTrue(picked.isIgnored(".trash/old.md", false))
        assertFalse(picked.isIgnored("other/.trash/x.md", false))
        assertEquals(emptyList<IgnoreSuggestion>(), IgnoreSuggestions.find(listOf(LocalEntry("a.md", false))))
    }

    @Test fun noRulesIgnoresNothing() {
        assertFalse(IgnoreRules.NONE.isIgnored(".obsidian/workspace.json", false))
    }

    @Test fun nameAtAnyDepth() {
        val r = rules("*.tmp")
        assertTrue(r.isIgnored("a.tmp", false))
        assertTrue(r.isIgnored("x/y/a.tmp", false))
        assertFalse(r.isIgnored("a.tmp.md", false))
    }

    @Test fun anchoredPattern() {
        val r = rules("/logs/*.md")
        assertTrue(r.isIgnored("logs/a.md", false))
        assertFalse(r.isIgnored("x/logs/a.md", false))
        assertFalse(r.isIgnored("logs/sub/a.md", false))
    }

    @Test fun doubleStar() {
        val r = rules("config/**/data.json")
        assertTrue(r.isIgnored("config/data.json", false))
        assertTrue(r.isIgnored("config/a/b/data.json", false))
    }

    @Test fun folderOnlyAndEverythingInside() {
        val r = rules("cache/")
        assertTrue(r.isIgnored("cache", true))
        assertFalse(r.isIgnored("cache", false))
        assertTrue(r.isIgnored("a/cache/deep/file", false))
    }

    @Test fun charClassAndQuestionMark() {
        val r = rules("workspace?.json", "log[0-9].txt", "[!a]b")
        assertTrue(r.isIgnored("workspace1.json", false))
        assertFalse(r.isIgnored("workspace12.json", false))
        assertTrue(r.isIgnored("log3.txt", false))
        assertTrue(r.isIgnored("xb", false))
        assertFalse(r.isIgnored("ab", false))
    }

    @Test fun dotsAreLiteral() {
        assertFalse(rules("a.md").isIgnored("abmd", false))
    }

    @Test fun matchingRuleNamesTheRule() {
        val r = IgnoreRules(listOf(IgnoreRule("*.log", RuleHome.NCSYNC_FILE)))
        assertEquals(RuleHome.NCSYNC_FILE, r.matchingRule("x.log", false)?.home)
        assertNull(r.matchingRule("x.md", false))
    }

    @Test fun parseAndFormatPatternFiles() {
        val parsed = IgnoreFile.parse("# comment\r\n\n*.tmp\n]*~\n!keep.md\n/\n  cache/  \n")
        assertEquals(listOf("*.tmp", "*~", "cache/"), parsed.patterns)
        assertEquals(listOf("!keep.md", "/"), parsed.unsupported)
        val text = IgnoreFile.format(listOf("*.tmp"), header = "ncsync ignore rules")
        assertEquals("# ncsync ignore rules\n*.tmp\n", text)
        assertEquals(listOf("*.tmp"), IgnoreFile.parse(text).patterns)
    }
}

class StateStoreTest {
    @Test fun recordsByPathAndFileId() {
        val s = InMemoryStateStore()
        s.put(Fx.recf("a.md", 1))
        assertEquals("a.md", s.recordByFileId(1)?.path)
        // The same file ID at a new path replaces the old record.
        s.put(Fx.recf("b.md", 1))
        assertNull(s.record("a.md"))
        assertEquals("b.md", s.recordByFileId(1)?.path)
        s.remove("b.md")
        assertNull(s.recordByFileId(1))
    }

    @Test fun changeCountsRollUpToFolders() {
        val s = InMemoryStateStore()
        repeat(5) { s.noteChange("logs/today.md", false, 100L + it, ChangeSource.PUSH) }
        s.noteChange("logs/yesterday.md", false, 50, ChangeSource.SCAN)
        s.noteChange("note.md", false, 10, ChangeSource.SCAN)
        s.noteChange("old.md", false, 1, ChangeSource.SCAN)
        val counts = s.changeCounts(since = 5)
        assertEquals(PathChangeCount("logs", true, 6, 104), counts[0])
        assertEquals(PathChangeCount("logs/today.md", false, 5, 104), counts[1])
        assertTrue(counts.none { it.path == "old.md" })
    }

    @Test fun engineCountsChangesButNotOnFirstSync() {
        val s = InMemoryStateStore()
        val e = SyncEngine(s, IgnoreRules.NONE, clock = { 42 })
        e.plan(localSnapshot(listOf(Fx.lf("a.md"))), remoteSnapshot(emptyList()))
        assertTrue(s.changeCounts(0).isEmpty())

        s.put(Fx.recf("a.md", 1))
        e.plan(localSnapshot(listOf(Fx.lf("a.md", size = 99))), remoteSnapshot(listOf(Fx.rf("a.md", 1))))
        assertEquals(listOf(PathChangeCount("a.md", false, 1, 42)), s.changeCounts(0))
    }
}

class LocalScannerTest {
    @Test fun scansFilesAndFoldersWithRelativePaths() {
        val root = Files.createTempDirectory("ncsync-scan")
        try {
            Files.createDirectories(root.resolve("sub/deeper"))
            val f = Files.writeString(root.resolve("sub/a b.md"), "hello")
            Files.setLastModifiedTime(f, FileTime.fromMillis(1_700_000_000_000))
            val entries = LocalScanner.scan(root).sortedBy { it.path }
            assertEquals(listOf("sub", "sub/a b.md", "sub/deeper"), entries.map { it.path })
            assertEquals(LocalEntry("sub/a b.md", false, 1_700_000_000_000, 5), entries[1])
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
