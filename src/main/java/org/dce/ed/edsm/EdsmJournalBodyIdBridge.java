package org.dce.ed.edsm;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Maps EDSM internal body ids to Elite journal {@code BodyID} values. EDSM uses its database primary key per body;
 * the journal always uses {@code 0} for the arrival star (system name with no numeric suffix).
 */
public final class EdsmJournalBodyIdBridge {

    private EdsmJournalBodyIdBridge() {
    }

    public static boolean isArrivalStar(BodiesResponse.Body remote, String systemName) {
        if (remote == null || systemName == null || remote.type == null || remote.name == null) {
            return false;
        }
        if (!"Star".equalsIgnoreCase(remote.type)) {
            return false;
        }
        return remote.name.trim().equalsIgnoreCase(systemName.trim());
    }

    /**
     * The real journal {@code BodyID} for this EDSM row: EDSM's {@code bodyId} when present, else
     * {@code 0} for the arrival star, else {@code null}. Never the EDSM primary key.
     */
    public static Integer journalBodyId(BodiesResponse.Body remote, String systemName) {
        if (remote == null) {
            return null;
        }
        if (remote.bodyId != null && remote.bodyId.intValue() >= 0) {
            return remote.bodyId;
        }
        if (isArrivalStar(remote, systemName)) {
            return 0;
        }
        return null;
    }

    /**
     * Journal {@code BodyID} to use when merging this EDSM row into {@link org.dce.ed.state.SystemState}.
     * Prefers {@link #journalBodyId}; falls back to the EDSM id only for rows with no {@code bodyId}
     * (standalone EDSM display, where keys just need to be unique).
     */
    public static Integer resolveJournalBodyId(BodiesResponse.Body remote, String systemName) {
        if (remote == null) {
            return null;
        }
        Integer journalId = journalBodyId(remote, systemName);
        if (journalId != null) {
            return journalId;
        }
        Integer edsmId = safeToInt(remote.id);
        if (edsmId == null) {
            return null;
        }
        if (isArrivalStar(remote, systemName)) {
            return 0;
        }
        return edsmId;
    }

    /**
     * EDSM star parent ids that refer to the arrival star should use journal {@code BodyID 0} in parent refs.
     */
    public static Map<Integer, Integer> buildEdsmToJournalIdMap(String systemName, List<BodiesResponse.Body> bodies) {
        Map<Integer, Integer> map = new HashMap<>();
        if (systemName == null || systemName.isBlank() || bodies == null) {
            return map;
        }
        for (BodiesResponse.Body b : bodies) {
            if (!isArrivalStar(b, systemName)) {
                continue;
            }
            // With a journal bodyId, EDSM "parents" already hold journal BodyIDs: remapping by the
            // EDSM primary key would corrupt any parent id that happens to equal it.
            if (b.bodyId != null) {
                continue;
            }
            Integer edsmId = safeToInt(b.id);
            if (edsmId != null && edsmId.intValue() != 0) {
                map.put(edsmId, 0);
            }
        }
        return map;
    }

    public static int remapStarParentId(int edsmStarId, Map<Integer, Integer> edsmToJournal) {
        if (edsmToJournal != null) {
            Integer mapped = edsmToJournal.get(edsmStarId);
            if (mapped != null) {
                return mapped.intValue();
            }
        }
        return edsmStarId;
    }

    static Integer safeToInt(long v) {
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            return null;
        }
        return (int) v;
    }
}
