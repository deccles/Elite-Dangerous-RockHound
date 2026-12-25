package org.dce.ed.exobiology;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.dce.ed.cache.CachedSystem;
import org.dce.ed.cache.SystemCache;
import org.dce.ed.session.EdoSessionState;
import org.dce.ed.util.FirstBonusHelper;

/**
 * Startup correction for sales and deaths the running overlay did not process: un-ticks scans a death wiped and
 * recomputes the unsold total. Does nothing when the cache already agrees with the journal.
 */
public final class OrganicDataCatchUp {

    private OrganicDataCatchUp() {
    }

    /** @param previousImport journal position before this startup's import */
    public static void run(Path journalDirectory, Instant previousImport) {
        try {
            OrganicDataLedger ledger = OrganicDataLedger.fromJournals(journalDirectory, null);
            if (!ledger.isBoundarySeen()) {
                return;
            }
            SystemCache cache = SystemCache.getInstance();
            boolean stale = previousImport != null && !ledger.lastBoundary().isBefore(previousImport);
            Set<Long> systems = new LinkedHashSet<>();
            ledger.lost().forEach(s -> systems.add(Long.valueOf(s.systemAddress())));
            for (Long addr : systems) {
                stale |= cache.forgetBioSamples(addr.longValue(),
                        OrganicDataLedger.namesByBody(ledger.lost(), addr.longValue()));
            }
            for (Map.Entry<OrganicDataLedger.Sample, Integer> e : ledger.restarted().entrySet()) {
                stale |= cache.restartBioSamples(e.getKey().systemAddress(), e.getKey().bodyId(),
                        e.getKey().displayName(), e.getValue().intValue());
            }
            if (!stale) {
                return;
            }
            EdoSessionState session = cache.loadEdoSessionState();
            session.setExobiologyCreditsTotalUnsold(Long.valueOf(estimateTotal(cache, ledger.held())));
            cache.saveEdoSessionState(session);
        } catch (Exception ex) {
            System.err.println("[EDO] Exobiology catch-up failed: " + ex.getMessage());
        }
    }

    private static long estimateTotal(SystemCache cache, List<OrganicDataLedger.Sample> held) {
        long total = 0L;
        for (OrganicDataLedger.Sample s : held) {
            if (!s.complete()) {
                continue;
            }
            boolean firstBonus = false;
            CachedSystem cs = cache.get(s.systemAddress(), null);
            if (cs != null && cs.bodies != null) {
                firstBonus = cs.bodies.stream().anyMatch(b -> b != null && b.bodyId == s.bodyId()
                        && FirstBonusHelper.firstBonusApplies(b));
            }
            int space = s.displayName().indexOf(' ');
            String genus = space < 0 ? s.displayName() : s.displayName().substring(0, space);
            Long payout = ExobiologyData.estimatePayout(genus, s.displayName(), firstBonus);
            if (payout != null) {
                total += Math.max(0L, payout.longValue());
            }
        }
        return total;
    }
}
