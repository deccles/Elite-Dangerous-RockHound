package org.dce.ed.state;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.dce.ed.EliteDangerousOverlay;
import org.dce.ed.OverlayPreferences;
import org.dce.ed.cache.CachedSystem;
import org.dce.ed.cache.SystemCache;
import org.dce.ed.systemmodel.adapter.JournalEventAdapter;
import org.dce.systemmodel.journal.ScanBaryCentreRecord;
import org.dce.systemmodel.journal.ScanRecord;
import org.dce.ed.cache.SystemStore;
import org.dce.ed.edsm.BodiesResponse;
import org.dce.ed.exobiology.BodyAttributes;
import org.dce.ed.exobiology.ExobiologyData;
import org.dce.ed.exobiology.ExobiologyData.BioCandidate;
import org.dce.ed.exobiology.NebulaGuardianClassifier;
import org.dce.ed.logreader.EliteEventType;
import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.FleetCarrierCommanderPresence;
import org.dce.ed.logreader.FleetCarrierPresenceJournalBootstrap;

import com.google.gson.JsonObject;
import org.dce.ed.logreader.LiveJournalMonitor;
import org.dce.ed.logreader.event.BioScanPredictionEvent;
import org.dce.ed.logreader.event.CarrierJumpEvent;
import org.dce.ed.logreader.event.CarrierLocationEvent;
import org.dce.ed.logreader.event.FsdJumpEvent;
import org.dce.ed.logreader.event.FssAllBodiesFoundEvent;
import org.dce.ed.logreader.event.FssBodySignalsEvent;
import org.dce.ed.logreader.event.FssDiscoveryScanEvent;
import org.dce.ed.logreader.event.LocationEvent;
import org.dce.ed.logreader.event.SaasignalsFoundEvent;
import org.dce.ed.logreader.event.ScanBaryCentreEvent;
import org.dce.ed.logreader.event.ScanEvent;
import org.dce.ed.logreader.event.ScanOrganicEvent;
import org.dce.ed.logreader.event.StatusEvent;
import org.dce.ed.exobiology.BioScannerDrawn;
import org.dce.ed.exobiology.OrganicDataLedger;
import org.dce.ed.exobiology.ScanAnimationGuard;
import org.dce.ed.logreader.event.SupercruiseExitEvent;
import org.dce.ed.util.EdsmClient;
import org.dce.ed.util.FirstBonusHelper;
import org.dce.ed.util.RingGeometryUtil;
import org.dce.ed.util.RingSummaryFormatter;
import org.dce.ed.util.ExplorationBodyCredits;
import org.dce.ed.util.ValuableBodyExplorationEstimate;

/**
 * Consumes Elite Dangerous journal events and mutates a SystemState.
 *
 * All GUI logic has been removed.
 * This engine may be invoked by Swing, CLI tools, or background processors.
 */
public class SystemEventProcessor {

    private final SystemState state;
    private final SystemStore systemCache;
    private final EdsmClient edsmClient; // optional; may be null
	private String clientKey;

    // Last known surface position from Status.json (used to pin ScanOrganic sample points).
    private Double lastLatitude;
    private Double lastLongitude;
    private String lastBodyName;
    private boolean lastOnFootOrSrv;
    private final ScanAnimationGuard scanAnimationGuard = new ScanAnimationGuard();
    private final OrganicDataLedger organicLedger = new OrganicDataLedger();
    /** Unsold samples before a death, from the journals; used until this processor has seen a sale or death. */
    private Function<Instant, List<OrganicDataLedger.Sample>> heldFromJournals = this::readHeldFromJournals;
    private final FleetCarrierCommanderPresence fleetCarrierPresence = new FleetCarrierCommanderPresence();

    public SystemEventProcessor(String clientKey, SystemState state) {
        this(clientKey, state, null);
    }

    public SystemEventProcessor(String clientKey, SystemState state, EdsmClient edsmClient) {
    	this.clientKey = clientKey;
        this.state = state;
        this.edsmClient = edsmClient;
        this.systemCache = SystemCache.getInstance();
    }

    /**
     * Entry point: consume any event and update SystemState.
     */
    public void handleEvent(EliteLogEvent event) {
        // Journal events, Status.json events (watcher thread) and the EDSM merge all mutate the same
        // SystemState; serialize them so a jump can't interleave with a merge or a scan.
        synchronized (state) {
            handleEventLocked(event);
        }
    }

    private void handleEventLocked(EliteLogEvent event) {
        applyScanAnimationGuard(event);
        if (event != null && event.getType() == EliteEventType.DIED) {
            forgetLostOrganicSamples(event);
        }
        organicLedger.onEvent(event);

        if (event instanceof StatusEvent) {
            handleStatus((StatusEvent) event);
            return;
        }

        if (event instanceof LocationEvent) {
            LocationEvent e = (LocationEvent) event;
            state.setDocked(e.isDocked());
            fleetCarrierPresence.onLocation(e.getRawJson());
            syncCommanderAboardFleetCarrier();
            enterSystem(e.getStarSystem(), e.getSystemAddress(), e.getStarPos());
            if (e.isDocked()) {
                assignCarrierParkedOrbit(e.getBodyId(), e.getSystemAddress());
            }
            // Do not clear carrier orbit when Docked=false: Elite often omits or disagrees here while
            // CarrierLocation still reports the orbit BodyID (see SystemTabPanel.resolveCommanderRefBodyId).
            return;
        }

        if (event instanceof FsdJumpEvent) {
            FsdJumpEvent e = (FsdJumpEvent) event;
            if (e.getDocked() != null) {
                state.setDocked(e.getDocked().booleanValue());
            }
            // Personal FSD does not move the fleet carrier; keep last journal-known orbit (body + system).
            fleetCarrierPresence.onPersonalFsdJump(e);
            syncCommanderAboardFleetCarrier();

            // Personal FSDJump always changes star system. Journal includes Docked:false in open
            // space; the old `docked == null || docked` guard skipped that common case whenever
            // Docked was present on the event.
            enterSystem(e.getStarSystem(), e.getSystemAddress(), e.getStarPos());
            return;
        }

        if (event instanceof CarrierJumpEvent) {
            CarrierJumpEvent e = (CarrierJumpEvent) event;
            state.setDocked(e.isDocked());
            fleetCarrierPresence.onCarrierJump(e);
            syncCommanderAboardFleetCarrier();
            if (fleetCarrierPresence.shouldCarrierJumpMoveCommander(e)) {
                enterSystem(e.getStarSystem(), e.getSystemAddress(), e.getStarPos());
            }
            assignCarrierParkedOrbit(e.getBodyId(), e.getSystemAddress());
            return;
        }

        // Elite often emits CarrierLocation (not Location) when aboard a fleet carrier; BodyID is the orbit body.
        if (event instanceof CarrierLocationEvent) {
            CarrierLocationEvent e = (CarrierLocationEvent) event;
            if (fleetCarrierPresence.shouldCarrierLocationMoveCommander()) {
                enterSystem(e.getStarSystem(), e.getSystemAddress(), state.getStarPos());
            }
            assignCarrierParkedOrbit(e.getBodyId(), e.getSystemAddress());
            return;
        }

        if (event.getType() == EliteEventType.DOCKED) {
            state.setDocked(true);
            JsonObject obj = event.getRawJson();
            fleetCarrierPresence.onDocked(obj);
            syncCommanderAboardFleetCarrier();
            if (obj != null) {
                // Docked carries StarSystem/SystemAddress. If FSDJump was missed by the live
                // monitor, this still recovers SystemState (Gliese/Core loop 2026-08-04).
                String dockedSystem = obj.has("StarSystem") && !obj.get("StarSystem").isJsonNull()
                        ? obj.get("StarSystem").getAsString()
                        : null;
                long systemAddress = obj.has("SystemAddress") && !obj.get("SystemAddress").isJsonNull()
                        ? obj.get("SystemAddress").getAsLong()
                        : state.getSystemAddress();
                if (dockedSystem != null && !dockedSystem.isBlank()) {
                    enterSystem(dockedSystem, systemAddress, state.getStarPos());
                }
                int bodyId = obj.has("BodyID") && !obj.get("BodyID").isJsonNull()
                        ? obj.get("BodyID").getAsInt()
                        : -1;
                if (bodyId > 0) {
                    assignCarrierParkedOrbit(bodyId, systemAddress);
                }
            }
            return;
        }

        if (event instanceof SupercruiseExitEvent sc) {
            // Same recovery path as Docked: Elite always includes StarSystem here.
            if (sc.getStarSystem() != null && !sc.getStarSystem().isBlank()) {
                enterSystem(sc.getStarSystem(), sc.getSystemAddress(), state.getStarPos());
            }
            return;
        }

        if (event.getType() == EliteEventType.UNDOCKED) {
            state.setDocked(false);
            fleetCarrierPresence.onUndocked(event.getRawJson());
            syncCommanderAboardFleetCarrier();
            return;
        }

        if (event instanceof FssDiscoveryScanEvent) {
            handleFssDiscovery((FssDiscoveryScanEvent) event);
            return;
        }

        if (event instanceof ScanEvent) {
            handleScan((ScanEvent) event);
            return;
        }

        if (event instanceof ScanBaryCentreEvent) {
            handleScanBaryCentre((ScanBaryCentreEvent) event);
            return;
        }

        if (event instanceof SaasignalsFoundEvent) {
            handleSaaSignals((SaasignalsFoundEvent) event);
            return;
        }

        if (event instanceof FssBodySignalsEvent) {
            handleFssBodySignals((FssBodySignalsEvent) event);
            return;
        }

        if (event instanceof FssAllBodiesFoundEvent) {
            handleFssAllBodiesFound((FssAllBodiesFoundEvent) event);
            return;
        }

        if (event instanceof ScanOrganicEvent) {
            handleScanOrganic((ScanOrganicEvent) event);
            return;
        }
    }


    // ---------------------------------------------------------------------
    // Nebula + Guardian system flags (ported from BioScan)
    // ---------------------------------------------------------------------

    private void applySystemClassifiersToAllBodies() {
        String nebulaTag = NebulaGuardianClassifier.determineNebulaTag(
                state.getSystemName(),
                state.getStarPos(),
                "all");

        boolean guardian = NebulaGuardianClassifier.isGuardianSystem(state.getStarPos());

        for (BodyInfo b : state.getBodies().values()) {
            b.setNebula(nebulaTag);
            b.setGuardianSystem(Boolean.valueOf(guardian));
        }
    }

    private void applySystemClassifiersToBody(BodyInfo b) {
        if (b == null) {
            return;
        }

        String nebulaTag = NebulaGuardianClassifier.determineNebulaTag(
                state.getSystemName(),
                state.getStarPos(),
                "all");

        boolean guardian = NebulaGuardianClassifier.isGuardianSystem(state.getStarPos());

        b.setNebula(nebulaTag);
        b.setGuardianSystem(Boolean.valueOf(guardian));
    }

    // ---------------------------------------------------------------------
    // System transition handling
    // ---------------------------------------------------------------------

    private void syncCommanderAboardFleetCarrier() {
        state.setCommanderAboardFleetCarrier(fleetCarrierPresence.isAboard());
    }

    /**
     * {@link org.dce.ed.logreader.LiveJournalMonitor} resumes from a tail cursor and does not replay
     * history, so seed aboard-carrier presence from recent journals once at startup. Otherwise a
     * commander already docked on their carrier is treated as off-carrier and the departure-time
     * {@code CarrierLocation} is announced as "Jump complete".
     */
    public void bootstrapFleetCarrierPresenceFromJournal() {
        FleetCarrierPresenceJournalBootstrap.replayInto(fleetCarrierPresence);
        syncCommanderAboardFleetCarrier();
    }

    /** Last known carrier orbit from journal; not cleared on commander FSD. */
    private void assignCarrierParkedOrbit(int bodyId, long systemAddress) {
        if (SystemCache.isJournalReplaceSystemWrite()) {
            return;
        }
        if (bodyId > 0 && systemAddress != 0L) {
            state.setCarrierParkedBodyId(Integer.valueOf(bodyId));
            state.setCarrierParkedSystemAddress(systemAddress);
            // During bulk rescan, session_json is merged once after replay; avoid per-event writes.
            if (SystemCache.isBulkSystemWrite()) {
                return;
            }
            // RescanJournalsMain and any other caller of handleEvent bypass UI tabs — persist into session_json here.
            try {
                SystemCache.getInstance().mergeCommanderSessionFromReplayedState(state);
            } catch (Exception ignored) {
            }
        }
    }

    private void enterSystem(String name, long addr, double[] starPos) {
        boolean sameName = name != null && name.equals(state.getSystemName());
        boolean sameAddr = addr != 0L && addr == state.getSystemAddress();

        if (sameName || sameAddr) {
            if (name != null) {
                state.setSystemName(name);
            }
            if (addr != 0L) {
                state.setSystemAddress(addr);
            }
            if (starPos != null) {
                state.setStarPos(starPos);
            }
            applySystemClassifiersToAllBodies();

            return;
        }

        // Targeted single-system journal replay must never hydrate another system from SQLite mid-loop.
        if (SystemCache.isJournalReplaceSystemWrite()) {
            return;
        }

        // New system: clear old one (commander moved; fleet carrier orbit is kept — see carrierParkedSystemAddress.)
        state.setSystemName(name);
        state.setSystemAddress(addr);
        state.setStarPos(starPos);

        state.resetBodies();
        state.setJournalEventLog(List.of());
        state.setTotalBodies(null);
        state.setNonBodyCount(null);
        state.setFssProgress(null);
        state.setAllBodiesFound(null);

        // 1) Load from local cache (fast; gives you a body list even when FSS won't re-fire)
        CachedSystem cs = systemCache.get(addr, name);
        if (cs != null) {
            systemCache.loadInto(state, cs);
        }

        applySystemClassifiersToAllBodies();

        // 2) Enrich from EDSM off the journal thread. A slow/hung EDSM call used to stall
        // LiveJournalMonitor for the whole fight (massacre kills only appeared after hyperspace).
        if (edsmClient != null && name != null && !name.isEmpty()) {
            final String systemName = name;
            final long systemAddr = addr;
            Thread t = new Thread(() -> enrichBodiesFromEdsmAsync(systemName, systemAddr), "EDO-EdsmBodies");
            t.setDaemon(true);
            t.start();
        }
    }

    private void enrichBodiesFromEdsmAsync(String systemName, long systemAddr) {
        try {
            BodiesResponse edsmBodies = edsmClient.showBodies(systemName);
            if (edsmBodies == null) {
                return;
            }
            // Only merge if the commander is still in this system. Check and merge under the same
            // lock as handleEvent so a jump can't land between the check and the merge.
            synchronized (state) {
                String current = state.getSystemName();
                long currentAddr = state.getSystemAddress();
                boolean sameName = systemName.equals(current);
                boolean sameAddr = systemAddr != 0L && systemAddr == currentAddr;
                if (!sameName && !sameAddr) {
                    return;
                }
                systemCache.mergeBodiesFromEdsm(state, edsmBodies);
                applySystemClassifiersToAllBodies();
            }
        } catch (Exception ex) {
            // best-effort only; never block system state updates
            ex.printStackTrace();
        }
    }

    // ---------------------------------------------------------------------
    // FSS Discovery (honk)
    // ---------------------------------------------------------------------

    private void handleFssDiscovery(FssDiscoveryScanEvent e) {
        if (state.getSystemName() == null) {
            state.setSystemName(e.getSystemName());
        }
        if (e.getSystemAddress() != 0L) {
            state.setSystemAddress(e.getSystemAddress());
        }

        state.setFssProgress(e.getProgress());
        state.setTotalBodies(e.getBodyCount());
        state.setNonBodyCount(e.getNonBodyCount());
    }

    // ---------------------------------------------------------------------
    // SCAN event (detailed body scan)
    // ---------------------------------------------------------------------

    private void handleScanBaryCentre(ScanBaryCentreEvent e) {
        if (e.getBodyId() < 0) {
            return;
        }
        if (e.getStarSystem() != null && !e.getStarSystem().isBlank()) {
            state.setSystemName(e.getStarSystem());
        }
        if (e.getSystemAddress() != 0L) {
            state.setSystemAddress(e.getSystemAddress());
        }
        BodyInfo info = state.getOrCreateBody(e.getBodyId());
        info.setBodyId(e.getBodyId());
        info.setStarSystem(e.getStarSystem());
        if (e.getStarSystem() != null && !e.getStarSystem().isBlank()) {
            info.setBodyName(e.getStarSystem() + " barycentre " + e.getBodyId());
        }
        info.setScanBarycentreRow(true);
        info.setOrbitalPeriod(e.getOrbitalPeriod());
        if (e.getSemiMajorAxisM() != null) {
            info.setSemiMajorAxisM(e.getSemiMajorAxisM());
        }
        if (e.getEccentricity() != null) {
            info.setEccentricity(e.getEccentricity());
        }
        if (e.getOrbitalInclination() != null) {
            info.setOrbitalInclination(e.getOrbitalInclination());
        }
        if (e.getPeriapsis() != null) {
            info.setPeriapsis(e.getPeriapsis());
        }
        if (e.getAscendingNode() != null) {
            info.setAscendingNode(e.getAscendingNode());
        }
        if (e.getMeanAnomaly() != null) {
            info.setMeanAnomaly(e.getMeanAnomaly());
        }
        Instant scanInstant = e.getTimestamp();
        if (scanInstant != null) {
            info.setOrbitalEpochMillis(Long.valueOf(scanInstant.toEpochMilli()));
        }
        state.getBodies().put(Integer.valueOf(e.getBodyId()), info);
        ScanBarycentreRows.linkPlanetHostedBarycentreFromMembers(e.getBodyId(), state.getBodies());
        ScanBaryCentreRecord modelRec = JournalEventAdapter.fromScanBaryCentreEvent(e);
        state.appendJournalEvent(modelRec);
    }

    private void handleScan(ScanEvent e) {
        // Scans can appear before the Location/FsdJump event that establishes the active system
        // (e.g., carrier-related event ordering). Make sure we're in the scan's system first,
        // otherwise later enterSystem(...) will resetBodies() and discard this scan.
        String scanSystemName = e.getStarSystem();
        long scanSystemAddress = e.getSystemAddress();

        boolean sameName = scanSystemName != null
                && scanSystemName.equals(state.getSystemName());
        boolean sameAddr = scanSystemAddress != 0L
                && scanSystemAddress == state.getSystemAddress();

        if (!sameName || !sameAddr) {
            enterSystem(scanSystemName, scanSystemAddress, state.getStarPos());
        }

        if (isBeltOrRing(e.getBodyName())) {
            return;
        }

        // IMPORTANT:
        // If BodyID is missing (-1), never use -1 as the map key (or it will be skipped by SystemCache.storeSystem()).
        // Use a stable temp key derived from body name instead.
        int key =
                e.getBodyId() >= 0
                        ? e.getBodyId()
                        : tempBodyKey(e.getBodyName());

        BodyInfo info;

        if (e.getBodyId() >= 0) {
            // If we previously created a temp entry for this same body name, migrate it now.
            migrateTempBodyIfPresent(e.getBodyId(), e.getBodyName());
            info = state.getOrCreateBody(e.getBodyId());
        } else {
            info = state.getOrCreateBody(key);
        }

        if (info.getStarPos() == null && state.getStarPos() != null) {
            info.setStarPos(state.getStarPos());
        }

        // Store a non--1 id so persistence works. If/when we later learn the real BodyID,
        // migrateTempBodyIfPresent(...) will move/merge into the real ID entry.
        info.setBodyId(key);

        info.setBodyName(e.getBodyName());
        info.setStarSystem(e.getStarSystem());
        info.setBodyShortName(state.computeShortName(e.getStarSystem(), e.getBodyName()));

        info.setDistanceLs(e.getDistanceFromArrivalLs());
        info.setLandable(e.isLandable());
        info.setGravityMS(e.getSurfaceGravity());

        Double pPa = e.getSurfacePressure();
        if (pPa != null && !Double.isNaN(pPa)) {
            // Journal SurfacePressure is in Pascals; store in atmospheres for rules/UI
            info.setSurfacePressure(pPa / 101325.0);
        }

        info.setAtmoOrType(chooseAtmoOrType(e));
        String tfState = e.getTerraformState();
        if (tfState != null && !tfState.isBlank()) {
            info.setTerraformState(tfState);
        }
        Double scanMassEm = e.getMassEm();
        if (scanMassEm != null && scanMassEm.doubleValue() > 0) {
            info.setMassEm(scanMassEm);
        }

        String scanPlanetClass = e.getPlanetClass();
        if (scanPlanetClass != null && !scanPlanetClass.isBlank()) {
            info.setPlanetClass(scanPlanetClass);
        }
        info.setAtmosphere(e.getAtmosphere());

        if (e.getAtmosphereComposition() != null && !e.getAtmosphereComposition().isEmpty()) {
            info.setAtmosphereComposition(e.getAtmosphereComposition());
        }

        if (e.getSurfaceTemperature() != null) {
            info.setSurfaceTempK(e.getSurfaceTemperature());
        }

        if (e.getVolcanism() != null && !e.getVolcanism().isEmpty()) {
            info.setVolcanism(e.getVolcanism());
        }

        if (e.getStarType() != null && !e.getStarType().isEmpty()) {
        	info.setStarType(e.getStarType());
        }

        if (e.getWasMapped() != null)
        {
            info.setWasMapped(e.getWasMapped());
        }
        if (e.getWasDiscovered() != null)
        {
            info.setWasDiscovered(e.getWasDiscovered());
        }
        if (e.getWasFootfalled() != null)
        {
            info.setWasFootfalled(e.getWasFootfalled());
        }
        
        info.setOrbitalPeriod(e.getOrbitalPeriod());
        if (e.getSemiMajorAxisM() != null) {
            info.setSemiMajorAxisM(e.getSemiMajorAxisM());
        }
        if (e.getEccentricity() != null) {
            info.setEccentricity(e.getEccentricity());
        }
        if (e.getOrbitalInclination() != null) {
            info.setOrbitalInclination(e.getOrbitalInclination());
        }
        if (e.getPeriapsis() != null) {
            info.setPeriapsis(e.getPeriapsis());
        }
        if (e.getAscendingNode() != null) {
            info.setAscendingNode(e.getAscendingNode());
        }
        if (e.getMeanAnomaly() != null) {
            info.setMeanAnomaly(e.getMeanAnomaly());
        }

        Instant scanInstant = e.getTimestamp();
        if (scanInstant != null) {
            info.setOrbitalEpochMillis(Long.valueOf(scanInstant.toEpochMilli()));
        }

        if (ScanParents.scanIndicatesStellarBody(e)) {
            info.setRingSummaryLines(null);
            info.setRingReserveHumanized(null);
        } else {
            String resH = RingSummaryFormatter.humanizeReserve(e.getReserveLevel());
            if (!resH.isEmpty()) {
                info.setRingReserveHumanized(resH);
            }
            if (e.getRings() != null && !e.getRings().isEmpty()) {
                info.setRingSummaryLines(RingSummaryFormatter.fromJournal(e.getRings(), e.getReserveLevel()));
                RingGeometryUtil.mergeBandsInto(info, RingGeometryUtil.fromJournal(e.getRings()), true);
            }
        }

        if (e.getRadius() != null && e.getRadius().doubleValue() > 0) {
            info.setRadius(e.getRadius());
        }
        if (e.getAxialTilt() != null) {
            info.setAxialTilt(e.getAxialTilt());
        }

        List<ScanEvent.ParentRef> plist = e.getParents();
        int immediateParent = ScanParents.immediateOrbitParentBodyId(plist, e, state.getBodies());
        if (immediateParent >= 0) {
            info.setImmediateParentBodyId(immediateParent);
        } else {
            info.setImmediateParentBodyId(-1);
        }
        if (plist != null && !plist.isEmpty()) {
            info.setJournalParentRefs(JournalParentRefs.fromScanParents(plist));
        }
        ScanBarycentreRows.linkPlanetHostedBarycentreFromMoonScan(info, plist, state.getBodies());

        int parentStarBodyId = findParentStarBodyId(e);
        if (parentStarBodyId >= 0) {
            info.setParentStarBodyId(parentStarBodyId);

            BodyInfo parentStar = state.getBodies().get(Integer.valueOf(parentStarBodyId));
            if (parentStar != null
                    && parentStar.getBodyName() != null
                    && !parentStar.getBodyName().isEmpty()) {
                info.setParentStar(parentStar.getBodyName());
                info.setStarType(parentStar.getStarType());
            }
        }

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

        // Use the stable key, never e.getBodyId() when it is -1.
        state.getBodies().put(key, info);

        if (e.getBodyId() >= 0) {
            ScanRecord modelRec = JournalEventAdapter.fromScanEvent(e);
            state.appendJournalEvent(modelRec);
        }

        for (BodyInfo body : state.getBodies().values()) {
            updatePredictions(body);
        }
    }

    private static int findParentStarBodyId(ScanEvent e) {
        if (e == null) {
            return -1;
        }

        List<ScanEvent.ParentRef> parents = e.getParents();
        if (parents == null || parents.isEmpty()) {
            return -1;
        }

        for (ScanEvent.ParentRef p : parents) {
            if (p == null || p.getType() == null) {
                continue;
            }
            if ("Star".equalsIgnoreCase(p.getType())) {
                return p.getBodyId();
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------------
    // SAASignalsFound (DSS results)
    // ---------------------------------------------------------------------

    private void handleSaaSignals(SaasignalsFoundEvent e) {
    	BodyInfo info = getOrCreateBody(e.getBodyId(), e.getBodyName());

        List<SaasignalsFoundEvent.Signal> signals = e.getSignals();
        if (signals != null) {
            for (SaasignalsFoundEvent.Signal s : signals) {
                String type = toLower(s.getType());
                String loc = toLower(s.getTypeLocalised());

                if (type.contains("biological") || loc.contains("biological")) {
                    info.setHasBio(true);
                } else if (type.contains("geological") || loc.contains("geological")) {
                    info.setHasGeo(true);
                }
            }
        }

        List<SaasignalsFoundEvent.Genus> genuses = e.getGenuses();
        if (genuses != null) {
            for (SaasignalsFoundEvent.Genus g : genuses) {
                String genusName = toLower(g.getGenusLocalised());
                if (genusName.isEmpty()) {
                    genusName = toLower(g.getGenus());
                }
                if (!genusName.isEmpty()) {
                    info.addObservedGenus(genusName);
                }
            }
            updatePredictions(info);
        }


    }

    // ---------------------------------------------------------------------
    // FSSBodySignalsEvent (FSS version of DSS signals)
    // ---------------------------------------------------------------------

    private void handleFssBodySignals(FssBodySignalsEvent e) {
    	BodyInfo info = getOrCreateBody(e.getBodyId(), e.getBodyName());

        List<SaasignalsFoundEvent.Signal> signals = e.getSignals();
        if (signals != null) {
            for (SaasignalsFoundEvent.Signal s : signals) {
                String type = toLower(s.getType());
                String loc = toLower(s.getTypeLocalised());

                if (type.contains("biological") || loc.contains("biological")) {
                    info.setHasBio(true);
                    applyBioSignalCount(info,  s.getCount());
                    
                } else if (type.contains("geological") || loc.contains("geological")) {
                    info.setHasGeo(true);
                }
            }

        }
    }

    // ---------------------------------------------------------------------
    // FSSAllBodiesFound – all bodies in system discovered
    // ---------------------------------------------------------------------

    private void handleFssAllBodiesFound(FssAllBodiesFoundEvent e) {
        if (state.getSystemName() == null) {
            state.setSystemName(e.getSystemName());
        }
        if (e.getSystemAddress() != 0L) {
            state.setSystemAddress(e.getSystemAddress());
        }

        if (state.getTotalBodies() == null && e.getBodyCount() > 0) {
            state.setTotalBodies(e.getBodyCount());
        }

        state.setAllBodiesFound(Boolean.TRUE);
    }

    // ---------------------------------------------------------------------
    // ScanOrganic – the most important exobiology event
    // ---------------------------------------------------------------------

    /**
     * Boarding within {@link ScanAnimationGuard#QUICK_BOARD} of a genus-completing {@code Analyse} flags that
     * species as an unconfirmed completion; drawing the Genetic Sampler on foot afterwards (any body) and keeping
     * it out until the replayed animation finishes resolves it.
     */
    private void applyScanAnimationGuard(EliteLogEvent event) {
        if (event == null) {
            return;
        }
        scanAnimationGuard.onEvent(event).ifPresent(qb -> {
            if (!isCurrentSystem(qb.systemAddress())) {
                return;
            }
            BodyInfo body = state.getBodies().get(qb.bodyId());
            String displayName = bioDisplayName(qb.analyse());
            if (body != null && displayName != null) {
                body.markBioCompletionUnconfirmed(displayName, qb.boardedAt().toEpochMilli());
            }
        });
        scanAnimationGuard.finishedDraw().ifPresent(drawn -> {
            long drawnMs = drawn.toEpochMilli();
            if (BioScannerDrawn.markDrawn(drawnMs)) {
                for (BodyInfo b : state.getBodies().values()) {
                    b.pruneConfirmedBioCompletions(drawnMs);
                }
            }
        });
    }

    /** Death wipes every unsold sample, in this system and any other. */
    private void forgetLostOrganicSamples(EliteLogEvent died) {
        Set<OrganicDataLedger.Sample> lost = new LinkedHashSet<>(organicLedger.held());
        if (!organicLedger.isBoundarySeen()) {
            lost.addAll(heldFromJournals.apply(died.getTimestamp()));
        }
        Set<Long> systems = new LinkedHashSet<>();
        lost.forEach(s -> systems.add(Long.valueOf(s.systemAddress())));
        for (Long addr : systems) {
            boolean current = addr.longValue() != 0L && addr.longValue() == state.getSystemAddress();
            Map<Integer, List<String>> byBody = OrganicDataLedger.namesByBody(lost, addr.longValue());
            if (current) {
                byBody.forEach((bodyId, names) -> {
                    BodyInfo body = state.getBodies().get(bodyId);
                    if (body != null) {
                        names.forEach(body::forgetBioSamples);
                    }
                });
            }
            // A targeted single-system replay must not write other systems.
            if (current || !SystemCache.isJournalReplaceSystemWrite()) {
                SystemCache.getInstance().forgetBioSamples(addr.longValue(), byBody);
            }
        }
    }

    private List<OrganicDataLedger.Sample> readHeldFromJournals(Instant before) {
        try {
            Path dir = OverlayPreferences.resolveJournalDirectory(clientKey);
            if (dir != null && Files.isDirectory(dir)) {
                return OrganicDataLedger.fromJournals(dir, before).held();
            }
        } catch (Exception ex) {
            System.err.println("[EDO] Could not read unsold exobiology samples: " + ex.getMessage());
        }
        return List.of();
    }

    void setHeldFromJournalsForTests(Function<Instant, List<OrganicDataLedger.Sample>> source) {
        heldFromJournals = source;
    }

    private boolean isCurrentSystem(long systemAddress) {
        return systemAddress == 0L || state.getSystemAddress() == 0L || state.getSystemAddress() == systemAddress;
    }

    /** "Genus Species" as stored on {@link BodyInfo}; same construction as {@link #handleScanOrganic}. */
    static String bioDisplayName(ScanOrganicEvent e) {
        String genusName = firstNonBlank(e.getGenusLocalised(), e.getGenus());
        String speciesName = firstNonBlank(e.getSpeciesLocalised(), e.getSpecies());
        if (genusName == null || genusName.isEmpty()) {
            return null;
        }
        if (speciesName != null && speciesName.startsWith(genusName + " ")) {
            speciesName = speciesName.replace(genusName, "").trim();
        }
        return (speciesName != null && !speciesName.isEmpty()) ? genusName + " " + speciesName : genusName;
    }

    private void handleScanOrganic(ScanOrganicEvent e) {
        if (e.getSystemAddress() != 0L && state.getSystemAddress() == 0L) {
            state.setSystemAddress(e.getSystemAddress());
        }

        BodyInfo info = getOrCreateBody(e.getBodyId(), e.getBodyName());
        info.setHasBio(true);

        CachedSystem system = SystemCache.getInstance().get(e.getSystemAddress(), null);

        String bodyName = e.getBodyName();
        if (bodyName != null && !bodyName.isEmpty()) {
            if (info.getBodyName() == null || info.getBodyName().isEmpty()) {
                info.setBodyName(bodyName);
            }
            if (info.getShortName() == null || info.getShortName().isEmpty()) {
                info.setBodyShortName(state.computeShortName(system.systemName, bodyName));
            }
        }

        String genusName = firstNonBlank(e.getGenusLocalised(), e.getGenus());
        String speciesName = firstNonBlank(e.getSpeciesLocalised(), e.getSpecies());

        if (speciesName.startsWith(genusName + " ")) {
            speciesName = speciesName.replace(genusName,"").trim(); 
        }

        if (genusName != null && !genusName.isEmpty()) {
            info.addObservedGenusPrefix(genusName);

            String displayName;
            if (speciesName != null && !speciesName.isEmpty()) {
                displayName = genusName + " " + speciesName;
            } else {
                displayName = genusName;
            }
            info.addObservedBioDisplayName(displayName);
            info.recordBioSample(displayName, e.getScanType());

            if (lastOnFootOrSrv && lastLatitude != null && lastLongitude != null) {
                if (lastBodyName == null
                        || lastBodyName.isBlank()
                        || bodyName == null
                        || bodyName.isBlank()
                        || lastBodyName.equals(bodyName)) {
                    info.recordBioSamplePoint(
                            displayName,
                            e.getScanType(),
                            lastLatitude.doubleValue(),
                            lastLongitude.doubleValue());
                }
            }
        }
    }

    
    private void handleStatus(StatusEvent e) {
        if (e == null) {
            return;
        }
        state.setDocked(e.isDocked());

        lastLatitude = e.getLatitude();
        lastLongitude = e.getLongitude();
        lastBodyName = e.getBodyName();

        // This is the ONLY flag that matters for "we have real surface coordinates".
        lastOnFootOrSrv = e.getDecodedFlags() != null && e.getDecodedFlags().hasLatLong;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.trim().isEmpty()) {
            return a.trim();
        }
        if (b != null && !b.trim().isEmpty()) {
            return b.trim();
        }
        return null;
    }

    private static String toLower(String s) {
        return (s == null) ? "" : s.toLowerCase(java.util.Locale.ROOT);
    }

    // ---------------------------------------------------------------------
    // Prediction handling
    // ---------------------------------------------------------------------

    private void updatePredictions(BodyInfo info) {
        if (!info.hasBio()) {
            return;
        }

        // If DSS/SAASignalsFound gave us observed genus, use it to FILTER existing predictions
        // even if we already predicted earlier.
        if (info.getPredictions() != null && !info.getPredictions().isEmpty()
                && info.getObservedGenusPrefixes() != null && !info.getObservedGenusPrefixes().isEmpty()) {

            List<BioCandidate> filtered = new java.util.ArrayList<>();

            for (BioCandidate cand : info.getPredictions()) {
                String display = toLower(cand.getDisplayName());

                // Take the "genus" as the first token of the prediction display name.
                // e.g. "Bacterium ..." -> "bacterium"
                String predictedGenus = display;
                int idx = display.indexOf(' ');
                if (idx > 0) {
                    predictedGenus = display.substring(0, idx).trim();
                }

                boolean match = false;
                for (String observed : info.getObservedGenusPrefixes()) {
                    String obs = toLower(observed).trim();

                    // Normalize a bit (some events/strings are inconsistent: bacterium/bacteria, stratum/strata)
                    obs = normalizeGenus(obs);
                    String pred = normalizeGenus(predictedGenus);

                    if (pred.equals(obs)) {
                        match = true;
                        break;
                    }
                }

                if (match) {
                    filtered.add(cand);
                }
            }

            // If we found any matches, replace the list with only observed-genus matches.
            // If we found none, fall through and allow fresh prediction computation below.
            if (!filtered.isEmpty()) {
                info.setPredictions(filtered);
                return;
            }
        }

        // If we already have predictions and no observed-genus filtering changed anything, keep them.
        if (info.getPredictions() != null && !info.getPredictions().isEmpty()) {
            return;
        }

        BodyAttributes attrs = info.buildBodyAttributes(state);
        if (attrs == null) {
            // This is the normal case when FSSBodySignals arrives before the Detailed Scan.
            return;
        }

        List<BioCandidate> candidates = ExobiologyData.predict(attrs);
        if (candidates == null || candidates.isEmpty()) {
            info.clearPredictions();
            return;
        }

        // If we have observed genus, filter fresh candidates too.
        if (info.getObservedGenusPrefixes() != null && !info.getObservedGenusPrefixes().isEmpty()) {
            List<BioCandidate> filtered = new java.util.ArrayList<>();

            for (BioCandidate cand : candidates) {
                String display = toLower(cand.getDisplayName());
                String predictedGenus = display;
                int idx = display.indexOf(' ');
                if (idx > 0) {
                    predictedGenus = display.substring(0, idx).trim();
                }

                boolean match = false;
                for (String observed : info.getObservedGenusPrefixes()) {
                    String obs = normalizeGenus(toLower(observed).trim());
                    String pred = normalizeGenus(predictedGenus);

                    if (pred.equals(obs)) {
                        match = true;
                        break;
                    }
                }

                if (match) {
                    filtered.add(cand);
                }
            }

            if (!filtered.isEmpty()) {
                // Publish first (so UI can render immediately), then return.
                info.setPredictions(filtered);

                boolean bonusApplies = FirstBonusHelper.firstBonusApplies(info);

                BioScanPredictionEvent bioScanPredictionEvent = new BioScanPredictionEvent(
                        Instant.now(),
                        null,
                        info.getBodyName(),
                        info.getBodyId(),
                        info.getStarSystem(),
                        bonusApplies,
                        filtered,
                        BioScanPredictionEvent.PredictionKind.UPDATE);

                dispatchBioScanPredictionIfLive(bioScanPredictionEvent);
                return;
            }
        }

        // *** FIX: publish to BodyInfo BEFORE dispatching the event ***
        info.setPredictions(candidates);
        boolean bonusApplies = FirstBonusHelper.firstBonusApplies(info);

        BioScanPredictionEvent bioScanPredictionEvent = new BioScanPredictionEvent(
                Instant.now(),
                null,
                info.getBodyName(),
                info.getBodyId(),
                info.getStarSystem(),
                bonusApplies,
                candidates,
                BioScanPredictionEvent.PredictionKind.INITIAL);

        dispatchBioScanPredictionIfLive(bioScanPredictionEvent);
    }

    /**
     * During bulk journal rescan the overlay replays history into SQLite; synthetic prediction events must not
     * reach {@link LiveJournalMonitor} listeners (exobiology TTS, table rebuilds, etc.).
     */
    private static void dispatchBioScanPredictionIfLive(BioScanPredictionEvent event) {
        if (SystemCache.isBulkSystemWrite()) {
            return;
        }
        LiveJournalMonitor.getInstance(EliteDangerousOverlay.clientKey).dispatch(event);
    }

    private static String normalizeGenus(String s) {
        if (s == null) {
            return "";
        }

        String x = s.trim().toLowerCase();

        // Common genus plural/singular inconsistencies you will see in various sources
        if (x.equals("bacteria")) {
            return "bacterium";
        }
        if (x.equals("strata")) {
            return "stratum";
        }

        return x;
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private boolean isBeltOrRing(String bodyName) {
        if (bodyName == null) {
            return false;
        }
        String n = bodyName.toLowerCase(Locale.ROOT);
        return n.contains("belt cluster")
                || n.contains("ring")
                || n.contains("belt ");
    }

    private String chooseAtmoOrType(ScanEvent e) {
        if (e.getAtmosphere() != null && !e.getAtmosphere().isEmpty()) {
            return e.getAtmosphere();
        }
        if (e.getPlanetClass() != null && !e.getPlanetClass().isEmpty()) {
            return e.getPlanetClass();
        }
        if (e.getStarType() != null) {
            return e.getStarType();
        }
        return "";
    }

    private static int tempBodyKey(String bodyName) {
        if (bodyName == null) {
            return Integer.MIN_VALUE;
        }

        // Force negative so we never collide with real bodyIds (which are >= 0 in practice).
        int h = bodyName.trim().toLowerCase(Locale.ROOT).hashCode();
        return h | 0x80000000;
    }

    private BodyInfo getOrCreateBody(int bodyId, String bodyName) {
        BodyInfo info;

        if (bodyId >= 0) {
            // If we previously created a temp entry for this same body name, migrate it now.
            migrateTempBodyIfPresent(bodyId, bodyName);
            info = state.getOrCreateBody(bodyId);
        } else {
            int key = tempBodyKey(bodyName);
            info = state.getOrCreateBody(key);
        }

        applySystemClassifiersToBody(info);
        return info;
    }

    private void migrateTempBodyIfPresent(int realBodyId, String bodyName) {
        if (bodyName == null || bodyName.isBlank()) {
            return;
        }

        int tmpKey = tempBodyKey(bodyName);

        BodyInfo tmp = state.getBodies().get(tmpKey);
        if (tmp == null) {
            return;
        }

        BodyInfo real = state.getBodies().get(realBodyId);

        if (real == null) {
            // Move temp -> real
            state.getBodies().remove(tmpKey);
            tmp.setBodyId(realBodyId);
            state.getBodies().put(realBodyId, tmp);
            return;
        }

        // Real already exists: merge a few fields then drop temp
        // (Keep it minimal; merge only "additive" fields so we don't overwrite good data.)

        if (real.getBodyName() == null && tmp.getBodyName() != null) {
            real.setBodyName(tmp.getBodyName());
        }
        if (real.getStarSystem() == null && tmp.getStarSystem() != null) {
            real.setStarSystem(tmp.getStarSystem());
        }
        if (Double.isNaN(real.getDistanceLs()) && !Double.isNaN(tmp.getDistanceLs())) {
            real.setDistanceLs(tmp.getDistanceLs());
        }
        if (real.getGravityMS() == null && tmp.getGravityMS() != null) {
            real.setGravityMS(tmp.getGravityMS());
        }
        if (real.getSurfaceTempK() == null && tmp.getSurfaceTempK() != null) {
            real.setSurfaceTempK(tmp.getSurfaceTempK());
        }
        if (real.getSurfacePressure() == null && tmp.getSurfacePressure() != null) {
            real.setSurfacePressure(tmp.getSurfacePressure());
        }

        if (!real.hasBio() && tmp.hasBio()) {
            real.setHasBio(true);
        }
        if (!real.hasGeo() && tmp.hasGeo()) {
            real.setHasGeo(true);
        }
        if (!real.isLandable() && tmp.isLandable()) {
            real.setLandable(true);
        }

        if (real.getObservedGenusPrefixes() == null || real.getObservedGenusPrefixes().isEmpty()) {
            if (tmp.getObservedGenusPrefixes() != null && !tmp.getObservedGenusPrefixes().isEmpty()) {
                real.setObservedGenusPrefixes(new java.util.HashSet<>(tmp.getObservedGenusPrefixes()));
            }
        } else if (tmp.getObservedGenusPrefixes() != null) {
            for (String g : tmp.getObservedGenusPrefixes()) {
                real.addObservedGenus(g);
            }
        }

        if (tmp.getObservedBioDisplayNames() != null) {
            for (String n : tmp.getObservedBioDisplayNames()) {
                real.addObservedBioDisplayName(n);
            }
        }

        // If temp had predictions and real doesn't yet, copy them
        if ((real.getPredictions() == null || real.getPredictions().isEmpty())
                && tmp.getPredictions() != null
                && !tmp.getPredictions().isEmpty()) {
            real.setPredictions(tmp.getPredictions());
        }

        if (tmp.getPlanetClass() != null && !tmp.getPlanetClass().isBlank()
                && (real.getPlanetClass() == null || real.getPlanetClass().isBlank())) {
            real.setPlanetClass(tmp.getPlanetClass());
        }
        if (tmp.getAtmoOrType() != null && !tmp.getAtmoOrType().isBlank()
                && (real.getAtmoOrType() == null || real.getAtmoOrType().isBlank())) {
            real.setAtmoOrType(tmp.getAtmoOrType());
        }
        if ((real.getTerraformState() == null || real.getTerraformState().isBlank())
                && tmp.getTerraformState() != null && !tmp.getTerraformState().isBlank()) {
            real.setTerraformState(tmp.getTerraformState());
        }
        if (real.getMassEm() == null && tmp.getMassEm() != null) {
            real.setMassEm(tmp.getMassEm());
        }
        Long tmpCr = tmp.getValuableBodyExplorationCredits();
        Long realCr = real.getValuableBodyExplorationCredits();
        if (tmpCr != null && (realCr == null || tmpCr.longValue() > realCr.longValue())) {
            real.setValuableBodyExplorationCredits(tmpCr);
        }

        ExplorationBodyCredits.syncHighValueExplorationFromClassifiers(real);

        {
            int tr = tmp.getNumberOfBioSignals() != null ? tmp.getNumberOfBioSignals().intValue() : 0;
            int rr = real.getNumberOfBioSignals() != null ? real.getNumberOfBioSignals().intValue() : 0;
            if (tr > rr) {
                real.setNumberOfBioSignals(tr);
            }
        }

        state.getBodies().remove(tmpKey);
    }
    private void applyBioSignalCount(BodyInfo info, int count) {
        if (info == null) {
            return;
        }
        if (count <= 0) {
            return;
        }

        int existing = info.getNumberOfBioSignals();
        if (existing <= 0) {
            info.setNumberOfBioSignals(count);
            return;
        }

        // Keep the best/most complete value we’ve seen.
        info.setNumberOfBioSignals(Math.max(existing, count));
    }

}
