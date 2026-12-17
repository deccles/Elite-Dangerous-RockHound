package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.swing.SwingUtilities;

import org.dce.ed.market.GalacticAveragePrices;
import org.dce.ed.mining.ProspectorLogBackend;
import org.dce.ed.mining.ProspectorLogRow;
import org.dce.ed.mining.ProspectorWriteResult;
import org.dce.ed.tts.PollyTtsCached;
import org.dce.ed.tts.TtsSprintf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Mining log writes run on the single mining writer thread: a slow backend must not block the EDT, and rows that
 * are still being written must already count for run / asteroid resolution.
 */
class MiningLogWriterThreadTest {

    static {
        TestEnvironment.ensureTestIsolation();
    }

    @AfterEach
    void clearStatusSinks() {
        MiningTabPanel.clearMiningSheetsStatusSinksForTests();
    }

    @Test
    void slowUpsert_runsOffEdt_andQueuedRowsCountForRunResolution() throws Exception {
        // Keep status-bar updates in memory instead of touching the real overlay status.
        MiningTabPanel.setMiningSheetsStatusSinksForTests(msg -> { }, () -> { });

        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch writeStarted = new CountDownLatch(1);
        AtomicReference<String> writeThread = new AtomicReference<>();
        ProspectorLogBackend backend = new ProspectorLogBackend() {
            @Override
            public void appendRows(List<ProspectorLogRow> rows) {
            }

            @Override
            public List<ProspectorLogRow> loadRows() {
                return List.of();
            }

            @Override
            public void updateRunEndTime(String commander, int run, Instant endTime) {
            }

            @Override
            public ProspectorWriteResult upsertRowsResult(List<ProspectorLogRow> rows) {
                writeThread.set(Thread.currentThread().getName());
                writeStarted.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ProspectorWriteResult.ok();
            }
        };

        MiningTabPanel panel = new MiningTabPanel(GalacticAveragePrices.loadDefault(), () -> false,
                new TtsSprintf(new PollyTtsCached()), () -> backend);

        ProspectorLogRow row = new ProspectorLogRow(7, "C", "Sol > Ring", Instant.parse("2026-03-25T10:15:30Z"),
                "Platinum", 20, 0, 1, 1, "-", "", "", 0, null, null, "");

        long[] elapsedMs = new long[1];
        SwingUtilities.invokeAndWait(() -> {
            long t0 = System.nanoTime();
            panel.submitMiningWrite(List.of(row), b -> b.upsertRowsResult(List.of(row)));
            elapsedMs[0] = (System.nanoTime() - t0) / 1_000_000L;
        });
        assertTrue(elapsedMs[0] < 1_000, "submit must not wait for the backend (took " + elapsedMs[0] + " ms)");
        assertTrue(writeStarted.await(10, TimeUnit.SECONDS), "write should start on the writer thread");
        assertEquals("EDO-MiningLogWriter", writeThread.get());

        // While the write is blocked, run resolution already sees the queued row.
        List<List<ProspectorLogRow>> seen = new java.util.ArrayList<>();
        SwingUtilities.invokeAndWait(() -> seen.add(panel.loadRowsForRunResolution()));
        assertTrue(seen.get(0).contains(row), "in-flight row must be visible to run resolution");

        release.countDown();
        panel.awaitMiningWritesForTests();

        // After success it stays visible (folded into the cache), exactly once.
        seen.clear();
        SwingUtilities.invokeAndWait(() -> seen.add(panel.loadRowsForRunResolution()));
        assertEquals(1, seen.get(0).stream().filter(r -> r == row).count());
    }
}
