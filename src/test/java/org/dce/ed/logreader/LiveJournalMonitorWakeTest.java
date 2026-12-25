package org.dce.ed.logreader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

class LiveJournalMonitorWakeTest {

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    Path dir;

    /** The reader wakes on the journal write itself instead of waiting out the poll interval. */
    @Test
    void journalWriteWakesTheReader_otherFilesDoNot() throws Exception {
        LiveJournalMonitor monitor = new LiveJournalMonitor("test");
        Field running = LiveJournalMonitor.class.getDeclaredField("running");
        running.setAccessible(true);
        running.setBoolean(monitor, true);
        monitor.startStatusWatcher(dir);
        try {
            Files.writeString(dir.resolve("notes.txt"), "x");
            assertFalse(monitor.awaitJournalWrite(Duration.ofMillis(300)));

            Path journal = dir.resolve("Journal.2026-12-25T000000.01.log");
            Files.writeString(journal, "{}\n");
            assertTrue(monitor.awaitJournalWrite(Duration.ofSeconds(10)));
            while (monitor.awaitJournalWrite(Duration.ofMillis(300))) {
                // let the create/modify notifications settle
            }

            Files.writeString(journal, "{}\n", StandardOpenOption.APPEND);
            assertTrue(monitor.awaitJournalWrite(Duration.ofSeconds(10)));
        } finally {
            monitor.shutdown();
        }
    }
}
