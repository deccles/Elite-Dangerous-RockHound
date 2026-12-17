package org.dce.ed.cache;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

/**
 * Rescans run inside the live app. Their replay modes must only apply to the rescan's own thread, or
 * the live journal thread drops real FSD jumps while a rescan is running.
 */
class SystemCacheReplayModeThreadTest {

    @Test
    void replayModesDoNotLeakToOtherThreads() throws Exception {
        boolean[] prev = SystemCache.setReplayModesOnCurrentThread(true, true);
        try {
            assertTrue(SystemCache.isBulkSystemWrite());
            assertTrue(SystemCache.isJournalReplaceSystemWrite());

            AtomicBoolean otherBulk = new AtomicBoolean(true);
            AtomicBoolean otherReplace = new AtomicBoolean(true);
            Thread live = new Thread(() -> {
                otherBulk.set(SystemCache.isBulkSystemWrite());
                otherReplace.set(SystemCache.isJournalReplaceSystemWrite());
            });
            live.start();
            live.join();
            assertFalse(otherBulk.get(), "live thread must not see bulk mode");
            assertFalse(otherReplace.get(), "live thread must not see replace mode");
        } finally {
            SystemCache.restoreReplayModesOnCurrentThread(prev);
        }
        assertFalse(SystemCache.isBulkSystemWrite());
        assertFalse(SystemCache.isJournalReplaceSystemWrite());
    }
}
