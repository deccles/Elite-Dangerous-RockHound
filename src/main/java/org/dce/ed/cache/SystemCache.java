package org.dce.ed.cache;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.prefs.Preferences;

import org.dce.ed.OverlayFrame;
import org.dce.ed.edsm.BodiesResponse;
import org.dce.ed.edsm.EdsmJournalBodyIdBridge;
import org.dce.ed.exobiology.ExobiologyData.BioCandidate;
import org.dce.ed.state.BodyInfo;
import org.dce.ed.state.SystemState;
import org.dce.ed.session.EdoSessionState;
import org.dce.ed.systemmodel.SystemModelService;
import org.dce.systemmodel.build.SystemModelBuilder;
import org.dce.systemmodel.model.SystemModel;
import org.dce.systemmodel.snapshot.SystemSnapshot;
import org.dce.ed.util.RingGeometryUtil;
import org.dce.ed.util.RingSummaryFormatter;
import org.dce.ed.util.ExplorationBodyCredits;
import org.dce.ed.util.ValuableBodyExplorationEstimate;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
/**
 * SQLite-backed cache of star systems (bodies in {@code systems.payload_json}),
 * plus a singleton {@code overlay_global_state} row for commander-global values and the
 * current-system pointer (see {@link #getCacheDataDirectory()}).
 * <p>
 * <b>Current system:</b> {@code overlay_global_state} holds {@code current_system_address} /
 * {@code current_system_name}, updated on {@link #storeSystem} (unless bulk rescan).
 * {@link #loadLastSystem()} uses that pointer first, then the newest {@code systems} row.
 * Commander / overlay session is stored in {@code overlay_global_state.session_json} (see {@link #loadEdoSessionState()}).
 */



public final class SystemCache implements SystemStore {
    public record EdsmQueryCacheRecord(long queriedAtEpochMillis, int statusCode,
            String contentType, String body) {
    }
    private static final double METRES_PER_AU = 149_597_870_700.0;
    private CachedSystem lastLoadedSystem;

    private static final String CACHE_DB_FILE_NAME = "ed-overlay-systems-v1.db";

    /**
     * Single-row table for app-wide cache fields (not per-star-system), e.g. unsold exobiology credits.
     */
    private static final String SQLITE_GLOBAL_TABLE = "overlay_global_state";

    public static final String CACHE_DB_PATH_PROPERTY = "edo.cacheDbFile";
    /**
     * Optional directory for cache data; default is the parent of the SQLite DB file.
     */
    public static final String CACHE_DATA_DIR_PROPERTY = "edo.cacheDir";

    private static final String LEGACY_SESSION_FILE_NAME = "edo-session.json";
    private static final String PREF_KEY_EXO_CREDITS_TOTAL = "exo.creditsTotal";
    /** After migration, global row only stores schema_version + session_json. */
    private static final int GLOBAL_SCHEMA_SLIM = 3;

    private final Gson sessionGson = new GsonBuilder().create();
    /**
     * When {@code true}, {@link #storeSystem} skips updating the session header in {@code overlay_global_state}
     * (bulk journal rescan).
     */
    public static final String CACHE_BULK_SYSTEM_WRITE_PROPERTY = "edo.cache.bulkSystemWrite";
    /**
     * When {@code true}, {@link #storeSystem} replaces the on-disk system row from replayed journal state only
     * (no union with previous cache bodies or merge-back of sparse fields).
     */
    public static final String CACHE_JOURNAL_REPLACE_SYSTEM_WRITE_PROPERTY = "edo.cache.journalReplaceSystemWrite";

    private static final SystemCache INSTANCE = new SystemCache();

    private final Gson gson;
    private final Path cacheDbPath;
    private Connection sqliteConnection;
    private boolean sqliteReady;
    private long lastUpdatedAtMs;
    private boolean sessionBlobMigrationChecked;

    private SystemCache() {
        this.gson = new GsonBuilder()
                .setPrettyPrinting()
                .serializeSpecialFloatingPointValues()
                .create();
        this.cacheDbPath = resolveDbPath();
        this.sqliteReady = initializeSqlite();
    }

    /**
     * Deletes the SQLite system/body cache database and resets the singleton connection,
     * including commander {@code session_json}. Prefer
     * {@link #clearAndDeleteOnDiskPreservingSession()} for full journal rescans that must keep
     * overlay setup (goals, routes, missions).
     */
    @Override
    public synchronized void clearAndDeleteOnDisk() {
        clearAndDeleteOnDisk(false);
    }

    /**
     * Like {@link #clearAndDeleteOnDisk()}, but snapshots and restores {@code session_json} so a
     * full journal rescan does not erase commander overlay setup.
     */
    public synchronized void clearAndDeleteOnDiskPreservingSession() {
        clearAndDeleteOnDisk(true);
    }

    private synchronized void clearAndDeleteOnDisk(boolean preserveSessionJson) {
        System.out.println("Delete cache DB " + cacheDbPath);
        String preservedSessionJson = null;
        if (preserveSessionJson) {
            try {
                if (sqliteReady && sqliteConnection != null && globalStateHasColumn("session_json")) {
                    preservedSessionJson = sqliteReadSessionJsonRaw();
                }
            } catch (Exception ex) {
                System.err.println("SystemCache: could not snapshot session_json before cache wipe: "
                        + ex.getMessage());
            }
        }
        lastLoadedSystem = null;
        try {
            if (sqliteConnection != null) {
                sqliteConnection.close();
            }
        } catch (SQLException ignored) {
        }
        sqliteConnection = null;
        sqliteReady = false;
        sessionBlobMigrationChecked = false;
        try {
            Files.deleteIfExists(cacheDbPath);
        } catch (IOException ex) {
            System.err.println("SystemCache: failed to delete sqlite cache file " + cacheDbPath + ": " + ex.getMessage());
        }
        try {
            Path wal = cacheDbPath.resolveSibling(cacheDbPath.getFileName().toString() + "-wal");
            Path shm = cacheDbPath.resolveSibling(cacheDbPath.getFileName().toString() + "-shm");
            Files.deleteIfExists(wal);
            Files.deleteIfExists(shm);
        } catch (IOException ignored) {
        }
        sqliteReady = initializeSqlite();
        if (preservedSessionJson != null && !preservedSessionJson.isBlank()) {
            try {
                writeSessionJsonRaw(preservedSessionJson);
                System.out.println("SystemCache: restored session_json after cache wipe ("
                        + preservedSessionJson.length() + " chars).");
            } catch (Exception ex) {
                System.err.println("SystemCache: failed to restore session_json after cache wipe: "
                        + ex.getMessage());
            }
        }
    }

    public static SystemCache getInstance() {
        return INSTANCE;
    }

    public synchronized EdsmQueryCacheRecord getEdsmQueryCache(String queryKey) {
        if (!sqliteReady || sqliteConnection == null || queryKey == null || queryKey.isBlank()) {
            return null;
        }
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "SELECT queried_at, http_status, content_type, response_body "
                        + "FROM edsm_query_cache WHERE query_key = ?")) {
            ps.setString(1, queryKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new EdsmQueryCacheRecord(
                        rs.getLong("queried_at"),
                        rs.getInt("http_status"),
                        rs.getString("content_type"),
                        rs.getString("response_body"));
            }
        } catch (SQLException ex) {
            System.err.println("SystemCache: EDSM query cache read failed: " + ex.getMessage());
            return null;
        }
    }

    public synchronized void putEdsmQueryCache(String queryKey, long queriedAtEpochMillis,
            int statusCode, String contentType, String body) {
        if (!sqliteReady || sqliteConnection == null || queryKey == null || queryKey.isBlank()) {
            return;
        }
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "INSERT INTO edsm_query_cache "
                        + "(query_key, queried_at, http_status, content_type, response_body) "
                        + "VALUES (?, ?, ?, ?, ?) "
                        + "ON CONFLICT(query_key) DO UPDATE SET "
                        + "queried_at = excluded.queried_at, "
                        + "http_status = excluded.http_status, "
                        + "content_type = excluded.content_type, "
                        + "response_body = excluded.response_body")) {
            ps.setString(1, queryKey);
            ps.setLong(2, queriedAtEpochMillis);
            ps.setInt(3, statusCode);
            ps.setString(4, contentType);
            ps.setString(5, body);
            ps.executeUpdate();
        } catch (SQLException ex) {
            System.err.println("SystemCache: EDSM query cache write failed: " + ex.getMessage());
        }
    }

    /**
     * Absolute path of the SQLite file used by this JVM's cache singleton—the same file the overlay opened
     * when the singleton first initialized. In-process tools should prefer this over {@link #getSqliteCacheDbPath()}
     * alone so the browser targets the live cache path, and calling {@link #getInstance()} first ensures the file exists.
     */
    public Path getCacheDbPath() {
        return cacheDbPath;
    }

    /**
     * True if the {@code systems} table has at least one row. Used when the journal import cursor exists but the
     * SQLite file was replaced or deleted: incremental rescan would otherwise replay only events after the cursor
     * and leave the cache nearly empty.
     */
    public synchronized boolean hasAnyCachedSystems() {
        if (!sqliteReady || sqliteConnection == null) {
            return false;
        }
        try (PreparedStatement ps = sqliteConnection.prepareStatement("SELECT 1 FROM systems LIMIT 1");
             ResultSet rs = ps.executeQuery()) {
            return rs.next();
        } catch (SQLException ex) {
            System.err.println("SystemCache: hasAnyCachedSystems failed: " + ex.getMessage());
            return false;
        }
    }

    public static CachedSystem load() throws IOException {
        return getInstance().loadLastSystem();
    }

    @Override
    public synchronized CachedSystem loadLastSystem() throws IOException {
        if (!sqliteReady) {
            return null;
        }
        CachedSystem cs = sqliteLoadLastSystem();
        lastLoadedSystem = cs;
        return cs;
    }

    /**
     * Unsold exobiology credits total as persisted on disk ({@code overlay_global_state}).
     */
    public synchronized Long getPersistedExobiologyCreditsTotalUnsold() {
        if (!sqliteReady) {
            return null;
        }
        EdoSessionState s = loadEdoSessionState();
        return s.getExobiologyCreditsTotalUnsold();
    }

    /**
     * Load commander/overlay session from SQLite ({@code session_json}), migrating once from legacy file/columns if needed.
     */
    public synchronized EdoSessionState loadEdoSessionState() {
        if (!sqliteReady) {
            return new EdoSessionState();
        }
        try {
            ensureSessionMigratedAndLoaded();
            String json = sqliteReadSessionJsonRaw();
            if (json == null || json.isBlank()) {
                EdoSessionState empty = new EdoSessionState();
                empty.setVersion(2);
                writeSessionJsonToDb(empty);
                tryRebuildSlimGlobalTableIfNeeded();
                return empty;
            }
            EdoSessionState parsed = sessionGson.fromJson(json, EdoSessionState.class);
            return parsed != null ? parsed : new EdoSessionState();
        } catch (Exception e) {
            System.err.println("SystemCache: loadEdoSessionState failed: " + e.getMessage());
            return new EdoSessionState();
        }
    }

    /**
     * Persist full commander/overlay session (replaces {@code session_json}).
     */
    public synchronized void saveEdoSessionState(EdoSessionState state) {
        if (!sqliteReady || state == null) {
            return;
        }
        try {
            ensureSessionMigratedAndLoaded();
            preserveCacheOwnedCurrentSystemPointer(state);
            warnIfClearingCarrierParkedBodyId(state);
            writeSessionJsonToDb(state);
            tryRebuildSlimGlobalTableIfNeeded();
        } catch (Exception e) {
            System.err.println("SystemCache: saveEdoSessionState failed: " + e.getMessage());
        }
    }

    /**
     * Full UI-session saves are based on a previously loaded snapshot and may race a journal jump update.
     * Once the cache owns a current-system pointer, only the cache/journal merge path may change it.
     */
    private void preserveCacheOwnedCurrentSystemPointer(EdoSessionState incoming) {
        try {
            String json = sqliteReadSessionJsonRaw();
            if (json == null || json.isBlank()) {
                return;
            }
            EdoSessionState existing = sessionGson.fromJson(json, EdoSessionState.class);
            if (existing == null) {
                return;
            }
            Long address = existing.getCacheLastSystemAddress();
            String name = existing.getCacheLastSystemName();
            if (address != null && address.longValue() != 0L) {
                incoming.setCacheLastSystemAddress(address);
            }
            if (name != null && !name.isBlank()) {
                incoming.setCacheLastSystemName(name);
            }
        } catch (Exception ex) {
            System.err.println("SystemCache: could not preserve cache current-system pointer: " + ex.getMessage());
        }
    }

    /** Cache/journal-owned save path; unlike a UI snapshot save, this may advance the current-system pointer. */
    private synchronized void saveEdoSessionStateFromCache(EdoSessionState state) {
        if (!sqliteReady || state == null) {
            return;
        }
        try {
            ensureSessionMigratedAndLoaded();
            warnIfClearingCarrierParkedBodyId(state);
            writeSessionJsonToDb(state);
            tryRebuildSlimGlobalTableIfNeeded();
        } catch (Exception e) {
            System.err.println("SystemCache: cache-owned session save failed: " + e.getMessage());
        }
    }

    /**
     * If SQLite already had a fleet-carrier parked body id and the new blob would drop it to null, log loudly.
     * Gson omits null fields, so this catches accidental wipes from partial session updates.
     */
    private void warnIfClearingCarrierParkedBodyId(EdoSessionState incoming) {
        try {
            String json = sqliteReadSessionJsonRaw();
            if (json == null || json.isBlank()) {
                return;
            }
            EdoSessionState existing = sessionGson.fromJson(json, EdoSessionState.class);
            Integer previous = existing != null ? existing.getCarrierParkedBodyId() : null;
            if (previous != null && incoming.getCarrierParkedBodyId() == null) {
                System.err.println("[EDO] ERROR: commander session_json would clear carrierParkedBodyId (was "
                        + previous + ", incoming is null). Thread=" + Thread.currentThread().getName()
                        + ". Check saveEdoSessionState / mergeCommanderSessionFromReplayedState callers.");
            }
        } catch (Exception ignored) {
            // never block persistence
        }
    }

    /**
     * Merges commander session fields (docked, carrier orbit, exo credits, cache pointers) from a replayed
     * {@link SystemState} into {@code overlay_global_state.session_json}. Journal rescan calls this after replay
     * because {@link #storeSystem(SystemState)} can be skipped when the replayed snapshot has no valid
     * system name/address, even though carrier fields were learned from {@code CarrierLocation} / {@code CarrierJump}.
     */
    public synchronized void mergeCommanderSessionFromReplayedState(SystemState state) {
        mergeEdoSessionBlobFromStoreSystem(state);
    }

    public static Path getLegacySessionJsonPath() {
        return getCacheDataDirectory().resolve(LEGACY_SESSION_FILE_NAME);
    }

    private static String canonicalName(String name) {
        return (name == null) ? null : name.toLowerCase(Locale.ROOT);
    }

    /** Deep copy for retaining persisted {@code ScanBaryCentre} rows across session saves. */
    private CachedBody copyCachedBody(CachedBody src) {
        if (src == null) {
            return null;
        }
        return gson.fromJson(gson.toJson(src), CachedBody.class);
    }

    @Override
    public synchronized CachedSystem get(long systemAddress, String systemName) {
        if (!sqliteReady) {
            return null;
        }
        return sqliteGet(systemAddress, systemName);
    }

    /**
     * Stores/updates a cached system and persists to disk.
     */
    @Override
    public synchronized void put(long systemAddress,
            String systemName,
            double starPos[],
            Integer totalBodies,
            Integer nonBodyCount,
            Double fssProgress,
            Boolean allBodiesFound,
            Long exobiologyCreditsTotalUnsold,
            List<CachedBody> bodies) {
        put(systemAddress, systemName, starPos, totalBodies, nonBodyCount, fssProgress, allBodiesFound,
                exobiologyCreditsTotalUnsold, bodies, null, null);
    }

    public synchronized void put(long systemAddress,
            String systemName,
            double starPos[],
            Integer totalBodies,
            Integer nonBodyCount,
            Double fssProgress,
            Boolean allBodiesFound,
            Long exobiologyCreditsTotalUnsold,
            List<CachedBody> bodies,
            String modelSnapshotJson,
            String modelState) {
        if (!sqliteReady) {
            return;
        }
        if ((systemAddress == 0L) && (systemName == null || systemName.isEmpty())) {
            return;
        }
        CachedSystem cs = sqliteGet(systemAddress, systemName);
        if (cs == null) {
            cs = new CachedSystem();
        }
        cs.starPos = starPos;
        cs.systemAddress = systemAddress;
        cs.systemName = systemName;
        cs.totalBodies = totalBodies;
        cs.nonBodyCount = nonBodyCount;
        cs.fssProgress = fssProgress;
        cs.allBodiesFound = allBodiesFound;
        if (cs.bodies == null) {
            cs.bodies = new ArrayList<>();
        }
        if (bodies != null && !bodies.isEmpty()) {
            for (CachedBody newBody : bodies) {
                boolean merged = false;
                for (int i = 0; i < cs.bodies.size(); i++) {
                    CachedBody existing = cs.bodies.get(i);
                    boolean idMatch = (newBody.bodyId >= 0 && existing.bodyId >= 0 && newBody.bodyId == existing.bodyId);
                    boolean nameMatch = (newBody.name != null && !newBody.name.isEmpty() && newBody.name.equals(existing.name));
                    if (idMatch || nameMatch) {
                        int mergedBio = Math.max(existing.getNumberOfBioSignals(), newBody.getNumberOfBioSignals());
                        newBody.setNumberOfBioSignals(mergedBio);
                        cs.bodies.set(i, newBody);
                        merged = true;
                        break;
                    }
                }
                if (!merged) {
                    cs.bodies.add(newBody);
                }
            }
        }
        if (modelSnapshotJson != null) {
            cs.modelSnapshotJson = modelSnapshotJson;
            cs.journalEventLogJson = modelSnapshotJson;
        }
        if (modelState != null) {
            cs.modelState = modelState;
        }
        sqliteUpsert(cs);
        lastLoadedSystem = cs;
    }

    
    /**
     * Un-ticks species whose samples were lost before they were sold. Needed besides
     * {@link BodyInfo#forgetBioSamples}: {@link #storeSystem} keeps cached progress a live body no longer has.
     *
     * @return true when something was still ticked
     */
    public synchronized boolean forgetBioSamples(long systemAddress, Map<Integer, List<String>> namesByBody) {
        CachedSystem cs = systemAddress == 0L ? null : get(systemAddress, null);
        if (cs == null || cs.bodies == null) {
            return false;
        }
        boolean changed = false;
        for (CachedBody b : cs.bodies) {
            List<String> names = b == null ? null : namesByBody.get(Integer.valueOf(b.bodyId));
            if (names == null) {
                continue;
            }
            for (String name : names) {
                if (b.bioSampleCountsByDisplayName != null) {
                    changed |= b.bioSampleCountsByDisplayName.remove(name) != null;
                }
                if (b.analysedBioDisplayNames != null) {
                    changed |= b.analysedBioDisplayNames.remove(name);
                }
                if (b.unconfirmedBioCompletions != null) {
                    changed |= b.unconfirmedBioCompletions.remove(name) != null;
                }
                if (name.equals(b.activeIncompleteBioKey)) {
                    b.activeIncompleteBioKey = null;
                    changed = true;
                }
                List<CachedBody.BioSamplePoint> pins = b.bioSamplePointsByDisplayName == null
                        ? null : b.bioSamplePointsByDisplayName.remove(name);
                if (pins != null && !pins.isEmpty()) {
                    if (b.abandonedBioSamplePointsByDisplayName == null) {
                        b.abandonedBioSamplePointsByDisplayName = new HashMap<>();
                    }
                    b.abandonedBioSamplePointsByDisplayName.put(name, pins);
                    changed = true;
                }
            }
        }
        if (changed) {
            sqliteUpsert(cs);
        }
        return changed;
    }

    /**
     * Replaces a completed tick with the samples taken since the completed ones were lost.
     *
     * @return true when the species was still ticked as complete
     */
    public synchronized boolean restartBioSamples(long systemAddress, int bodyId, String name, int samples) {
        CachedSystem cs = systemAddress == 0L ? null : get(systemAddress, null);
        if (cs == null || cs.bodies == null || cs.bodies.stream().noneMatch(b -> b != null && b.bodyId == bodyId
                && b.analysedBioDisplayNames != null && b.analysedBioDisplayNames.contains(name))) {
            return false;
        }
        forgetBioSamples(systemAddress, Map.of(Integer.valueOf(bodyId), List.of(name)));
        cs = get(systemAddress, null);
        for (CachedBody b : cs.bodies) {
            if (b != null && b.bodyId == bodyId) {
                if (b.bioSampleCountsByDisplayName == null) {
                    b.bioSampleCountsByDisplayName = new HashMap<>();
                }
                b.bioSampleCountsByDisplayName.put(name, Integer.valueOf(samples));
                b.activeIncompleteBioKey = name;
            }
        }
        sqliteUpsert(cs);
        return true;
    }

    @Override
    public void loadInto(SystemState state, CachedSystem cs) {
        if (state == null || cs == null) {
            return;
        }

        state.setSystemName(cs.systemName);
        state.setSystemAddress(cs.systemAddress);
        state.setVisitedByMe(true);
        state.setStarPos(cs.starPos);
        state.resetBodies();

        state.setTotalBodies(cs.totalBodies);
        state.setNonBodyCount(cs.nonBodyCount);
        state.setFssProgress(cs.fssProgress);
        state.setAllBodiesFound(cs.allBodiesFound);
        if (sqliteReady) {
            EdoSessionState sess = loadEdoSessionState();
            if (sess.getExobiologyCreditsTotalUnsold() != null) {
                state.setExobiologyCreditsTotalUnsold(sess.getExobiologyCreditsTotalUnsold());
            }
            if (sess.getDocked() != null) {
                state.setDocked(sess.getDocked().booleanValue());
            }
        }
        restoreJournalEventLogFromCachedSystem(state, cs);
        if (cs.bodies == null) {
            return;
        }
        for (CachedBody cb : cs.bodies) {
            BodyInfo info = new BodyInfo();
            info.setBodyName(cb.name);
            info.setStarSystem(cb.starSystem);
            info.setStarPos(state.getStarPos());
            info.setBodyShortName(state.computeShortName(cb.starSystem, cb.name));
            info.setBodyId(cb.bodyId);
            info.setDistanceLs(cb.distanceLs);
            info.setGravityMS(cb.gravityMS);
            info.setSurfacePressure(cb.surfacePressure);
            
            info.setLandable(cb.landable);
            info.setHasBio(cb.hasBio);
            info.setHasGeo(cb.hasGeo);
            info.setHighValue(cb.highValue);
            info.setValuableBodyExplorationCredits(cb.valuableBodyExplorationCredits);
            info.setTerraformState(cb.terraformState);
            info.setMassEm(cb.massEm);
            info.setAtmoOrType(cb.atmoOrType);
            info.setPlanetClass(cb.planetClass);
            info.setAtmosphere(cb.atmosphere);
            if (cb.atmosphereComposition != null && !cb.atmosphereComposition.isEmpty()) {
                info.setAtmosphereComposition(cb.atmosphereComposition);
            }
            info.setSurfaceTempK(cb.surfaceTempK);
            info.setScanBarycentreRow(cb.scanBarycentreRow);
            info.setEdsmFssBackfill(cb.edsmFssBackfill);
            info.setOrbitalPeriod(cb.orbitalPeriod);
            info.setSemiMajorAxisM(cb.semiMajorAxisM);
            info.setEccentricity(cb.eccentricity);
            info.setOrbitalInclination(cb.orbitalInclination);
            info.setPeriapsis(cb.periapsis);
            info.setAscendingNode(cb.ascendingNode);
            info.setMeanAnomaly(cb.meanAnomaly);
            info.setOrbitalEpochMillis(cb.orbitalEpochMillis);
            info.setVolcanism(cb.volcanism);
            info.setNumberOfBioSignals(cb.getNumberOfBioSignals());
            info.setDiscoveryCommander(cb.discoveryCommander);

            info.setNebula(cb.nebula);
            info.setParentStar(cb.parentStar);
            info.setParentStarBodyId(cb.parentStarBodyId);
            info.setImmediateParentBodyId(cb.immediateParentBodyId);
            if (cb.journalParentRefs != null && !cb.journalParentRefs.isEmpty()) {
                info.setJournalParentRefs(new ArrayList<>(cb.journalParentRefs));
            }
            info.setStarType(cb.starType);
            
            info.setWasMapped(cb.wasMapped);
            info.setWasDiscovered(cb.wasDiscovered);
            info.setWasFootfalled(cb.wasFootfalled);
            if (cb.analysedBioDisplayNames != null && !cb.analysedBioDisplayNames.isEmpty()) {
                info.setAnalysedBioDisplayNames(new java.util.HashSet<>(cb.analysedBioDisplayNames));
            }
            if (cb.unconfirmedBioCompletions != null && !cb.unconfirmedBioCompletions.isEmpty()) {
                info.setUnconfirmedBioCompletions(cb.unconfirmedBioCompletions);
            }
            boolean hasBioProgress = (cb.bioSampleCountsByDisplayName != null
                    && !cb.bioSampleCountsByDisplayName.isEmpty())
                    || (cb.abandonedBioSamplePointsByDisplayName != null
                    && !cb.abandonedBioSamplePointsByDisplayName.isEmpty());
            if (hasBioProgress) {
                if (cb.bioSampleCountsByDisplayName != null && !cb.bioSampleCountsByDisplayName.isEmpty()) {
                    info.setBioSampleCounts(cb.bioSampleCountsByDisplayName);
                }
                if (cb.abandonedBioSamplePointsByDisplayName != null
                        && !cb.abandonedBioSamplePointsByDisplayName.isEmpty()) {
                    Map<String, List<BodyInfo.BioSamplePoint>> ab = new HashMap<>();
                    for (Map.Entry<String, List<CachedBody.BioSamplePoint>> e
                            : cb.abandonedBioSamplePointsByDisplayName.entrySet()) {
                        if (e.getValue() == null || e.getValue().isEmpty()) {
                            continue;
                        }
                        List<BodyInfo.BioSamplePoint> out = new ArrayList<>();
                        for (CachedBody.BioSamplePoint p : e.getValue()) {
                            out.add(new BodyInfo.BioSamplePoint(p.latitude, p.longitude));
                        }
                        ab.put(e.getKey(), out);
                    }
                    if (!ab.isEmpty()) {
                        info.setAbandonedBioSamplePoints(ab);
                    }
                }
                if (cb.activeIncompleteBioKey != null && !cb.activeIncompleteBioKey.isBlank()) {
                    info.setActiveIncompleteBioKey(cb.activeIncompleteBioKey);
                }
                if (cb.bioSamplePointsByDisplayName != null && !cb.bioSamplePointsByDisplayName.isEmpty()) {
                    Map<String, List<BodyInfo.BioSamplePoint>> pts = new HashMap<>();
                    for (Map.Entry<String, List<CachedBody.BioSamplePoint>> e
                            : cb.bioSamplePointsByDisplayName.entrySet()) {
                        if (e.getValue() == null || e.getValue().isEmpty()) {
                            continue;
                        }
                        List<BodyInfo.BioSamplePoint> out = new ArrayList<>();
                        for (CachedBody.BioSamplePoint p : e.getValue()) {
                            out.add(new BodyInfo.BioSamplePoint(p.latitude, p.longitude));
                        }
                        pts.put(e.getKey(), out);
                    }
                    info.setBioSamplePoints(pts);
                }
                org.dce.ed.exobiology.BioGenusSwitchRestorer.replayFromJournal(info);
                info.reconcileStalePartialBioState();
                info.sanitizeInflatedBioSampleCounts();
                info.inferLegacyAnalysedFromFullPins();
            }

            if (cb.predictions != null && !cb.predictions.isEmpty()) {
                info.setPredictions(new ArrayList<BioCandidate>(cb.predictions));
            }
            
            if (cb.observedGenusPrefixes != null && !cb.observedGenusPrefixes.isEmpty()) {
                info.setObservedGenusPrefixes(new java.util.HashSet<>(cb.observedGenusPrefixes));
            }
            if (cb.observedBioDisplayNames != null && !cb.observedBioDisplayNames.isEmpty()) {
                info.setObservedBioDisplayNames(new java.util.HashSet<>(cb.observedBioDisplayNames));
            }

            ExplorationBodyCredits.syncHighValueExplorationFromClassifiers(info);

            if (info.isPlanetaryBodyForRingDisplay()
                    && cb.ringReserveHumanized != null
                    && !cb.ringReserveHumanized.isBlank()) {
                info.setRingReserveHumanized(cb.ringReserveHumanized);
            }
            if (info.isPlanetaryBodyForRingDisplay()
                    && cb.ringTypes != null
                    && !cb.ringTypes.isEmpty()) {
                info.setRingSummaryLines(new ArrayList<>(cb.ringTypes));
            }
            if (cb.radius != null && cb.radius.doubleValue() > 0) {
                info.setRadius(cb.radius);
            }
            if (cb.axialTilt != null) {
                info.setAxialTilt(cb.axialTilt);
            }
            if (cb.planetaryRingBands != null && !cb.planetaryRingBands.isEmpty()) {
                info.setPlanetaryRingBands(new ArrayList<>(cb.planetaryRingBands));
            }
            state.getBodies().put(info.getBodyId(), info);
        }
    }
   
    /**
     * Merge EDSM bodies information into the current SystemState.
     *
     * If allowEdsmStandalone is true, EDSM bodies may create new BodyInfo entries.
     * If allowEdsmStandalone is false, EDSM bodies ONLY supplement existing local bodies:
     *   - We match by journal BodyID; EDSM arrival stars (name = system name) map to {@code BodyID 0}.
     *   - If there is no local body with the same BodyID, the EDSM body is ignored.
     */
    @Override
    public void mergeBodiesFromEdsm(SystemState state, BodiesResponse edsm) {
        mergeBodiesFromEdsm(state, edsm, false);
    }

    @Override
    public void mergeBodiesFromEdsm(SystemState state, BodiesResponse edsm, boolean allowEdsmStandalone) {
        if (state == null || edsm == null || edsm.bodies == null || edsm.bodies.isEmpty()) {
            return;
        }

        // If we don't already know how many bodies there are, use EDSM's list size.
        if (state.getTotalBodies() == null) {
            state.setTotalBodies(edsm.bodies.size());
        }

        // Star names by journal BodyID: EDSM "parents" refer to journal BodyIDs (EDSM "bodyId"),
        // never to EDSM's own "id" primary key.
        Map<Long, String> starNameByBodyId = new HashMap<>();
        // Legacy only: rows without a journal bodyId (e.g. old cached responses) used the EDSM id as
        // the key, with the arrival star mapped to 0. Rows with a bodyId need no parent remap.
        Map<Long, Integer> localBodyIdByEdsmId = new HashMap<>();
        for (BodiesResponse.Body b : edsm.bodies) {
            if (b == null) {
                continue;
            }
            Integer journalId = EdsmJournalBodyIdBridge.journalBodyId(b, state.getSystemName());
            if (b.type != null && b.type.equalsIgnoreCase("Star") && journalId != null) {
                starNameByBodyId.put(journalId.longValue(), b.name);
            }
            if (b.bodyId == null && EdsmJournalBodyIdBridge.isArrivalStar(b, state.getSystemName())) {
                localBodyIdByEdsmId.put(Long.valueOf(b.id), Integer.valueOf(0));
            }
        }

        Map<Integer, BodyInfo> local = state.getBodies();
        if (local == null) {
            return;
        }

        String sysName = state.getSystemName();
        if (sysName == null || sysName.isEmpty()) {
            sysName = edsm.name;
            if (sysName != null && !sysName.isEmpty()) {
                state.setSystemName(sysName);
            }
        }

        for (BodiesResponse.Body remote : edsm.bodies) {
            if (remote == null || remote.name == null || remote.name.isEmpty()) {
                continue;
            }

            // Journal BodyID from EDSM "bodyId" (never EDSM's "id" primary key). Rows without one
            // can only be matched by name, in the standalone branch below.
            Integer remoteBodyId = EdsmJournalBodyIdBridge.journalBodyId(remote, sysName);
            if (remoteBodyId == null) {
                // If we can't determine a BodyID, we can't "same-id" match.
                if (!allowEdsmStandalone) {
                    continue;
                }
            }

            BodyInfo info = null;

            if (remoteBodyId != null) {
                info = local.get(remoteBodyId);

                if (info == null) {
                    if (!allowEdsmStandalone) {
                        // EDSM can only supplement existing local bodies: drop unmatched.
                        continue;
                    }
                    info = new BodyInfo();
                    info.setBodyId(remoteBodyId);
                    info.setEdsmFssBackfill(true);
                    local.put(remoteBodyId, info);
                }
            } else {
                // Fallback: id is missing/unusable
                if (!allowEdsmStandalone) {
                    continue;
                }

                // Standalone allowed: match by name or create synthetic id
                info = findBodyByName(local, remote.name);
                if (info == null) {
                    info = new BodyInfo();
                    info.setBodyId(-1 * (local.size() + 1));
                    info.setEdsmFssBackfill(true);
                    local.put(info.getBodyId(), info);
                }
            }

            // Basic identity fields
            if (info.getBodyName() == null || info.getBodyName().isEmpty()) {
                info.setBodyName(remote.name);
            }

            if (sysName != null && !sysName.isEmpty()) {
                info.setStarSystem(sysName);
                if (info.getShortName() == null || info.getShortName().isEmpty()) {
                    info.setBodyShortName(state.computeShortName(sysName, remote.name));
                }
            }

            // Copy system starPos onto bodies (EDSM won't provide per-body starPos)
            if (info.getStarPos() == null && state.getStarPos() != null) {
                info.setStarPos(state.getStarPos());
            }

            if (remote.type != null && remote.type.equalsIgnoreCase("Star")) {
                if (info.getStarType() == null || info.getStarType().isEmpty()) {
                    String sc = parseStarClassFromEdsmSubType(remote.subType);
                    if (sc != null && !sc.isEmpty()) {
                        info.setStarType(sc);
                    }
                }
            }

            // Landable / gravity / radius / surface pressure
            if (remote.isLandable != null) {
                info.setLandable(remote.isLandable.booleanValue());
            }
            if (remote.gravity != null) {
                info.setGravityMS(remote.gravity);
            }
            if (remote.radius != null) {
                info.setRadius(remote.radius);
            }
            if (remote.getSurfacePressure() != null) {
                info.setSurfacePressure(remote.getSurfacePressure());
            }

            // Atmosphere / planet class
            if (remote.atmosphereType != null && !remote.atmosphereType.isEmpty()) {
                info.setAtmosphere(remote.atmosphereType);
                if (info.getAtmoOrType() == null || info.getAtmoOrType().isEmpty()) {
                    info.setAtmoOrType(remote.atmosphereType);
                }
            }
            if (remote.subType != null && !remote.subType.isEmpty()
                    && remote.type != null && remote.type.equalsIgnoreCase("Planet")) {
                info.setPlanetClass(remote.subType);
                if (info.getAtmoOrType() == null || info.getAtmoOrType().isEmpty()) {
                    info.setAtmoOrType(remote.subType);
                }
            }

            if (remote.terraformingState != null && !remote.terraformingState.isBlank()) {
                info.setTerraformState(remote.terraformingState);
            }
            if (remote.earthMasses != null && remote.earthMasses.doubleValue() > 0) {
                info.setMassEm(remote.earthMasses);
            }

            if (remote.discovery != null
                    && remote.discovery.commander != null
                    && !remote.discovery.commander.isBlank()
                    && info.getWasDiscovered() == null) {
                info.setWasDiscovered(Boolean.TRUE);
            }

            if ((info.getDistanceLs() <= 0 || Double.isNaN(info.getDistanceLs()))
                    && remote.distanceToArrival != null) {
                info.setDistanceLs(remote.distanceToArrival);
            }
            if (info.getSemiMajorAxisM() == null && remote.semiMajorAxis != null
                    && Double.isFinite(remote.semiMajorAxis.doubleValue()) && remote.semiMajorAxis.doubleValue() > 0) {
                info.setSemiMajorAxisM(remote.semiMajorAxis.doubleValue() * METRES_PER_AU);
            }
            if (info.getOrbitalPeriod() == null && remote.orbitalPeriod != null
                    && Double.isFinite(remote.orbitalPeriod.doubleValue())) {
                info.setOrbitalPeriod(remote.orbitalPeriod);
            }
            if (info.getEccentricity() == null && remote.orbitalEccentricity != null
                    && Double.isFinite(remote.orbitalEccentricity.doubleValue())) {
                info.setEccentricity(remote.orbitalEccentricity);
            }
            if (info.getOrbitalInclination() == null && remote.orbitalInclination != null
                    && Double.isFinite(remote.orbitalInclination.doubleValue())) {
                info.setOrbitalInclination(remote.orbitalInclination);
            }
            if (info.getPeriapsis() == null && remote.argOfPeriapsis != null
                    && Double.isFinite(remote.argOfPeriapsis.doubleValue())) {
                info.setPeriapsis(remote.argOfPeriapsis);
            }

            if (info.getJournalParentRefs().isEmpty() && remote.parents != null) {
                List<String> refs = new ArrayList<>();
                Integer immediate = null;
                for (BodiesResponse.ParentRef parent : remote.parents) {
                    if (parent == null) continue;
                    if (parent.Planet != null) {
                        int id = mappedParentId(parent.Planet, localBodyIdByEdsmId);
                        refs.add("Planet:" + id);
                        if (immediate == null) immediate = Integer.valueOf(id);
                    } else if (parent.Null != null) {
                        int id = mappedParentId(parent.Null, localBodyIdByEdsmId);
                        refs.add("Null:" + id);
                        if (immediate == null) immediate = Integer.valueOf(id);
                    } else if (parent.Star != null) {
                        int id = mappedParentId(parent.Star, localBodyIdByEdsmId);
                        refs.add("Star:" + id);
                        if (immediate == null) immediate = Integer.valueOf(id);
                    }
                }
                if (!refs.isEmpty()) {
                    info.setJournalParentRefs(refs);
                    info.setImmediateParentBodyId(immediate.intValue());
                }
            }

            // Parent star: EDSM parents list uses {"Star": <bodyId>}
            if ((info.getParentStar() == null || info.getParentStar().isEmpty())
                    && remote.parents != null && !remote.parents.isEmpty()) {
                Integer parentStarBodyId = null;
                for (BodiesResponse.ParentRef p : remote.parents) {
                    if (p != null && p.Star != null) {
                        parentStarBodyId = p.Star;
                        break;
                    }
                }
                if (parentStarBodyId != null) {
                    String parentStarName = starNameByBodyId.get(parentStarBodyId.longValue());
                    if (parentStarName != null && !parentStarName.isEmpty()) {
                        info.setParentStar(parentStarName);
                    }
                }
            }

            // High-value exploration flag + credits (journal classifiers + EDSM merge; do not wipe journal truth)
            ExplorationBodyCredits.syncHighValueExplorationFromClassifiers(info);
            if (info.isHighValue()) {
                long cr = ExplorationBodyCredits.achievableExplorationTotalCredits(info);
                if (cr > 0) {
                    info.setValuableBodyExplorationCredits(Long.valueOf(cr));
                } else {
                    Long fb = ValuableBodyExplorationEstimate.estimateCredits(
                            ExplorationBodyCredits.explorationTypeHint(info), info.getTerraformState());
                    info.setValuableBodyExplorationCredits(fb != null ? fb
                            : Long.valueOf(ValuableBodyExplorationEstimate.TERRAFORMABLE_FALLBACK));
                }
            } else {
                info.setValuableBodyExplorationCredits(null);
            }

            if (remote.type != null && remote.type.equalsIgnoreCase("Star")) {
                info.setRingSummaryLines(null);
                info.setRingReserveHumanized(null);
            } else if (remote.rings != null && !remote.rings.isEmpty()) {
                List<String> ringLines = RingSummaryFormatter.fromEdsmRings(remote.rings, info.getRingReserveHumanized());
                if (!ringLines.isEmpty() && info.getRingSummaryLines().isEmpty()) {
                    info.setRingSummaryLines(ringLines);
                }
                RingGeometryUtil.mergeBandsInto(info, RingGeometryUtil.fromEdsm(remote.rings), false);
            }
        }
    }

    private static BodyInfo findBodyByName(Map<Integer, BodyInfo> bodies, String name) {
        for (BodyInfo b : bodies.values()) {
            if (b != null && name.equals(b.getBodyName())) {
                return b;
            }
        }
        return null;
    }

    private static int mappedParentId(Integer edsmId, Map<Long, Integer> localBodyIdByEdsmId) {
        Integer mapped = localBodyIdByEdsmId.get(Long.valueOf(edsmId.longValue()));
        return mapped != null ? mapped.intValue() : edsmId.intValue();
    }

    private static String toLower(String s) {
        return (s == null) ? "" : s.toLowerCase(Locale.ROOT);
    }

    private static String parseStarClassFromEdsmSubType(String subType) {
        if (subType == null) {
            return null;
        }
        String s = subType.trim();
        if (s.isEmpty()) {
            return null;
        }
        // Common EDSM format: "M (Red dwarf) Star", "G (White-Yellow) Star", etc.
        char c = s.charAt(0);
        if (Character.isLetter(c)) {
            return String.valueOf(Character.toUpperCase(c));
        }
        return null;
    }

    @Override
    public void storeSystem(SystemState state) {
        if (state == null || state.getSystemName() == null || state.getSystemAddress() == 0L) {
            return;
        }

        // Merge-on-save: preserve certain fields from the existing on-disk cache when the
        // current in-memory SystemState does not currently have them populated.
        CachedSystem existing = get(state.getSystemAddress(), state.getSystemName());
        if (!isJournalReplaceSystemWrite()) {
            mergeJournalEventLogFromCache(state, existing);
        }
        boolean replaceWrite = isJournalReplaceSystemWrite();
        Map<Integer, CachedBody> existingBodies = new HashMap<>();
        Map<String, CachedBody> existingBodiesByName = new HashMap<>();
        if (!replaceWrite && existing != null && existing.bodies != null) {
            for (CachedBody eb : existing.bodies) {
                if (eb == null) {
                    continue;
                }
                existingBodies.put(Integer.valueOf(eb.bodyId), eb);
                if (eb.name != null && !eb.name.isEmpty()) {
                    existingBodiesByName.put(canonicalName(eb.name), eb);
                }
            }
        }

        List<CachedBody> list = new ArrayList<>();

        for (BodyInfo b : state.getBodies().values()) {
            if (b.getBodyId() == -1) {
//                System.out.println("Skipping body with id -1");
                continue;
            }

            CachedBody prev = replaceWrite ? null : existingBodies.get(Integer.valueOf(b.getBodyId()));
            if (!replaceWrite && prev == null && b.getBodyName() != null && !b.getBodyName().isEmpty()) {
                prev = existingBodiesByName.get(canonicalName(b.getBodyName()));
            }

            CachedBody cb = new CachedBody();
            cb.name = b.getBodyName();
            if (cb.name == null || cb.name.isBlank()) {
                String shortName = b.getShortName();
                if (shortName != null && !shortName.isBlank()) {
                    cb.name = shortName;
                }
            }
            cb.bodyId = b.getBodyId();
            cb.starSystem = b.getStarSystem();

            cb.starPos = state.getStarPos();
            cb.distanceLs = b.getDistanceLs();
            cb.gravityMS = b.getGravityMS();
            cb.landable = b.isLandable();
            cb.hasBio = b.hasBio();
            cb.hasGeo = b.hasGeo();
            cb.highValue = b.isHighValue();
            cb.valuableBodyExplorationCredits = b.getValuableBodyExplorationCredits();
            cb.terraformState = b.getTerraformState();
            cb.massEm = b.getMassEm();
            cb.atmoOrType = b.getAtmoOrType();
            cb.planetClass = b.getPlanetClass();
            cb.atmosphere = b.getAtmosphere();
            if (b.getAtmosphereComposition() != null && !b.getAtmosphereComposition().isEmpty()) {
                cb.atmosphereComposition = new HashMap<>(b.getAtmosphereComposition());
            }
            cb.surfaceTempK = b.getSurfaceTempK();
            cb.scanBarycentreRow = b.isScanBarycentreRow();
            cb.edsmFssBackfill = b.isEdsmFssBackfill();
            cb.orbitalPeriod = b.getOrbitalPeriod();
            cb.semiMajorAxisM = b.getSemiMajorAxisM();
            cb.eccentricity = b.getEccentricity();
            cb.orbitalInclination = b.getOrbitalInclination();
            cb.periapsis = b.getPeriapsis();
            cb.ascendingNode = b.getAscendingNode();
            cb.meanAnomaly = b.getMeanAnomaly();
            cb.orbitalEpochMillis = b.getOrbitalEpochMillis();
            cb.volcanism = b.getVolcanism();
            cb.discoveryCommander = b.getDiscoveryCommander();
            cb.surfacePressure = b.getSurfacePressure();
            cb.nebula = b.getNebula();
            cb.parentStar = b.getParentStar();
            cb.parentStarBodyId = b.getParentStarBodyId();
            cb.immediateParentBodyId = b.getImmediateParentBodyId();
            if (!b.getJournalParentRefs().isEmpty()) {
                cb.journalParentRefs = new ArrayList<>(b.getJournalParentRefs());
            }
            cb.starType = b.getStarType();

            cb.wasMapped = b.getWasMapped();
            cb.wasDiscovered = b.getWasDiscovered();
            cb.wasFootfalled = b.getWasFootfalled();
            if (b.isPlanetaryBodyForRingDisplay()
                    && b.getRingSummaryLines() != null
                    && !b.getRingSummaryLines().isEmpty()) {
                cb.ringTypes = new ArrayList<>(b.getRingSummaryLines());
            }
            if (!b.isPlanetaryBodyForRingDisplay()) {
                cb.ringReserveHumanized = null;
            } else if (b.getRingReserveHumanized() != null && !b.getRingReserveHumanized().isEmpty()) {
                cb.ringReserveHumanized = b.getRingReserveHumanized();
            }
            cb.radius = b.getRadius();
            cb.axialTilt = b.getAxialTilt();
            if (!b.getPlanetaryRingBands().isEmpty()) {
                cb.planetaryRingBands = new ArrayList<>(b.getPlanetaryRingBands());
            }

            // Preserve cache truth when the current session hasn't learned these flags yet.
            // These flags are monotonic in practice (once true, they don't become false).
            if (prev != null) {
                if (cb.atmosphereComposition == null || cb.atmosphereComposition.isEmpty()) {
                    cb.atmosphereComposition = prev.atmosphereComposition;
                }
                if (cb.wasMapped == null || (Boolean.FALSE.equals(cb.wasMapped) && Boolean.TRUE.equals(prev.wasMapped))) {
                    cb.wasMapped = prev.wasMapped;
                }
                if (cb.wasDiscovered == null || (Boolean.FALSE.equals(cb.wasDiscovered) && Boolean.TRUE.equals(prev.wasDiscovered))) {
                    cb.wasDiscovered = prev.wasDiscovered;
                }
                if (cb.wasFootfalled == null || (Boolean.FALSE.equals(cb.wasFootfalled) && Boolean.TRUE.equals(prev.wasFootfalled))) {
                    cb.wasFootfalled = prev.wasFootfalled;
                }
                if (b.isPlanetaryBodyForRingDisplay()
                        && (cb.ringTypes == null || cb.ringTypes.isEmpty())
                        && prev.ringTypes != null && !prev.ringTypes.isEmpty()) {
                    cb.ringTypes = new ArrayList<>(prev.ringTypes);
                }
                if (b.isPlanetaryBodyForRingDisplay()
                        && (cb.ringReserveHumanized == null || cb.ringReserveHumanized.isBlank())
                        && prev.ringReserveHumanized != null && !prev.ringReserveHumanized.isBlank()) {
                    cb.ringReserveHumanized = prev.ringReserveHumanized;
                }
                if (cb.radius == null && prev.radius != null) {
                    cb.radius = prev.radius;
                }
                if (cb.axialTilt == null && prev.axialTilt != null) {
                    cb.axialTilt = prev.axialTilt;
                }
                if ((cb.planetaryRingBands == null || cb.planetaryRingBands.isEmpty())
                        && prev.planetaryRingBands != null && !prev.planetaryRingBands.isEmpty()) {
                    cb.planetaryRingBands = new ArrayList<>(prev.planetaryRingBands);
                }
                if (cb.gravityMS == null && prev.gravityMS != null) {
                    cb.gravityMS = prev.gravityMS;
                }
                if (cb.surfaceTempK == null && prev.surfaceTempK != null) {
                    cb.surfaceTempK = prev.surfaceTempK;
                }
                if (cb.valuableBodyExplorationCredits == null && prev.valuableBodyExplorationCredits != null) {
                    cb.valuableBodyExplorationCredits = prev.valuableBodyExplorationCredits;
                }
                if ((cb.terraformState == null || cb.terraformState.isBlank()) && prev.terraformState != null && !prev.terraformState.isBlank()) {
                    cb.terraformState = prev.terraformState;
                }
                if (cb.massEm == null && prev.massEm != null) {
                    cb.massEm = prev.massEm;
                }
                if (cb.semiMajorAxisM == null && prev.semiMajorAxisM != null) {
                    cb.semiMajorAxisM = prev.semiMajorAxisM;
                }
                if (cb.eccentricity == null && prev.eccentricity != null) {
                    cb.eccentricity = prev.eccentricity;
                }
                if (cb.orbitalInclination == null && prev.orbitalInclination != null) {
                    cb.orbitalInclination = prev.orbitalInclination;
                }
                if (cb.periapsis == null && prev.periapsis != null) {
                    cb.periapsis = prev.periapsis;
                }
                if (cb.ascendingNode == null && prev.ascendingNode != null) {
                    cb.ascendingNode = prev.ascendingNode;
                }
                if (cb.meanAnomaly == null && prev.meanAnomaly != null) {
                    cb.meanAnomaly = prev.meanAnomaly;
                }
                if (cb.orbitalEpochMillis == null && prev.orbitalEpochMillis != null) {
                    cb.orbitalEpochMillis = prev.orbitalEpochMillis;
                }
                if (cb.immediateParentBodyId < 0 && prev.immediateParentBodyId >= 0) {
                    cb.immediateParentBodyId = prev.immediateParentBodyId;
                }
                if ((cb.journalParentRefs == null || cb.journalParentRefs.isEmpty())
                        && prev.journalParentRefs != null && !prev.journalParentRefs.isEmpty()) {
                    cb.journalParentRefs = new ArrayList<>(prev.journalParentRefs);
                }
                if (prev.scanBarycentreRow) {
                    cb.scanBarycentreRow = true;
                    if (prev.orbitalPeriod != null) {
                        cb.orbitalPeriod = prev.orbitalPeriod;
                    }
                    if (prev.semiMajorAxisM != null) {
                        cb.semiMajorAxisM = prev.semiMajorAxisM;
                    }
                    if (prev.meanAnomaly != null) {
                        cb.meanAnomaly = prev.meanAnomaly;
                    }
                    if (prev.orbitalEpochMillis != null) {
                        cb.orbitalEpochMillis = prev.orbitalEpochMillis;
                    }
                    if (prev.eccentricity != null) {
                        cb.eccentricity = prev.eccentricity;
                    }
                    if (prev.orbitalInclination != null) {
                        cb.orbitalInclination = prev.orbitalInclination;
                    }
                    if (prev.periapsis != null) {
                        cb.periapsis = prev.periapsis;
                    }
                    if (prev.ascendingNode != null) {
                        cb.ascendingNode = prev.ascendingNode;
                    }
                }
            }

            {
                int mem = b.getNumberOfBioSignals() != null ? b.getNumberOfBioSignals().intValue() : 0;
                int disk = prev != null ? prev.getNumberOfBioSignals() : 0;
                cb.setNumberOfBioSignals(Math.max(mem, disk));
            }
            if (b.getPredictions() != null && !b.getPredictions().isEmpty()) {
                cb.predictions = b.getPredictions();
            } else if (prev != null && prev.predictions != null && !prev.predictions.isEmpty()) {
                cb.predictions = new ArrayList<>(prev.predictions);
            }

            Map<String, Integer> counts = b.getBioSampleCountsSnapshot();
            if (counts != null && !counts.isEmpty()) {
                cb.bioSampleCountsByDisplayName = counts;

                Map<String, List<BodyInfo.BioSamplePoint>> points = b.getBioSamplePointsSnapshot();
                if (points != null && !points.isEmpty()) {
                    Map<String, List<CachedBody.BioSamplePoint>> out = new HashMap<>();
                    for (Map.Entry<String, List<BodyInfo.BioSamplePoint>> e : points.entrySet()) {
                        if (e.getValue() == null || e.getValue().isEmpty()) {
                            continue;
                        }
                        List<CachedBody.BioSamplePoint> pts = new ArrayList<>();
                        for (BodyInfo.BioSamplePoint p : e.getValue()) {
                            pts.add(new CachedBody.BioSamplePoint(p.getLatitude(), p.getLongitude()));
                        }
                        out.put(e.getKey(), pts);
                    }
                    cb.bioSamplePointsByDisplayName = out;
                } else if (prev != null
                        && prev.bioSamplePointsByDisplayName != null
                        && !prev.bioSamplePointsByDisplayName.isEmpty()) {
                    cb.bioSamplePointsByDisplayName = prev.bioSamplePointsByDisplayName;
                } else {
                    cb.bioSamplePointsByDisplayName = null;
                }
            } else if (prev != null
                    && prev.bioSampleCountsByDisplayName != null
                    && !prev.bioSampleCountsByDisplayName.isEmpty()) {
                // Preserve rescan-built history when live session doesn't have it populated.
                cb.bioSampleCountsByDisplayName = prev.bioSampleCountsByDisplayName;
                cb.bioSamplePointsByDisplayName = prev.bioSamplePointsByDisplayName;
            } else {
                cb.bioSampleCountsByDisplayName = null;
                cb.bioSamplePointsByDisplayName = null;
            }

            Map<String, List<BodyInfo.BioSamplePoint>> abandonedPts = b.getAbandonedBioSamplePointsSnapshot();
            if (abandonedPts != null && !abandonedPts.isEmpty()) {
                Map<String, List<CachedBody.BioSamplePoint>> abOut = new HashMap<>();
                for (Map.Entry<String, List<BodyInfo.BioSamplePoint>> e : abandonedPts.entrySet()) {
                    if (e.getValue() == null || e.getValue().isEmpty()) {
                        continue;
                    }
                    List<CachedBody.BioSamplePoint> pts = new ArrayList<>();
                    for (BodyInfo.BioSamplePoint p : e.getValue()) {
                        pts.add(new CachedBody.BioSamplePoint(p.getLatitude(), p.getLongitude()));
                    }
                    abOut.put(e.getKey(), pts);
                }
                cb.abandonedBioSamplePointsByDisplayName = abOut.isEmpty() ? null : abOut;
            } else if (prev != null
                    && prev.abandonedBioSamplePointsByDisplayName != null
                    && !prev.abandonedBioSamplePointsByDisplayName.isEmpty()) {
                cb.abandonedBioSamplePointsByDisplayName = prev.abandonedBioSamplePointsByDisplayName;
            } else {
                cb.abandonedBioSamplePointsByDisplayName = null;
            }

            String activeIncomplete = b.getActiveIncompleteBioKey();
            cb.activeIncompleteBioKey = (activeIncomplete == null || activeIncomplete.isBlank())
                    ? null
                    : activeIncomplete;

            if (b.getObservedGenusPrefixes() != null && !b.getObservedGenusPrefixes().isEmpty()) {
                cb.observedGenusPrefixes = new java.util.HashSet<>(b.getObservedGenusPrefixes());
            } else {
                cb.observedGenusPrefixes = null;
            }

            if (b.getObservedBioDisplayNames() != null && !b.getObservedBioDisplayNames().isEmpty()) {
                cb.observedBioDisplayNames = new java.util.HashSet<>(b.getObservedBioDisplayNames());
            } else {
                cb.observedBioDisplayNames = null;
            }

            if (b.getAnalysedBioDisplayNames() != null && !b.getAnalysedBioDisplayNames().isEmpty()) {
                cb.analysedBioDisplayNames = new java.util.HashSet<>(b.getAnalysedBioDisplayNames());
            } else {
                cb.analysedBioDisplayNames = null;
            }

            if (b.getUnconfirmedBioCompletions() != null && !b.getUnconfirmedBioCompletions().isEmpty()) {
                cb.unconfirmedBioCompletions = new java.util.HashMap<>(b.getUnconfirmedBioCompletions());
            } else {
                cb.unconfirmedBioCompletions = null;
            }

            if (b.isHighValue()) {
                long cr = ExplorationBodyCredits.achievableExplorationTotalCredits(b);
                if (cr > 0) {
                    cb.valuableBodyExplorationCredits = Long.valueOf(cr);
                }
            }

            list.add(cb);
        }

        // Session snapshots are often partial (incremental rescan, one new Detailed scan). Never drop
        // previously cached bodies that are absent from the current SystemState — only ScanBaryCentre rows
        // used to get this treatment; widening to all bodies fixes sparse hierarchy/map loads (e.g. Coeus).
        if (!replaceWrite) {
            for (CachedBody prevBody : existingBodies.values()) {
                if (prevBody == null || prevBody.bodyId < 0) {
                    continue;
                }
                boolean present = false;
                for (CachedBody saved : list) {
                    if (saved != null && saved.bodyId == prevBody.bodyId) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    list.add(copyCachedBody(prevBody));
                }
            }
        }

        SystemModelService.ModelHandle modelHandle = SystemModelService.rebuild(state, false);
        SystemModel snapshotModel = modelHandle.model();
        if (snapshotModel == null) {
            snapshotModel = new SystemModelBuilder()
                    .systemName(state.getSystemName())
                    .systemAddress(state.getSystemAddress())
                    .buildPartial();
        }
        SystemSnapshot snapshot = SystemSnapshot.fromModel(snapshotModel, state.getJournalEventLog());
        put(state.getSystemAddress(),
                state.getSystemName(),
                state.getStarPos(),
                state.getTotalBodies(),
                state.getNonBodyCount(),
                state.getFssProgress(),
                state.getAllBodiesFound(),
                state.getExobiologyCreditsTotalUnsold(),
                list,
                snapshot.toJson(),
                SystemModelService.modelStateName(modelHandle));
        if (sqliteReady && !isBulkSystemWrite()) {
            mergeEdoSessionBlobFromStoreSystem(state);
        }
    }

    /*
     * Replay modes are per thread: rescans run inside the live app, and a JVM-wide flag would make the
     * live journal thread drop real FSD jumps and carrier updates while a rescan is in progress.
     * The system properties still work as a process-wide override for standalone command-line runs.
     */
    private static final ThreadLocal<Boolean> BULK_SYSTEM_WRITE_ON_THREAD =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final ThreadLocal<Boolean> JOURNAL_REPLACE_SYSTEM_WRITE_ON_THREAD =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * Turns the replay modes on or off for the calling thread only. Returns the previous
     * {@code {bulk, replace}} values so callers can restore them in a {@code finally}.
     */
    public static boolean[] setReplayModesOnCurrentThread(boolean bulk, boolean journalReplace) {
        boolean[] previous = {
                BULK_SYSTEM_WRITE_ON_THREAD.get().booleanValue(),
                JOURNAL_REPLACE_SYSTEM_WRITE_ON_THREAD.get().booleanValue()
        };
        BULK_SYSTEM_WRITE_ON_THREAD.set(Boolean.valueOf(bulk));
        JOURNAL_REPLACE_SYSTEM_WRITE_ON_THREAD.set(Boolean.valueOf(journalReplace));
        return previous;
    }

    /** Restores values returned by {@link #setReplayModesOnCurrentThread}. */
    public static void restoreReplayModesOnCurrentThread(boolean[] previous) {
        if (previous == null || previous.length < 2) {
            BULK_SYSTEM_WRITE_ON_THREAD.remove();
            JOURNAL_REPLACE_SYSTEM_WRITE_ON_THREAD.remove();
            return;
        }
        BULK_SYSTEM_WRITE_ON_THREAD.set(Boolean.valueOf(previous[0]));
        JOURNAL_REPLACE_SYSTEM_WRITE_ON_THREAD.set(Boolean.valueOf(previous[1]));
    }

    /** True while {@link org.dce.ed.logreader.RescanJournalsMain} replays journals on this thread (suppress live UI side effects). */
    public static boolean isBulkSystemWrite() {
        return BULK_SYSTEM_WRITE_ON_THREAD.get().booleanValue()
                || Boolean.parseBoolean(System.getProperty(CACHE_BULK_SYSTEM_WRITE_PROPERTY, "false"));
    }

    /**
     * Coalesce SQLite commits for the duration of a bulk journal replay.
     * Nested / no-op when already in a transaction or SQLite is unavailable.
     * <p>
     * The connection is shared with the live app, so live writes made during the replay land in this
     * transaction too. Callers must {@link #commitBulkSqliteCheckpoint()} regularly so a crash, quit or
     * failed commit loses at most a few seconds of live writes, not everything since the rescan began.
     * Synchronized so auto-commit is never toggled in the middle of a live write.
     */
    public synchronized void beginBulkSqliteTransaction() {
        if (!sqliteReady || sqliteConnection == null) {
            return;
        }
        try {
            if (!sqliteConnection.getAutoCommit()) {
                return;
            }
            sqliteConnection.setAutoCommit(false);
        } catch (SQLException ex) {
            System.err.println("SystemCache: beginBulkSqliteTransaction failed: " + ex.getMessage());
        }
    }

    /**
     * Commit what the bulk transaction holds so far (replay rows and any live writes) and keep
     * the transaction open. No-op outside a bulk transaction.
     */
    public synchronized void commitBulkSqliteCheckpoint() {
        if (sqliteConnection == null) {
            return;
        }
        try {
            if (!sqliteConnection.getAutoCommit()) {
                sqliteConnection.commit();
            }
        } catch (SQLException ex) {
            System.err.println("SystemCache: bulk SQLite checkpoint commit failed: " + ex.getMessage());
        }
    }

    /** Commit (or roll back) and restore auto-commit after {@link #beginBulkSqliteTransaction()}. */
    public synchronized void endBulkSqliteTransaction() {
        if (sqliteConnection == null) {
            return;
        }
        try {
            if (sqliteConnection.getAutoCommit()) {
                return;
            }
            try {
                sqliteConnection.commit();
            } catch (SQLException ex) {
                System.err.println("SystemCache: bulk SQLite commit failed: " + ex.getMessage());
                try {
                    sqliteConnection.rollback();
                } catch (SQLException ignored) {
                }
            } finally {
                try {
                    sqliteConnection.setAutoCommit(true);
                } catch (SQLException ex) {
                    System.err.println("SystemCache: restore autoCommit failed: " + ex.getMessage());
                }
            }
        } catch (SQLException ex) {
            System.err.println("SystemCache: endBulkSqliteTransaction failed: " + ex.getMessage());
        }
    }

    /** True while {@link org.dce.ed.logreader.RescanCurrentSystemFromJournal} replaces one cache row from journal replay. */
    public static boolean isJournalReplaceSystemWrite() {
        return JOURNAL_REPLACE_SYSTEM_WRITE_ON_THREAD.get().booleanValue()
                || Boolean.parseBoolean(System.getProperty(CACHE_JOURNAL_REPLACE_SYSTEM_WRITE_PROPERTY, "false"));
    }

    /**
     * Merge discovery information (from EDSM or other sources) into the
     * current SystemState, keyed by full body name.
     *
     * If a body already has a discoveryCommander set, we leave it alone.
     * If EDSM says "this body has some discovery commander", we set a
     * placeholder so that downstream logic can treat it as "discovered".
     */
    @Override
    public void mergeDiscoveryFlags(SystemState state, Map<String, Boolean> discoveryFlagsByBodyName) {
        if (state == null || discoveryFlagsByBodyName == null || discoveryFlagsByBodyName.isEmpty()) {
            return;
        }

        for (BodyInfo b : state.getBodies().values()) {
            Boolean has = discoveryFlagsByBodyName.get(b.getBodyName());
            if (has == null || !has.booleanValue()) {
                continue;
            }

            String existing = b.getDiscoveryCommander();
            if (existing == null || existing.isEmpty()) {
                // We don't know the actual name from EDSM and don't care;
                // we just need "some discovery commander exists".
                b.setDiscoveryCommander("EDSM");
            }
        }
    }

    @Override
    public synchronized CachedSystemSummary getSummary(long systemAddress, String systemName) {
        if (!sqliteReady) {
            return null;
        }
        return sqliteGetSummary(systemAddress, systemName);
    }

    /**
     * Absolute path to the SQLite system-cache database file (same rules as the internal cache).
     * Intended for developer tools; does not open a connection.
     * <p>
     * Tables include {@code systems} (per-system {@code payload_json}) and {@code overlay_global_state}
     * (singleton row for app-wide values such as unsold exobiology credits).
     */
    public static Path getSqliteCacheDbPath() {
        String override = System.getProperty(CACHE_DB_PATH_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        String home = System.getProperty("user.home");
        if (home == null || home.isEmpty()) {
            home = ".";
        }
        return Paths.get(home, ".edo", CACHE_DB_FILE_NAME).toAbsolutePath().normalize();
    }

    /**
     * Directory for {@code edo-session.json} and related files (parent of DB unless {@link #CACHE_DATA_DIR_PROPERTY} is set).
     */
    public static Path getCacheDataDirectory() {
        String override = System.getProperty(CACHE_DATA_DIR_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        Path db = getSqliteCacheDbPath();
        Path parent = db.getParent();
        if (parent != null) {
            return parent;
        }
        String home = System.getProperty("user.home");
        if (home == null || home.isEmpty()) {
            return Paths.get(".").toAbsolutePath().normalize();
        }
        return Paths.get(home);
    }

    private Path resolveDbPath() {
        return getSqliteCacheDbPath();
    }

    private boolean initializeSqlite() {
        try {
            Path parent = cacheDbPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            sqliteConnection = DriverManager.getConnection("jdbc:sqlite:" + cacheDbPath.toString());
            try (PreparedStatement ps = sqliteConnection.prepareStatement("PRAGMA journal_mode=WAL")) {
                ps.execute();
            }
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS systems (" +
                    "cache_key TEXT PRIMARY KEY," +
                    "system_address INTEGER," +
                    "canonical_name TEXT," +
                    "system_name TEXT," +
                    "total_bodies INTEGER," +
                    "fss_progress REAL," +
                    "all_bodies_found INTEGER," +
                    "cached_body_count INTEGER," +
                    "updated_at INTEGER," +
                    "payload_json TEXT NOT NULL" +
                    ")")) {
                ps.execute();
            }
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "CREATE UNIQUE INDEX IF NOT EXISTS idx_systems_canonical_name ON systems(canonical_name) WHERE canonical_name IS NOT NULL")) {
                ps.execute();
            }
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "CREATE INDEX IF NOT EXISTS idx_systems_address ON systems(system_address)")) {
                ps.execute();
            }
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS edsm_query_cache ("
                            + "query_key TEXT PRIMARY KEY,"
                            + "queried_at INTEGER NOT NULL,"
                            + "http_status INTEGER NOT NULL,"
                            + "content_type TEXT,"
                            + "response_body TEXT"
                            + ")")) {
                ps.execute();
            }
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS " + SQLITE_GLOBAL_TABLE + " (" +
                    "singleton INTEGER PRIMARY KEY CHECK (singleton = 1)," +
                    "schema_version INTEGER NOT NULL DEFAULT " + GLOBAL_SCHEMA_SLIM + "," +
                    "session_json TEXT" +
                    ")")) {
                ps.execute();
            }
            migrateOverlayGlobalStateSchema();
            migrateSystemsModelColumns();
            migrateExobiologyCreditsIntoGlobalTableIfNeeded();
            System.out.println("[EDO][Cache] sqlite path=" + cacheDbPath.toAbsolutePath());
            return true;
        } catch (Exception ex) {
            System.err.println("SystemCache: sqlite init failed (cache disabled): " + ex.getMessage());
            try {
                if (sqliteConnection != null) {
                    sqliteConnection.close();
                }
            } catch (SQLException ignored) {
            }
            sqliteConnection = null;
            return false;
        }
    }

    private void migrateSystemsModelColumns() throws SQLException {
        ensureSystemsColumn("journal_event_log_json", "TEXT");
        ensureSystemsColumn("model_snapshot_json", "TEXT");
        ensureSystemsColumn("model_state", "TEXT");
    }

    private void ensureSystemsColumn(String column, String typeAndConstraints) throws SQLException {
        if (systemsHasColumn(column)) {
            return;
        }
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "ALTER TABLE systems ADD COLUMN " + column + " " + typeAndConstraints)) {
            ps.execute();
        }
    }

    private boolean systemsHasColumn(String column) throws SQLException {
        try (PreparedStatement ps = sqliteConnection.prepareStatement("PRAGMA table_info(systems)");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private void migrateOverlayGlobalStateSchema() throws SQLException {
        ensureGlobalStateColumn("schema_version", "INTEGER NOT NULL DEFAULT 1");
        if (isSlimGlobalTable()) {
            return;
        }
        ensureGlobalStateColumn("exobiology_credits_total_unsold", "INTEGER");
        ensureGlobalStateColumn("current_system_address", "INTEGER NOT NULL DEFAULT 0");
        ensureGlobalStateColumn("current_system_name", "TEXT NOT NULL DEFAULT ''");
        ensureGlobalStateColumn("docked", "INTEGER NOT NULL DEFAULT 0");
        ensureGlobalStateColumn("session_json", "TEXT");
    }

    private boolean isSlimGlobalTable() throws SQLException {
        return globalStateHasColumn("session_json")
                && !globalStateHasColumn("exobiology_credits_total_unsold")
                && !globalStateHasColumn("current_system_address");
    }

    private void ensureGlobalStateColumn(String column, String typeAndConstraints) throws SQLException {
        if (globalStateHasColumn(column)) {
            return;
        }
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "ALTER TABLE " + SQLITE_GLOBAL_TABLE + " ADD COLUMN " + column + " " + typeAndConstraints)) {
            ps.execute();
        }
    }

    private boolean globalStateHasColumn(String column) throws SQLException {
        try (PreparedStatement ps = sqliteConnection.prepareStatement("PRAGMA table_info(" + SQLITE_GLOBAL_TABLE + ")");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString(2))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void mergeJournalEventLogFromCache(SystemState state, CachedSystem existing) {
        if (state == null || existing == null || !state.getJournalEventLog().isEmpty()) {
            return;
        }
        restoreJournalEventLogFromCachedSystem(state, existing);
    }

    private static void restoreJournalEventLogFromCachedSystem(SystemState state, CachedSystem cs) {
        if (state == null || cs == null) {
            return;
        }
        String json = cs.modelSnapshotJson != null ? cs.modelSnapshotJson : cs.journalEventLogJson;
        if (json == null || json.isBlank()) {
            return;
        }
        try {
            SystemSnapshot snap = SystemSnapshot.fromJson(json);
            if (snap.eventLog() != null && !snap.eventLog().isEmpty()) {
                state.setJournalEventLog(snap.eventLog());
            }
        } catch (RuntimeException ex) {
            System.err.println("SystemCache: failed to restore journal event log: " + ex.getMessage());
        }
    }

    private String toSqlitePayloadJson(CachedSystem cs) {
        Long exo = cs.exobiologyCreditsTotalUnsold;
        cs.exobiologyCreditsTotalUnsold = null;
        try {
            return gson.toJson(cs);
        } finally {
            cs.exobiologyCreditsTotalUnsold = exo;
        }
    }

    private boolean sqliteGlobalStateTableEmpty() throws SQLException {
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "SELECT COUNT(*) FROM " + SQLITE_GLOBAL_TABLE);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() && rs.getInt(1) == 0;
        }
    }

    private void migrateExobiologyCreditsIntoGlobalTableIfNeeded() {
        if (sqliteConnection == null) {
            return;
        }
        try {
            if (!globalStateHasColumn("exobiology_credits_total_unsold")) {
                return;
            }
            if (!sqliteGlobalStateTableEmpty()) {
                return;
            }
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "SELECT payload_json FROM systems ORDER BY updated_at DESC LIMIT 1");
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
                String payload = rs.getString(1);
                if (payload == null) {
                    return;
                }
                CachedSystem parsed = gson.fromJson(payload, CachedSystem.class);
                if (parsed != null && parsed.exobiologyCreditsTotalUnsold != null) {
                    sqliteWriteGlobalExobiologyCredits(parsed.exobiologyCreditsTotalUnsold.longValue());
                }
            }
        } catch (SQLException ex) {
            System.err.println("SystemCache: migrate exobiology global row failed: " + ex.getMessage());
        }
    }

    private Long sqliteReadGlobalExobiologyCredits() {
        if (sqliteConnection == null) {
            return null;
        }
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "SELECT exobiology_credits_total_unsold FROM " + SQLITE_GLOBAL_TABLE + " WHERE singleton = 1");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            long v = rs.getLong(1);
            if (rs.wasNull()) {
                return null;
            }
            return Long.valueOf(v);
        } catch (SQLException ex) {
            System.err.println("SystemCache: sqlite read global exobiology credits failed: " + ex.getMessage());
            return null;
        }
    }

    private void sqliteWriteGlobalExobiologyCredits(long credits) {
        if (sqliteConnection == null) {
            return;
        }
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "INSERT INTO " + SQLITE_GLOBAL_TABLE + " (singleton, exobiology_credits_total_unsold) VALUES (1, ?) " +
                "ON CONFLICT(singleton) DO UPDATE SET exobiology_credits_total_unsold = excluded.exobiology_credits_total_unsold")) {
            ps.setLong(1, credits);
            ps.executeUpdate();
        } catch (SQLException ex) {
            System.err.println("SystemCache: sqlite write global exobiology credits failed: " + ex.getMessage());
        }
    }

    private static final class SessionHeader {
        final long currentSystemAddress;
        final String currentSystemName;
        final boolean docked;

        SessionHeader(long addr, String name, boolean docked) {
            this.currentSystemAddress = addr;
            this.currentSystemName = name != null ? name : "";
            this.docked = docked;
        }
    }

    private SessionHeader sqliteReadSessionHeader() {
        if (sqliteConnection == null) {
            return new SessionHeader(0L, "", false);
        }
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "SELECT current_system_address, current_system_name, docked FROM " + SQLITE_GLOBAL_TABLE + " WHERE singleton = 1");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return new SessionHeader(0L, "", false);
            }
            long addr = rs.getLong(1);
            String name = rs.getString(2);
            if (name == null) {
                name = "";
            }
            return new SessionHeader(addr, name, rs.getInt(3) != 0);
        } catch (SQLException ex) {
            System.err.println("SystemCache: sqlite read session header failed: " + ex.getMessage());
            return new SessionHeader(0L, "", false);
        }
    }

    private void sqliteWriteSessionHeader(long systemAddress, String systemName, boolean docked) {
        if (sqliteConnection == null) {
            return;
        }
        String name = systemName != null ? systemName : "";
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "INSERT INTO " + SQLITE_GLOBAL_TABLE
                        + " (singleton, current_system_address, current_system_name, docked) VALUES (1, ?, ?, ?) "
                        + "ON CONFLICT(singleton) DO UPDATE SET "
                        + "current_system_address = excluded.current_system_address, "
                        + "current_system_name = excluded.current_system_name, "
                        + "docked = excluded.docked")) {
            ps.setLong(1, systemAddress);
            ps.setString(2, name);
            ps.setInt(3, docked ? 1 : 0);
            ps.executeUpdate();
        } catch (SQLException ex) {
            System.err.println("SystemCache: sqlite write session header failed: " + ex.getMessage());
        }
    }

    private static String sqliteKey(long systemAddress, String systemName) {
        if (systemAddress != 0L) {
            return "addr:" + systemAddress;
        }
        String canonical = canonicalName(systemName);
        if (canonical != null && !canonical.isBlank()) {
            return "name:" + canonical;
        }
        return null;
    }

    private static final String SQLITE_SYSTEM_SELECT =
            "payload_json, journal_event_log_json, model_snapshot_json, model_state, cached_body_count, cache_key";

    private CachedSystem parseCachedSystemRow(ResultSet rs) throws SQLException {
        CachedSystem cs = gson.fromJson(rs.getString("payload_json"), CachedSystem.class);
        if (cs == null) {
            return null;
        }
        cs.journalEventLogJson = rs.getString("journal_event_log_json");
        cs.modelSnapshotJson = rs.getString("model_snapshot_json");
        cs.modelState = rs.getString("model_state");
        if ((cs.modelSnapshotJson == null || cs.modelSnapshotJson.isBlank())
                && cs.journalEventLogJson != null && !cs.journalEventLogJson.isBlank()) {
            cs.modelSnapshotJson = cs.journalEventLogJson;
        }
        return cs;
    }

    private CachedSystem sqliteGet(long systemAddress, String systemName) {
        if (sqliteConnection == null) {
            return null;
        }
        try {
            /*
             * When we have a real systemAddress, prefer the richest snapshot for that address. A sparse row
             * (e.g. one Detailed scan) can share system_address and a newer updated_at than a full honk — an exact
             * cache_key hit alone would incorrectly return that partial row.
             */
            if (systemAddress != 0L) {
                String canonical = canonicalName(systemName);
                final String sqlAddrPick;
                if (canonical != null && !canonical.isBlank()) {
                    sqlAddrPick = "SELECT " + SQLITE_SYSTEM_SELECT + " FROM systems "
                            + "WHERE system_address=? OR canonical_name=? "
                            + "ORDER BY cached_body_count DESC, updated_at DESC LIMIT 1";
                } else {
                    sqlAddrPick = "SELECT " + SQLITE_SYSTEM_SELECT + " FROM systems WHERE system_address=? "
                            + "ORDER BY cached_body_count DESC, updated_at DESC LIMIT 1";
                }
                try (PreparedStatement ps = sqliteConnection.prepareStatement(sqlAddrPick)) {
                    ps.setLong(1, systemAddress);
                    if (canonical != null && !canonical.isBlank()) {
                        ps.setString(2, canonical);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            CachedSystem cs = parseCachedSystemRow(rs);
                            lastLoadedSystem = cs;
                            return cs;
                        }
                    }
                }
            }
            String exactKey = sqliteKey(systemAddress, systemName);
            if (exactKey != null) {
                try (PreparedStatement ps = sqliteConnection.prepareStatement(
                        "SELECT " + SQLITE_SYSTEM_SELECT + " FROM systems WHERE cache_key=? LIMIT 1")) {
                    ps.setString(1, exactKey);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            CachedSystem cs = parseCachedSystemRow(rs);
                            lastLoadedSystem = cs;
                            return cs;
                        }
                    }
                }
            }
            String canonical = canonicalName(systemName);
            if (canonical != null && !canonical.isBlank()) {
                try (PreparedStatement ps = sqliteConnection.prepareStatement(
                        "SELECT " + SQLITE_SYSTEM_SELECT + " FROM systems WHERE canonical_name=? "
                                + "ORDER BY cached_body_count DESC, updated_at DESC LIMIT 1")) {
                    ps.setString(1, canonical);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            CachedSystem cs = parseCachedSystemRow(rs);
                            lastLoadedSystem = cs;
                            return cs;
                        }
                    }
                }
            }
        } catch (SQLException ex) {
            System.err.println("SystemCache: sqlite get failed: " + ex.getMessage());
        }
        return null;
    }

    private void ensureSessionMigratedAndLoaded() {
        if (!sqliteReady || sessionBlobMigrationChecked) {
            return;
        }
        synchronized (this) {
            if (sessionBlobMigrationChecked) {
                return;
            }
            try {
                if (!globalStateHasColumn("session_json")) {
                    return;
                }
                String j = sqliteReadSessionJsonRaw();
                if (j == null || j.isBlank()) {
                    migrateSessionBlobFromLegacy();
                    tryRebuildSlimGlobalTableIfNeeded();
                }
            } catch (Exception ex) {
                System.err.println("SystemCache: session blob migration failed: " + ex.getMessage());
            } finally {
                sessionBlobMigrationChecked = true;
            }
        }
    }

    private String sqliteReadSessionJsonRaw() throws SQLException {
        if (sqliteConnection == null || !globalStateHasColumn("session_json")) {
            return null;
        }
        try (PreparedStatement ps = sqliteConnection.prepareStatement(
                "SELECT session_json FROM " + SQLITE_GLOBAL_TABLE + " WHERE singleton = 1");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            return rs.getString(1);
        }
    }

    private void writeSessionJsonToDb(EdoSessionState state) throws SQLException {
        if (sqliteConnection == null || state == null) {
            return;
        }
        writeSessionJsonRaw(sessionGson.toJson(state));
    }

    private void writeSessionJsonRaw(String json) throws SQLException {
        if (sqliteConnection == null || json == null || json.isBlank()) {
            return;
        }
        if (isSlimGlobalTable()) {
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "INSERT INTO " + SQLITE_GLOBAL_TABLE + " (singleton, schema_version, session_json) VALUES (1, ?, ?) "
                            + "ON CONFLICT(singleton) DO UPDATE SET session_json = excluded.session_json, "
                            + "schema_version = excluded.schema_version")) {
                ps.setInt(1, GLOBAL_SCHEMA_SLIM);
                ps.setString(2, json);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "INSERT INTO " + SQLITE_GLOBAL_TABLE + " (singleton, session_json) VALUES (1, ?) "
                            + "ON CONFLICT(singleton) DO UPDATE SET session_json = excluded.session_json")) {
                ps.setString(1, json);
                ps.executeUpdate();
            }
        }
    }

    private void migrateSessionBlobFromLegacy() throws Exception {
        EdoSessionState merged = new EdoSessionState();
        merged.setVersion(2);
        Path legacyPath = getLegacySessionJsonPath();
        if (Files.isRegularFile(legacyPath)) {
            try {
                String fileJson = Files.readString(legacyPath, java.nio.charset.StandardCharsets.UTF_8);
                if (fileJson != null && !fileJson.isBlank()) {
                    EdoSessionState fromFile = sessionGson.fromJson(fileJson, EdoSessionState.class);
                    if (fromFile != null) {
                        merged = fromFile;
                        if (merged.getVersion() < 2) {
                            merged.setVersion(2);
                        }
                    }
                }
            } catch (Exception ex) {
                System.err.println("SystemCache: legacy edo-session.json parse failed: " + ex.getMessage());
            }
        }
        SessionHeader legHead = safeSqliteReadSessionHeader();
        merged.setCacheLastSystemAddress(legHead.currentSystemAddress != 0L ? Long.valueOf(legHead.currentSystemAddress) : null);
        merged.setCacheLastSystemName(legHead.currentSystemName.isEmpty() ? null : legHead.currentSystemName);
        merged.setDocked(Boolean.valueOf(legHead.docked));
        Long exoCol = safeSqliteReadGlobalExobiologyCredits();
        if (exoCol != null) {
            merged.setExobiologyCreditsTotalUnsold(exoCol);
        }
        if (merged.getExobiologyCreditsTotalUnsold() == null) {
            try {
                long p = Preferences.userNodeForPackage(OverlayFrame.class).getLong(PREF_KEY_EXO_CREDITS_TOTAL, Long.MIN_VALUE);
                if (p != Long.MIN_VALUE) {
                    merged.setExobiologyCreditsTotalUnsold(Long.valueOf(p));
                }
            } catch (Exception ignored) {
            }
        }
        writeSessionJsonToDb(merged);
        try {
            Files.deleteIfExists(legacyPath);
        } catch (IOException io) {
            System.err.println("SystemCache: could not delete legacy session file: " + io.getMessage());
        }
    }

    private SessionHeader safeSqliteReadSessionHeader() {
        try {
            if (sqliteConnection != null && globalStateHasColumn("current_system_address")) {
                return sqliteReadSessionHeader();
            }
        } catch (SQLException e) {
            System.err.println("SystemCache: legacy session header read failed: " + e.getMessage());
        }
        return new SessionHeader(0L, "", false);
    }

    private Long safeSqliteReadGlobalExobiologyCredits() {
        try {
            if (sqliteConnection != null && globalStateHasColumn("exobiology_credits_total_unsold")) {
                return sqliteReadGlobalExobiologyCredits();
            }
        } catch (SQLException e) {
            System.err.println("SystemCache: legacy exo credits read failed: " + e.getMessage());
        }
        return null;
    }

    private SessionHeader readCachePointerForLoadLastSystem() {
        if (sqliteConnection == null) {
            return new SessionHeader(0L, "", false);
        }
        try {
            ensureSessionMigratedAndLoaded();
            if (globalStateHasColumn("session_json")) {
                String json = sqliteReadSessionJsonRaw();
                if (json != null && !json.isBlank()) {
                    EdoSessionState s = sessionGson.fromJson(json, EdoSessionState.class);
                    if (s != null) {
                        Long ca = s.getCacheLastSystemAddress();
                        String cn = s.getCacheLastSystemName();
                        if ((ca != null && ca.longValue() != 0L)
                                || (cn != null && !cn.isEmpty())) {
                            long addr = ca != null ? ca.longValue() : 0L;
                            String name = cn != null ? cn : "";
                            boolean docked = Boolean.TRUE.equals(s.getDocked());
                            return new SessionHeader(addr, name, docked);
                        }
                    }
                }
            }
            if (globalStateHasColumn("current_system_address")) {
                return sqliteReadSessionHeader();
            }
        } catch (Exception ex) {
            System.err.println("SystemCache: readCachePointerForLoadLastSystem failed: " + ex.getMessage());
        }
        return new SessionHeader(0L, "", false);
    }

    private void mergeEdoSessionBlobFromStoreSystem(SystemState state) {
        if (!sqliteReady || state == null) {
            return;
        }
        try {
            EdoSessionState s = loadEdoSessionState();
            if (state.getSystemAddress() != 0L) {
                s.setCacheLastSystemAddress(Long.valueOf(state.getSystemAddress()));
            }
            if (state.getSystemName() != null && !state.getSystemName().isEmpty()) {
                s.setCacheLastSystemName(state.getSystemName());
            }
            s.setDocked(Boolean.valueOf(state.isDocked()));
            // Only overwrite persisted carrier orbit when RAM/journal has a definite BodyID. Otherwise leave the
            // values loaded from SQLite (startup journal handlers and saveSessionState can run before restoreSessionState).
            Integer ramParkedBody = state.getCarrierParkedBodyId();
            long ramParkedSys = state.getCarrierParkedSystemAddress();
            if (ramParkedBody != null && ramParkedBody.intValue() > 0) {
                s.setCarrierParkedBodyId(ramParkedBody);
                s.setCarrierParkedSystemAddress(ramParkedSys != 0L ? Long.valueOf(ramParkedSys) : null);
            }
            if (state.getExobiologyCreditsTotalUnsold() != null) {
                s.setExobiologyCreditsTotalUnsold(state.getExobiologyCreditsTotalUnsold());
            }
            if (state.getGeoSurveyCreditsTotal() != null) {
                s.setGeoSurveyCreditsTotal(state.getGeoSurveyCreditsTotal());
            }
            if (state.getBountyCreditsTotalUnclaimed() != null) {
                s.setBountyCreditsTotalUnclaimed(state.getBountyCreditsTotalUnclaimed());
            }
            saveEdoSessionStateFromCache(s);
        } catch (Exception ex) {
            System.err.println("SystemCache: mergeEdoSessionBlobFromStoreSystem failed: " + ex.getMessage());
        }
    }

    private void tryRebuildSlimGlobalTableIfNeeded() throws SQLException {
        if (sqliteConnection == null || !globalStateHasColumn("exobiology_credits_total_unsold")) {
            return;
        }
        String json = sqliteReadSessionJsonRaw();
        if (json == null || json.isBlank()) {
            return;
        }
        String temp = SQLITE_GLOBAL_TABLE + "_slim_rebuild";
        boolean ac = sqliteConnection.getAutoCommit();
        try {
            sqliteConnection.setAutoCommit(false);
            try (java.sql.Statement st = sqliteConnection.createStatement()) {
                st.executeUpdate("DROP TABLE IF EXISTS " + temp);
                st.executeUpdate("CREATE TABLE " + temp + " ("
                        + "singleton INTEGER PRIMARY KEY CHECK (singleton = 1),"
                        + "schema_version INTEGER NOT NULL DEFAULT " + GLOBAL_SCHEMA_SLIM + ","
                        + "session_json TEXT NOT NULL)");
            }
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "INSERT INTO " + temp + " (singleton, schema_version, session_json) VALUES (1, ?, ?)")) {
                ps.setInt(1, GLOBAL_SCHEMA_SLIM);
                ps.setString(2, json);
                ps.executeUpdate();
            }
            try (java.sql.Statement st = sqliteConnection.createStatement()) {
                st.executeUpdate("DROP TABLE " + SQLITE_GLOBAL_TABLE);
                st.executeUpdate("ALTER TABLE " + temp + " RENAME TO " + SQLITE_GLOBAL_TABLE);
            }
            sqliteConnection.commit();
            sessionBlobMigrationChecked = false;
            migrateOverlayGlobalStateSchema();
            sessionBlobMigrationChecked = true;
        } catch (SQLException e) {
            try {
                sqliteConnection.rollback();
            } catch (SQLException ignored) {
            }
            throw e;
        } finally {
            sqliteConnection.setAutoCommit(ac);
        }
    }

    private CachedSystem sqliteLoadLastSystem() {
        if (sqliteConnection == null) {
            return null;
        }
        try {
            SessionHeader head = readCachePointerForLoadLastSystem();
            if (head.currentSystemAddress != 0L
                    || (head.currentSystemName != null && !head.currentSystemName.isEmpty())) {
                CachedSystem byPtr = sqliteGet(head.currentSystemAddress, head.currentSystemName);
                if (byPtr != null) {
                    return byPtr;
                }
            }
            try (PreparedStatement ps = sqliteConnection.prepareStatement(
                    "SELECT payload_json FROM systems ORDER BY updated_at DESC LIMIT 1");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return gson.fromJson(rs.getString(1), CachedSystem.class);
                }
            }
        } catch (SQLException ex) {
            System.err.println("SystemCache: sqlite load last failed: " + ex.getMessage());
        }
        return null;
    }

    private void sqliteUpsert(CachedSystem cs) {
        if (sqliteConnection == null || cs == null) {
            return;
        }
        String key = sqliteKey(cs.systemAddress, cs.systemName);
        if (key == null) {
            return;
        }
        int cachedBodyCount = (cs.bodies == null) ? 0 : cs.bodies.size();
        String payload = toSqlitePayloadJson(cs);
        long now = nextMonotonicUpdateMillis();
        String sql = "INSERT INTO systems (cache_key, system_address, canonical_name, system_name, total_bodies, fss_progress, all_bodies_found, cached_body_count, updated_at, payload_json, journal_event_log_json, model_snapshot_json, model_state) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(cache_key) DO UPDATE SET " +
                "system_address=excluded.system_address, canonical_name=excluded.canonical_name, system_name=excluded.system_name, " +
                "total_bodies=excluded.total_bodies, fss_progress=excluded.fss_progress, all_bodies_found=excluded.all_bodies_found, " +
                "cached_body_count=excluded.cached_body_count, updated_at=excluded.updated_at, payload_json=excluded.payload_json, " +
                "journal_event_log_json=excluded.journal_event_log_json, model_snapshot_json=excluded.model_snapshot_json, model_state=excluded.model_state";
        try (PreparedStatement ps = sqliteConnection.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setLong(2, cs.systemAddress);
            String canonical = canonicalName(cs.systemName);
            if (canonical == null || canonical.isBlank()) {
                ps.setNull(3, java.sql.Types.VARCHAR);
            } else {
                ps.setString(3, canonical);
            }
            ps.setString(4, cs.systemName);
            if (cs.totalBodies == null) ps.setNull(5, java.sql.Types.INTEGER); else ps.setInt(5, cs.totalBodies.intValue());
            if (cs.fssProgress == null) ps.setNull(6, java.sql.Types.DOUBLE); else ps.setDouble(6, cs.fssProgress.doubleValue());
            if (cs.allBodiesFound == null) ps.setNull(7, java.sql.Types.INTEGER); else ps.setInt(7, cs.allBodiesFound.booleanValue() ? 1 : 0);
            ps.setInt(8, cachedBodyCount);
            ps.setLong(9, now);
            ps.setString(10, payload);
            ps.setString(11, cs.journalEventLogJson);
            ps.setString(12, cs.modelSnapshotJson);
            ps.setString(13, cs.modelState);
            ps.executeUpdate();
        } catch (SQLException ex) {
            System.err.println("SystemCache: sqlite upsert failed: " + ex.getMessage());
        }
    }

    private synchronized long nextMonotonicUpdateMillis() {
        long now = System.currentTimeMillis();
        if (now <= lastUpdatedAtMs) {
            now = lastUpdatedAtMs + 1L;
        }
        lastUpdatedAtMs = now;
        return now;
    }

    private CachedSystemSummary sqliteGetSummary(long systemAddress, String systemName) {
        if (sqliteConnection == null) {
            return null;
        }
        try {
            if (systemAddress != 0L) {
                String canonical = canonicalName(systemName);
                final String sqlAddrPick;
                if (canonical != null && !canonical.isBlank()) {
                    sqlAddrPick = "SELECT system_address, system_name, total_bodies, fss_progress, all_bodies_found, cached_body_count "
                            + "FROM systems WHERE system_address=? OR canonical_name=? "
                            + "ORDER BY cached_body_count DESC, updated_at DESC LIMIT 1";
                } else {
                    sqlAddrPick = "SELECT system_address, system_name, total_bodies, fss_progress, all_bodies_found, cached_body_count "
                            + "FROM systems WHERE system_address=? "
                            + "ORDER BY cached_body_count DESC, updated_at DESC LIMIT 1";
                }
                try (PreparedStatement ps = sqliteConnection.prepareStatement(sqlAddrPick)) {
                    ps.setLong(1, systemAddress);
                    if (canonical != null && !canonical.isBlank()) {
                        ps.setString(2, canonical);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return readSummary(rs);
                        }
                    }
                }
            }
            String exactKey = sqliteKey(systemAddress, systemName);
            if (exactKey != null) {
                try (PreparedStatement ps = sqliteConnection.prepareStatement(
                        "SELECT system_address, system_name, total_bodies, fss_progress, all_bodies_found, cached_body_count "
                                + "FROM systems WHERE cache_key=? LIMIT 1")) {
                    ps.setString(1, exactKey);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return readSummary(rs);
                        }
                    }
                }
            }
            String canonical = canonicalName(systemName);
            if (canonical != null && !canonical.isBlank()) {
                try (PreparedStatement ps = sqliteConnection.prepareStatement(
                        "SELECT system_address, system_name, total_bodies, fss_progress, all_bodies_found, cached_body_count "
                                + "FROM systems WHERE canonical_name=? "
                                + "ORDER BY cached_body_count DESC, updated_at DESC LIMIT 1")) {
                    ps.setString(1, canonical);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return readSummary(rs);
                        }
                    }
                }
            }
        } catch (SQLException ex) {
            System.err.println("SystemCache: sqlite summary failed: " + ex.getMessage());
        }
        return null;
    }

    private static CachedSystemSummary readSummary(ResultSet rs) throws SQLException {
        long addr = rs.getLong(1);
        String name = rs.getString(2);
        Integer total = rs.getObject(3) != null ? Integer.valueOf(rs.getInt(3)) : null;
        Double progress = rs.getObject(4) != null ? Double.valueOf(rs.getDouble(4)) : null;
        Boolean all = rs.getObject(5) != null ? Boolean.valueOf(rs.getInt(5) == 1) : null;
        int bodyCount = rs.getInt(6);
        return new CachedSystemSummary(addr, name, total, progress, all, bodyCount);
    }

}
