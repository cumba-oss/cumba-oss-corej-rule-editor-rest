package net.cumba.corej.editor.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import net.cumba.corej.editor.git.EvictionTombstones.Tombstone;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The marker a removed workspace leaves: what it says, per user, and that it never locks out. */
class EvictionTombstonesTest
{

    private static final Instant AT = Instant.parse("2026-11-19T10:15:30Z");

    @TempDir
    Path tmp;

    private EvictionTombstones tombstones()
    {
        return new EvictionTombstones(tmp.resolve(EvictionTombstones.DIR));
    }


    @Test
    void aTombstoneSaysWhatWasRecordedPerUser() throws IOException
    {
        EvictionTombstones tombstones = tombstones();
        assertTrue(tombstones.read(7).isEmpty(), "none before one is recorded");
        Tombstone lost = new Tombstone("feat", "abc123", AT, "deleted after 7 days without use",
                List.of("feat", "fix \"quoted\""), 3);
        tombstones.record(7, lost);
        tombstones.record(8, new Tombstone("main", "def456", AT, "evicted", List.of(), 0));
        // read by another instance: it is the file that outlives the sessions and a restart
        assertEquals(lost, tombstones().read(7).orElseThrow());
        assertTrue(tombstones().read(7).orElseThrow().lostWork());
        assertFalse(tombstones().read(8).orElseThrow().lostWork(), "an eviction took no work");
        assertEquals("main", tombstones().read(8).orElseThrow().branch());
        assertTrue(new Tombstone("b", "h", AT, "r", List.of(), 1).lostWork(),
                "uncommitted files alone are lost work");
    }


    @Test
    void aNewerTombstoneReplacesTheOlderAndLeavesNoTemporaryFile() throws IOException
    {
        EvictionTombstones tombstones = tombstones();
        tombstones.record(7, new Tombstone("old", "1", AT, "first", List.of(), 0));
        tombstones.record(7, new Tombstone("new", "2", AT.plusSeconds(60), "second", List.of(), 0));
        assertEquals("new", tombstones.read(7).orElseThrow().branch());
        try (Stream<Path> files = Files.list(tmp.resolve(EvictionTombstones.DIR)))
        {
            assertEquals(List.of("7"), files.map(p -> p.getFileName().toString()).toList());
        }
    }


    @Test
    void dismissingRemovesOnlyThatUsersTombstone() throws IOException
    {
        EvictionTombstones tombstones = tombstones();
        tombstones.record(7, new Tombstone("a", "1", AT, "r", List.of(), 0));
        tombstones.record(8, new Tombstone("b", "2", AT, "r", List.of(), 0));
        tombstones.dismiss(7);
        assertTrue(tombstones.read(7).isEmpty());
        assertTrue(tombstones.read(8).isPresent());
        tombstones.dismiss(7); // nothing to dismiss: not an error
        tombstones().dismiss(99);
    }


    @Test
    void aTombstoneThatCannotBeReadIsTreatedAsAbsent() throws IOException
    {
        // it must never lock a user out: a broken marker is logged and ignored
        EvictionTombstones tombstones = tombstones();
        Path dir = Files.createDirectories(tmp.resolve(EvictionTombstones.DIR));
        Files.writeString(dir.resolve("7"), "{ not json");
        Files.writeString(dir.resolve("8"),
                "{\"branch\":\"b\",\"head\":\"h\",\"at\":\"yesterday\"}");
        try (WorkspaceRetentionTest.LogCapture log = new WorkspaceRetentionTest.LogCapture(
                EvictionTombstones.class))
        {
            assertTrue(tombstones.read(7).isEmpty());
            assertTrue(tombstones.read(8).isEmpty(), "an unparsable time is as unreadable");
            assertEquals(2, log.records.stream()
                    .filter(r -> r.getMessage().contains("cannot be read; ignored")).count(),
                    "each is logged: " + log.records);
        }
    }
}
