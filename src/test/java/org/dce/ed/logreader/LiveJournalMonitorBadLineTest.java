package org.dce.ed.logreader;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A line that parses as JSON but breaks the event parser (bad or missing timestamp, JSON null where a
 * string is expected...) must be skipped. Before the fix the exception escaped readFromFile, the file
 * pointer never advanced, and every poll re-dispatched the events ahead of the bad line.
 */
class LiveJournalMonitorBadLineTest {

    @TempDir
    Path dir;

    @Test
    void unparseableLineIsSkippedAndOffsetAdvancesPastIt() throws Exception {
        String good1 = "{\"timestamp\":\"2026-08-01T20:00:00Z\",\"event\":\"Music\",\"MusicTrack\":\"Exploration\"}";
        String badTimestamp = "{\"timestamp\":\"not-a-date\",\"event\":\"Music\"}";
        String missingTimestamp = "{\"event\":\"Music\"}";
        String good2 = "{\"timestamp\":\"2026-08-01T20:00:01Z\",\"event\":\"Music\",\"MusicTrack\":\"Combat\"}";
        String content = good1 + "\r\n" + badTimestamp + "\r\n" + missingTimestamp + "\r\n" + good2 + "\r\n";
        Path journal = dir.resolve("Journal.2026-08-01T200000.01.log");
        Files.writeString(journal, content, StandardCharsets.UTF_8);

        LiveJournalMonitor monitor = new LiveJournalMonitor("test-bad-line");
        List<EliteLogEvent> seen = new ArrayList<>();
        monitor.addListenerWithoutStarting(seen::add);

        long offset = monitor.readFromFile(journal, 0L);
        assertEquals(Files.size(journal), offset, "offset must move past the bad lines");
        assertEquals(2, seen.size(), "both good lines dispatched once");

        // A second poll from the returned offset must not dispatch anything again.
        long again = monitor.readFromFile(journal, offset);
        assertEquals(offset, again);
        assertEquals(2, seen.size(), "no re-dispatch on the next poll");
    }
}
