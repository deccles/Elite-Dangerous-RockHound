package org.dce.ed.logreader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The in-loop cursor write is throttled to once a second. The end of each read pass must still save
 * the final position, or the tail of a burst is re-dispatched after a restart.
 */
class LiveJournalMonitorCursorTest {

    @TempDir
    Path dir;

    @Test
    void cursorSavedAtEndOfBurst() throws Exception {
        String content =
                "{\"timestamp\":\"2026-08-01T20:00:00Z\",\"event\":\"Music\",\"MusicTrack\":\"A\"}\r\n"
                + "{\"timestamp\":\"2026-08-01T20:00:00Z\",\"event\":\"Music\",\"MusicTrack\":\"B\"}\r\n"
                + "{\"timestamp\":\"2026-08-01T20:00:01Z\",\"event\":\"Music\",\"MusicTrack\":\"C\"}\r\n";
        Path journal = dir.resolve("Journal.2026-08-01T200000.01.log");
        Files.writeString(journal, content, StandardCharsets.UTF_8);

        LiveJournalMonitor monitor = new LiveJournalMonitor("test-cursor");
        monitor.setJournalDirectoryForTest(dir);
        long offset = monitor.readFromFile(journal, 0L);

        JournalImportCursor.TailPosition saved = JournalImportCursor.readTailPosition(dir);
        assertNotNull(saved);
        assertEquals(offset, saved.byteOffset, "saved offset is the end of the burst, not its first line");
        assertEquals(Files.size(journal), saved.byteOffset);
        assertTrue(saved.matchesFile(journal));
        assertEquals(Instant.parse("2026-08-01T20:00:01Z"), saved.instant);
    }
}
