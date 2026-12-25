package org.dce.ed.util;

import java.time.Instant;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.dce.ed.state.BodyInfo;
import org.dce.ed.systemmap.MapViewProjection;

/**
 * Approximate in-system body positions from journal orbital elements and hierarchy,
 * for ship-centric distance ordering on the System tab.
 * <p>
 * Units: positions in metres; distances converted to light-seconds using {@link #LIGHT_SECOND_METRES}.
 */
public final class SystemOrbitGeometry {

    /** Elite "Ls" length in metres (one light-second). */
    public static final double LIGHT_SECOND_METRES = 299792458.0;

    /** Reference epoch when journal {@code OrbitalEpoch} is absent for bodies with explicit orbital periods. */
    private static final long DEFAULT_ORBIT_EPOCH_MILLIS = 946684800000L;

    private SystemOrbitGeometry() {
    }

    /**
     * Euclidean distance from {@code pointM} to each body's approximate centre (Ls).
     * Missing positions are omitted from the map.
     */
    public static Map<Integer, Double> distancesFromPointLs(Map<Integer, BodyInfo> bodies,
            double[] pointM) {
        Map<Integer, double[]> pos = bodyPositionsMetres(bodies, Instant.now());
        Map<Integer, Double> out = new HashMap<>();
        if (pointM == null || pointM.length < 3 || pos.isEmpty()) {
            return out;
        }
        for (Map.Entry<Integer, double[]> e : pos.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            double dx = e.getValue()[0] - pointM[0];
            double dy = e.getValue()[1] - pointM[1];
            double dz = e.getValue()[2] - pointM[2];
            double m = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (!Double.isFinite(m)) {
                continue;
            }
            out.put(e.getKey(), Double.valueOf(m / LIGHT_SECOND_METRES));
        }
        return out;
    }

    /**
     * Positions of body centres relative to an approximate system origin at the primary (body id 0 when present).
     * Uses {@link Instant#now()} — prefer {@link #bodyPositionsMetres(Map, Instant)} for tests or a fixed clock.
     */
    public static Map<Integer, double[]> bodyPositionsMetres(Map<Integer, BodyInfo> bodies) {
        return bodyPositionsMetres(bodies, Instant.now());
    }

    /**
     * Same as {@link #bodyPositionsMetres(Map)} but mean anomaly is evolved to {@code now} using journal period/epoch
     * when present.
     */
    public static Map<Integer, double[]> bodyPositionsMetres(Map<Integer, BodyInfo> bodies, Instant now) {
        return bodyPositionsMetres(bodies, now, false);
    }

    /**
     * @param freezeBarycentreStars when true, stars that orbit the system barycentre (parent {@code -1}) keep a fixed
     *        mean anomaly so orbit playback does not spin the wide-binary frame or its ring.
     */
    public static Map<Integer, double[]> bodyPositionsMetres(Map<Integer, BodyInfo> bodies, Instant now,
            boolean freezeBarycentreStars) {
        Map<Integer, double[]> memo = new HashMap<>();
        Set<Integer> visiting = new HashSet<>();
        if (bodies == null || bodies.isEmpty()) {
            return memo;
        }
        int maxDepth = bodies.size() + 32;
        Instant t = now != null ? now : Instant.now();
        boolean singleStarLayout = shouldApplySingleStarLayout(bodies);
        for (Integer id : bodies.keySet()) {
            if (id != null) {
                positionRecursive(id.intValue(), bodies, memo, visiting, t, freezeBarycentreStars,
                        singleStarLayout, 0, maxDepth);
            }
        }
        return memo;
    }


    /**
     * After map placement, snap each planet-binary barycentre to its members' centroid and place majors on the
     * mutual-orbit circle so dots match {@link #appendPlanetBinaryMutualOrbitRings}.
     */
    public static void alignPlanetBinaryGroupsOnMapPlane(Map<Integer, double[]> positions, Map<Integer, BodyInfo> bodies,
            Instant now, int p0, int p1, boolean freezeBarycentreStars) {
        if (positions == null || bodies == null) {
            return;
        }
        HashSet<Integer> nullParents = new HashSet<>();
        collectPlanetBinaryNullParentIds(bodies, nullParents);
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || isMoonSatelliteBody(e.getValue(), bodies)) {
                continue;
            }
            int resolved = resolveOrbitParentBodyId(e.getValue(), bodies, e.getKey().intValue());
            if (isPlanetBinaryBarycentreMapKey(resolved)) {
                nullParents.add(Integer.valueOf(journalNullIdFromPlanetBinaryBarycentreMapKey(resolved)));
            }
        }
        if (isHierarchicalTripleStarMap(bodies)) {
            int tripleNull = hierarchicalTripleStellarNullId(bodies);
            if (tripleNull > 0) {
                nullParents.add(Integer.valueOf(tripleNull));
            }
        }
        int innerArrivalBary = innerArrivalStellarPairBarycentreBodyId(bodies);
        int primaryForAlign = primaryAnchorBodyMapKey(bodies);
        for (Integer nullIdObj : nullParents) {
            int nullId = nullIdObj.intValue();
            boolean tripleInnerNull = isHierarchicalTripleStarMap(bodies)
                    && hierarchicalTripleStellarNullId(bodies) == nullId;
            if (!isSharedNullBarycentreId(nullId, bodies) && !isPlanetBinaryNullParentId(nullId, bodies)
                    && !tripleInnerNull) {
                continue;
            }
            if (innerArrivalBary >= 0 && nullId == innerArrivalBary) {
                continue;
            }
            if (innerArrivalBary >= 0 && isCoOrbitMajorSharedNullHub(nullId, bodies)) {
                int host = planetBinaryBarycentreHierarchyParentMapKey(
                        planetBinaryBarycentreMapKey(nullId), bodies);
                if (host >= 0 && host != primaryForAlign) {
                    continue;
                }
            }
            if (isNestedStellarInnerNullOfOuterPair(nullId, bodies)) {
                /*
                 * Inner B+C at Null:3 is aligned inside {@link #alignHierarchicalOuterStellarNullPair}, but a later
                 * {@link #placeHierarchicalTripleStarCluster} pass shifts the hub and stars — re-seat on the mutual
                 * ring whenever this is the triple inner null (Eor Aowsy / live cache).
                 */
                boolean tripleInnerStellarNull = isHierarchicalTripleStarMap(bodies)
                        && hierarchicalTripleStellarNullId(bodies) == nullId;
                if (countStellarDirectNullMembers(nullId, bodies) < 2 || tripleInnerStellarNull) {
                    alignSinglePlanetBinaryNullGroup(positions, bodies, nullId, now, p0, p1, freezeBarycentreStars,
                            true);
                }
                continue;
            }
            if (isNestedPlanetBinaryNullUnderOuterTrunk(nullId, bodies)) {
                continue;
            }
            if (isHierarchicalOuterStellarNullPair(nullId, bodies)) {
                alignHierarchicalOuterStellarNullPair(positions, bodies, nullId, now, p0, p1, freezeBarycentreStars);
                continue;
            }
            alignSinglePlanetBinaryNullGroup(positions, bodies, nullId, now, p0, p1, freezeBarycentreStars, true);
        }
    }

    /**
     * Re-seat bodies whose map-plane positions were computed before a parent moved (moons after binary alignment,
     * companion-branch majors after trunk layout).
     */
    public static void finalizeMapPlaneDependentPositions(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        if (positions == null || bodies == null) {
            return;
        }
        reseatMoonsOnResolvedHostPlanets(positions, bodies, now, p0, p1, freezeBarycentreStars);
        reseatInnerArrivalSubTreeOnMapPlane(positions, bodies, now, p0, p1, freezeBarycentreStars);
        reseatCompanionBranchCoOrbitHubsOnMapPlane(positions, bodies, now, p0, p1, freezeBarycentreStars);
        reseatCompanionBranchPlanetsOnMapPlane(positions, bodies, now, p0, p1, freezeBarycentreStars);
        reseatMoonsOnResolvedHostPlanets(positions, bodies, now, p0, p1, freezeBarycentreStars);
    }

    /**
     * Moons must be re-anchored on their resolved host ({@code AB 1 a} on {@code AB 1}, not a stale heliocentric dot).
     */
    private static void reseatMoonsOnResolvedHostPlanets(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        Instant t = now != null ? now : Instant.now();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo child = e.getValue();
            if (!isMoonSatelliteBody(child, bodies)) {
                continue;
            }
            int mapId = e.getKey().intValue();
            int journalNull = journalNullIdFromRefs(child);
            if (journalNull > 0 && isBinaryMoonPartnerAtJournalNull(child, journalNull, bodies)) {
                continue;
            }
            int parentId = resolveOrbitParentBodyId(child, bodies, mapId);
            double[] parentPos = resolveParentWorldMetres(parentId, bodies, positions);
            if (parentPos == null) {
                continue;
            }
            double[] moonPos = positions.get(e.getKey());
            if (moonPos != null && moonPos.length > Math.max(p0, p1)) {
                double sepBefore = Math.hypot(
                        worldAxisMetres(moonPos, p0) - worldAxisMetres(parentPos, p0),
                        worldAxisMetres(moonPos, p1) - worldAxisMetres(parentPos, p1));
                if (sepBefore < 25.0 * LIGHT_SECOND_METRES) {
                    continue;
                }
            }
            double[] rel = mapPlaneOffsetMetres(child, mapId, bodies, parentId, t, p0, p1, freezeBarycentreStars);
            positions.put(e.getKey(), combineParentAndRelativeOffset(parentPos, rel, p0, p1));
        }
    }

    private static int coOrbitMajorHostStarFromBranchDesignation(int nullId, Map<Integer, BodyInfo> bodies) {
        if (nullId <= 0 || bodies == null) {
            return -1;
        }
        String branch = null;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getValue() == null || !isCoOrbitMajorBodyAtNull(e.getValue(), nullId, bodies)) {
                continue;
            }
            String letter = designationBranchLetter(e.getValue());
            if (letter != null && letter.length() == 1 && !"A".equalsIgnoreCase(letter)) {
                branch = letter.toUpperCase(Locale.ROOT);
                break;
            }
        }
        if (branch == null) {
            return -1;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (!isMapStellarBody(b) && !isStellarBody(b)) {
                continue;
            }
            String starBranch = stellarBranchLetter(b);
            if (branch.equalsIgnoreCase(starBranch)) {
                return e.getKey().intValue();
            }
        }
        return -1;
    }

    private static double coOrbitHubDistanceLsFromHostStar(int nullId, int hostStarId, Map<Integer, BodyInfo> bodies) {
        BodyInfo host = bodies != null ? bodies.get(Integer.valueOf(hostStarId)) : null;
        double hostLs = host != null ? host.getDistanceLs() : Double.NaN;
        double meanLs = planetBinaryBarycentreDistanceLsFromStar(nullId, bodies);
        if (Double.isFinite(hostLs) && Double.isFinite(meanLs)) {
            return Math.max(1.0, Math.abs(meanLs - hostLs));
        }
        return meanLs;
    }

    /** Re-anchor Null:1 subtree and C subtree after later layout passes (inner-arrival wide binary). */
    private static void reseatInnerArrivalSubTreeOnMapPlane(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        if (innerArrivalStellarPairBarycentreBodyId(bodies) < 0) {
            return;
        }
        anchorInnerArrivalSubTreeOnMapPlane(positions, bodies, now, p0, p1, freezeBarycentreStars);
    }

    /** Co-orbit majors ({@code C 5}/{@code C 6} at Null:37}) on companion stars after trunk layout. */
    private static void reseatCompanionBranchCoOrbitHubsOnMapPlane(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        if (!isHierarchicalWideBinary(bodies)) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        Instant t = now != null ? now : Instant.now();
        HashSet<Integer> nullParents = new HashSet<>();
        collectPlanetBinaryNullParentIds(bodies, nullParents);
        for (Integer nullIdObj : nullParents) {
            int nullId = nullIdObj.intValue();
            if (!isCoOrbitMajorSharedNullHub(nullId, bodies)) {
                continue;
            }
            int bKey = planetBinaryBarycentreMapKey(nullId);
            int hostStar = planetBinaryBarycentreHierarchyParentMapKey(bKey, bodies);
            if (hostStar < 0 || hostStar == primaryId) {
                continue;
            }
            double[] starPos = resolveParentWorldMetres(hostStar, bodies, positions);
            if (starPos == null) {
                continue;
            }
            double distLs = coOrbitHubDistanceLsFromHostStar(nullId, hostStar, bodies);
            if (!Double.isFinite(distLs) || distLs <= 0.0) {
                continue;
            }
            BodyInfo angleSource = planetBinaryOuterOrbitalSource(nullId, bodies);
            if (angleSource == null) {
                angleSource = firstCoOrbitMajorAtJournalNull(nullId, bodies);
            }
            if (angleSource == null) {
                continue;
            }
            double[] rel = mapPlaneOffsetMetresAtHintLs(angleSource, distLs, t, p0, p1, freezeBarycentreStars);
            double[] targetHub = combineParentAndRelativeOffset(starPos, rel, p0, p1);
            double[] hubNow = positions.get(Integer.valueOf(bKey));
            double[] ref = planetBinaryMemberCentroidWorldXY(nullId, bodies, positions, p0, p1);
            double refX = ref != null ? ref[0]
                    : (hubNow != null ? worldAxisMetres(hubNow, p0) : 0.0);
            double refY = ref != null ? ref[1]
                    : (hubNow != null ? worldAxisMetres(hubNow, p1) : 0.0);
            double dx = worldAxisMetres(targetHub, p0) - refX;
            double dy = worldAxisMetres(targetHub, p1) - refY;
            if (Math.hypot(dx, dy) >= LIGHT_SECOND_METRES * 0.05) {
                shiftPlanetBinaryNullGroupOnMapPlane(positions, bodies, nullId, dx, dy, p0, p1);
            }
            positions.put(Integer.valueOf(bKey), targetHub);
            BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
            if (scanRow != null && scanRow.isScanBarycentreRow()) {
                positions.put(Integer.valueOf(nullId), Arrays.copyOf(targetHub, targetHub.length));
            }
        }
    }

    /** Companion-branch majors ({@code C 1}) after outer trunk layout — anchor on resolved branch star. */
    private static void reseatCompanionBranchPlanetsOnMapPlane(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        if (!isHierarchicalWideBinary(bodies)) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        Instant t = now != null ? now : Instant.now();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo child = e.getValue();
            if (child.isScanBarycentreRow() || isMapStellarBody(child)
                    || isMoonSatelliteBody(child, bodies)) {
                continue;
            }
            int mapId = e.getKey().intValue();
            if (primaryId >= 0 && isWideBinaryPrimaryBranchBody(mapId, primaryId, bodies)) {
                continue;
            }
            int parentId = resolveOrbitParentBodyId(child, bodies, mapId);
            BodyInfo parent = bodies.get(Integer.valueOf(parentId));
            if (parentId < 0 || parent == null || !isMapStellarBody(parent) || parentId == primaryId) {
                continue;
            }
            double[] parentPos = resolveParentWorldMetres(parentId, bodies, positions);
            if (parentPos == null) {
                continue;
            }
            double[] rel = mapPlaneOffsetMetres(child, mapId, bodies, parentId, t, p0, p1, freezeBarycentreStars);
            positions.put(e.getKey(), combineParentAndRelativeOffset(parentPos, rel, p0, p1));
        }
    }

    /**
     * Outer {@code ScanBaryCentre} Null hosting a nested inner hub in hierarchical wide-binary systems
     * (e.g. {@code Null:2} for inner {@code Null:3} or planet-binary {@code Null:49}).
     */
    private static int hierarchicalOuterNullForNestedHub(int innerNullId, Map<Integer, BodyInfo> bodies) {
        if (!isHierarchicalWideBinary(bodies) || innerNullId <= 0) {
            return -1;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int outerNullId = e.getKey().intValue();
            if (outerNullId == innerNullId || !isHierarchicalOuterStellarNullPair(outerNullId, bodies)) {
                continue;
            }
            if (nestedStellarInnerNullIds(outerNullId, bodies).contains(Integer.valueOf(innerNullId))
                    || nestedPlanetBinaryNullIdsUnderOuterTrunk(outerNullId, bodies)
                            .contains(Integer.valueOf(innerNullId))) {
                return outerNullId;
            }
        }
        return -1;
    }

    /** Inner Null (e.g. 3) already aligned inside {@link #alignHierarchicalOuterStellarNullPair}. */
    private static boolean isNestedStellarInnerNullOfOuterPair(int innerNullId, Map<Integer, BodyInfo> bodies) {
        return remembered(bodies, new Question("isNestedStellarInnerNullOfOuterPair", null, innerNullId),
                () -> Boolean.valueOf(computeIsNestedStellarInnerNullOfOuterPair(innerNullId, bodies))).booleanValue();
    }

    private static boolean computeIsNestedStellarInnerNullOfOuterPair(int innerNullId, Map<Integer, BodyInfo> bodies) {
        if (!isHierarchicalWideBinary(bodies) || innerNullId <= 0) {
            return false;
        }
        HashSet<Integer> outerCandidates = new HashSet<>();
        for (BodyInfo b : bodies.values()) {
            if (b == null || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            int ip = b.getImmediateParentBodyId();
            if (isPlanetBinaryNullParentRef(ip, bodies)) {
                outerCandidates.add(Integer.valueOf(ip));
            }
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && e.getValue().isScanBarycentreRow()) {
                outerCandidates.add(e.getKey());
            }
        }
        for (Integer outerIdObj : outerCandidates) {
            int outerId = outerIdObj.intValue();
            if (outerId == innerNullId) {
                continue;
            }
            if (isHierarchicalOuterStellarNullPair(outerId, bodies)
                    && nestedStellarInnerNullIds(outerId, bodies).contains(Integer.valueOf(innerNullId))) {
                return true;
            }
        }
        return false;
    }

    /**
     * True-scale map: place each planet-binary {@code Null:N} map key at its members' centroid without moving majors
     * onto a display mutual circle (journal Kepler positions stay intact).
     */
    public static void snapPlanetBinaryBarycentreCentroidsOnMapPlane(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies, int p0, int p1) {
        if (positions == null || bodies == null) {
            return;
        }
        HashSet<Integer> nullParents = new HashSet<>();
        collectPlanetBinaryNullParentIds(bodies, nullParents);
        for (Integer nullIdObj : nullParents) {
            int nullId = nullIdObj.intValue();
            if (!isPlanetBinaryNullParentId(nullId, bodies) || isHierarchicalWideBinary(bodies)) {
                continue;
            }
            alignSinglePlanetBinaryNullGroup(positions, bodies, nullId, Instant.now(), p0, p1, false, true, false);
        }
    }

    /** One Null group: majors on the mutual-orbit circle; optionally snap barycentre to member centroid first. */
    private static void alignSinglePlanetBinaryNullGroup(Map<Integer, double[]> positions, Map<Integer, BodyInfo> bodies,
            int nullId, Instant now, int p0, int p1, boolean freezeBarycentreStars, boolean snapBarycentreToCentroid) {
        alignSinglePlanetBinaryNullGroup(positions, bodies, nullId, now, p0, p1, freezeBarycentreStars,
                snapBarycentreToCentroid, true);
    }

    private static void alignSinglePlanetBinaryNullGroup(Map<Integer, double[]> positions, Map<Integer, BodyInfo> bodies,
            int nullId, Instant now, int p0, int p1, boolean freezeBarycentreStars, boolean snapBarycentreToCentroid,
            boolean repositionMembersOnMutualRing) {
        int bKey = planetBinaryBarycentreMapKey(nullId);
        boolean tripleStellarNull = isHierarchicalTripleStarMap(bodies)
                && hierarchicalTripleStellarNullId(bodies) == nullId;
        int needLen = Math.max(3, Math.max(p0, p1) + 1);
        double[] bary = positions.get(Integer.valueOf(bKey));
        boolean nestedPlanetPairLayout = isNestedPlanetBinaryNullUnderOuterTrunk(nullId, bodies);
        boolean binaryMoonPair = isBinaryMoonPairAtJournalNull(nullId, bodies);
        if (snapBarycentreToCentroid && !tripleStellarNull && !nestedPlanetPairLayout) {
            double[] centroid = planetBinaryMemberCentroidWorldXY(nullId, bodies, positions, p0, p1);
            if (centroid != null) {
                if (bary == null || bary.length < needLen) {
                    bary = new double[needLen];
                } else {
                    bary = Arrays.copyOf(bary, Math.max(needLen, bary.length));
                }
                bary[p0] = centroid[0];
                bary[p1] = centroid[1];
                positions.put(Integer.valueOf(bKey), bary);
                BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
                if (scanRow != null && scanRow.isScanBarycentreRow()) {
                    positions.put(Integer.valueOf(nullId), Arrays.copyOf(bary, bary.length));
                }
            }
        }
        if (!repositionMembersOnMutualRing) {
            return;
        }
        if (bary == null || bary.length < needLen) {
            bary = positions.get(Integer.valueOf(bKey));
            if (bary == null || bary.length < needLen) {
                return;
            }
        }
        if (binaryMoonPair && repositionMembersOnMutualRing) {
            double moonRadM = binaryMoonMutualOrbitRadiusMetres(nullId, bodies, positions, p0, p1);
            int placed = 0;
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                BodyInfo child = e.getValue();
                if (!isBinaryMoonNullGroupMember(child, nullId, bodies)) {
                    continue;
                }
                double theta = placed == 0 ? 0.0 : Math.PI;
                placed++;
                double[] rel = new double[] { 0.0, 0.0, 0.0 };
                rel[p0] = moonRadM * Math.cos(theta);
                rel[p1] = moonRadM * Math.sin(theta);
                positions.put(e.getKey(), combineParentAndRelativeOffset(bary, rel, p0, p1));
            }
            if (placed >= 2) {
                seatBinaryMoonBarycentreOnHostOrbit(positions, bodies, nullId, now, p0, p1, freezeBarycentreStars);
            }
            return;
        }
        boolean stellarMutualPairLayout = (isHierarchicalWideBinary(bodies)
                && isNestedStellarInnerNullOfOuterPair(nullId, bodies))
                || (isHierarchicalTripleStarMap(bodies)
                        && hierarchicalTripleStellarNullId(bodies) == nullId
                        && countTripleInnerStellarPairMembers(nullId, bodies) >= 2);
        boolean coOrbitPlanetPairLayout = isPlanetBinaryNullParentId(nullId, bodies)
                && !binaryMoonPair
                && !nestedPlanetPairLayout
                && !stellarMutualPairLayout;
        boolean mixedPlanetStellarCoOrbitLayout = isMixedPlanetStellarCoOrbitNull(nullId, bodies);
        double mutualOrbitRadM = Double.NaN;
        if (binaryMoonPair) {
            mutualOrbitRadM = binaryMoonMutualOrbitRadiusMetres(nullId, bodies, positions, p0, p1);
        } else if (nestedPlanetPairLayout || coOrbitPlanetPairLayout) {
            mutualOrbitRadM = nestedPlanetPairLayout
                    ? nestedPlanetBinaryMutualOrbitRadiusLs(nullId, bodies) * LIGHT_SECOND_METRES
                    : planetBinaryMutualOrbitRadiusLs(nullId, bodies) * LIGHT_SECOND_METRES;
        } else if (stellarMutualPairLayout) {
            if (countStellarDirectNullMembers(nullId, bodies) < 2
                    || (tripleStellarNull && isHierarchicalTripleStarMap(bodies))) {
                /* Cache-parented or wide-heliocentric B+C: use tight display mutual orbit, not journal spread. */
                mutualOrbitRadM = Math.max(STELLAR_SHARED_NULL_MUTUAL_ORBIT_MIN_LS * LIGHT_SECOND_METRES,
                        HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS * LIGHT_SECOND_METRES * 0.5);
            } else {
                mutualOrbitRadM = planetBinaryMutualOrbitRadiusLs(nullId, bodies) * LIGHT_SECOND_METRES;
            }
        }
        int stellarPlaced = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo child = e.getValue();
            if (isMoonSatelliteBody(child, bodies) && !isBinaryMoonNullGroupMember(child, nullId, bodies)) {
                continue;
            }
            int mapId = e.getKey().intValue();
            boolean nullMember = referencesJournalNull(child, nullId)
                    || (isStellarDirectNullMember(child, bodies)
                            && resolveOrbitParentBodyId(child, bodies, mapId) == bKey);
            if (!nullMember) {
                continue;
            }
            if (stellarMutualPairLayout && isStellarDirectNullMember(child, bodies)) {
                double theta = stellarPlaced == 0 ? 0.0 : Math.PI;
                stellarPlaced++;
                double[] rel = new double[] { 0.0, 0.0, 0.0 };
                rel[p0] = mutualOrbitRadM * Math.cos(theta);
                rel[p1] = mutualOrbitRadM * Math.sin(theta);
                positions.put(e.getKey(), combineParentAndRelativeOffset(bary, rel, p0, p1));
                continue;
            }
            if ((nestedPlanetPairLayout || coOrbitPlanetPairLayout || binaryMoonPair
                    || mixedPlanetStellarCoOrbitLayout)
                    && (!isStellarDirectNullMember(child, bodies) || mixedPlanetStellarCoOrbitLayout)) {
                double theta = stellarPlaced == 0 ? 0.0 : Math.PI;
                stellarPlaced++;
                double[] rel = new double[] { 0.0, 0.0, 0.0 };
                rel[p0] = mutualOrbitRadM * Math.cos(theta);
                rel[p1] = mutualOrbitRadM * Math.sin(theta);
                positions.put(e.getKey(), combineParentAndRelativeOffset(bary, rel, p0, p1));
                continue;
            }
            double[] rel = planetBinaryOffsetFromBarycentreMetres(child, mapId, bodies, nullId, now, p0, p1,
                    freezeBarycentreStars, null, bary);
            if (!isFiniteXYZ(rel)) {
                continue;
            }
            positions.put(e.getKey(), combineParentAndRelativeOffset(bary, rel, p0, p1));
        }
        if (binaryMoonPair && repositionMembersOnMutualRing) {
            seatBinaryMoonBarycentreOnHostOrbit(positions, bodies, nullId, now, p0, p1, freezeBarycentreStars);
        }
    }

    private static double binaryMoonMutualOrbitRadiusMetres(int journalNullId, Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> positions, int p0, int p1) {
        double minD = Double.POSITIVE_INFINITY;
        double maxD = Double.NEGATIVE_INFINITY;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (!isBinaryMoonNullGroupMember(b, journalNullId, bodies)) {
                continue;
            }
            double d = b.getDistanceLs();
            if (Double.isFinite(d)) {
                minD = Math.min(minD, d);
                maxD = Math.max(maxD, d);
            }
        }
        double radLs = Double.isFinite(minD) && Double.isFinite(maxD) ? Math.max(0.05, (maxD - minD) * 0.5) : 0.5;
        return Math.max(radLs, 0.25) * LIGHT_SECOND_METRES;
    }

    private static void seatBinaryMoonBarycentreOnHostOrbit(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int nullId,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        if (positions == null || bodies == null || !isBinaryMoonPairAtJournalNull(nullId, bodies)) {
            return;
        }
        int hostId = binaryMoonHostPlanetMapKey(nullId, bodies);
        int bKey = planetBinaryBarycentreMapKey(nullId);
        if (hostId < 0) {
            return;
        }
        double[] hostPos = positions.get(Integer.valueOf(hostId));
        double[] bary = positions.get(Integer.valueOf(bKey));
        if (hostPos == null || bary == null || hostPos.length <= Math.max(p0, p1)
                || bary.length <= Math.max(p0, p1)) {
            return;
        }
        BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
        double orbitLs = binaryMoonBarycentreOrbitRadiusLs(nullId, bodies);
        if (!Double.isFinite(orbitLs) || orbitLs <= 0.0) {
            return;
        }
        BodyInfo angleSource = scanRow != null ? scanRow : bodies.get(Integer.valueOf(hostId));
        double[] rel = mapPlaneOffsetMetresAtHintLs(angleSource, orbitLs, now, p0, p1, freezeBarycentreStars);
        double[] targetBary = combineParentAndRelativeOffset(hostPos, rel, p0, p1);
        double dx = worldAxisMetres(targetBary, p0) - worldAxisMetres(bary, p0);
        double dy = worldAxisMetres(targetBary, p1) - worldAxisMetres(bary, p1);
        if (!Double.isFinite(dx) || !Double.isFinite(dy)) {
            return;
        }
        shiftPlanetBinaryNullGroupOnMapPlane(positions, bodies, nullId, dx, dy, p0, p1);
    }

    /**
     * Hierarchical BCD trunk: outer Null (e.g. 2) is a stellar pair D vs inner Null:3 (B+C), not a mutual ring that
     * also includes distant BCD giants.
     */
    private static boolean orbitsJournalOrResolvedNull(int mapId, BodyInfo child, int nullId, int bKey,
            Map<Integer, BodyInfo> bodies) {
        if (child == null || bodies == null) {
            return false;
        }
        return child.getImmediateParentBodyId() == nullId
                || resolveOrbitParentBodyId(child, bodies, mapId) == bKey;
    }

    private static void alignHierarchicalOuterStellarNullPair(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int outerNullId,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        int bKey = planetBinaryBarycentreMapKey(outerNullId);
        int needLen = Math.max(3, Math.max(p0, p1) + 1);
        List<Integer> innerNullIds = nestedStellarInnerNullIds(outerNullId, bodies);
        double radLs = planetBinaryOuterStellarPairOrbitRadiusLs(outerNullId, bodies);
        double r = radLs * LIGHT_SECOND_METRES;
        double sx = 0.0;
        double sy = 0.0;
        int n = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            int mapId = e.getKey().intValue();
            if (isMoonSatelliteBody(b, bodies) || !orbitsJournalOrResolvedNull(mapId, b, outerNullId, bKey, bodies)) {
                continue;
            }
            if (!isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            double[] p = positions.get(e.getKey());
            if (p == null || p.length <= Math.max(p0, p1)) {
                continue;
            }
            sx += worldAxisMetres(p, p0);
            sy += worldAxisMetres(p, p1);
            n++;
        }
        for (Integer innerId : innerNullIds) {
            int ik = planetBinaryBarycentreMapKey(innerId.intValue());
            double[] p = positions.get(Integer.valueOf(ik));
            if (p == null || p.length <= Math.max(p0, p1)) {
                continue;
            }
            sx += worldAxisMetres(p, p0);
            sy += worldAxisMetres(p, p1);
            n++;
        }
        if (n < 1) {
            double[] centroid = planetBinaryMemberCentroidWorldXY(outerNullId, bodies, positions, p0, p1);
            if (centroid == null && !innerNullIds.isEmpty()) {
                int ik = planetBinaryBarycentreMapKey(innerNullIds.get(0).intValue());
                double[] innerBary = positions.get(Integer.valueOf(ik));
                if (innerBary != null && innerBary.length > Math.max(p0, p1)) {
                    sx = worldAxisMetres(innerBary, p0);
                    sy = worldAxisMetres(innerBary, p1);
                    n = 1;
                }
            }
            if (centroid != null) {
                sx = centroid[0];
                sy = centroid[1];
                n = 1;
            }
        }
        if (n < 1) {
            return;
        }
        double cx = sx / n;
        double cy = sy / n;
        double[] bary = positions.get(Integer.valueOf(bKey));
        if (bary == null || bary.length < needLen) {
            bary = new double[needLen];
        } else {
            bary = Arrays.copyOf(bary, Math.max(needLen, bary.length));
        }
        bary[p0] = cx;
        bary[p1] = cy;
        positions.put(Integer.valueOf(bKey), bary);
        int stellarPlaced = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo child = e.getValue();
            int mapId = e.getKey().intValue();
            if (isMoonSatelliteBody(child, bodies)
                    || !orbitsJournalOrResolvedNull(mapId, child, outerNullId, bKey, bodies)) {
                continue;
            }
            if (!isStellarDirectNullMember(child, bodies)) {
                continue;
            }
            double theta = stellarPlaced == 0 ? 0.0 : Math.PI;
            stellarPlaced++;
            double[] rel = new double[] { 0.0, 0.0, 0.0 };
            rel[p0] = r * Math.cos(theta);
            rel[p1] = r * Math.sin(theta);
            positions.put(e.getKey(), combineParentAndRelativeOffset(bary, rel, p0, p1));
        }
        for (Integer innerId : innerNullIds) {
            int ik = planetBinaryBarycentreMapKey(innerId.intValue());
            double[] rel = new double[] { 0.0, 0.0, 0.0 };
            rel[p0] = -r;
            rel[p1] = 0.0;
            positions.put(Integer.valueOf(ik), combineParentAndRelativeOffset(bary, rel, p0, p1));
            alignSinglePlanetBinaryNullGroup(positions, bodies, innerId.intValue(), now, p0, p1, freezeBarycentreStars,
                    false);
        }
        for (Integer pbNullId : nestedPlanetBinaryNullIdsUnderOuterTrunk(outerNullId, bodies)) {
            int nullId = pbNullId.intValue();
            int ik = planetBinaryBarycentreMapKey(nullId);
            double distLs = planetBinaryOuterStellarPairOrbitRadiusLs(outerNullId, bodies) * 0.42;
            distLs = Math.max(HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS, distLs);
            BodyInfo ref = firstPlanetBinarySibling(nullId, bodies);
            BodyInfo outer = planetBinaryOuterOrbitalSource(nullId, bodies);
            if (ref == null) {
                continue;
            }
            BodyInfo angleSource = outer != null ? outer : ref;
            double[] rel = mapPlaneOffsetMetresAtHintLs(angleSource, distLs, now, p0, p1,
                    freezeBarycentreStars);
            positions.put(Integer.valueOf(ik), combineParentAndRelativeOffset(bary, rel, p0, p1));
            alignSinglePlanetBinaryNullGroup(positions, bodies, nullId, now, p0, p1, freezeBarycentreStars, true);
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo child = e.getValue();
            int mapId = e.getKey().intValue();
            if (isMoonSatelliteBody(child, bodies)
                    || !orbitsJournalOrResolvedNull(mapId, child, outerNullId, bKey, bodies)) {
                continue;
            }
            if (isStellarDirectNullMember(child, bodies)) {
                continue;
            }
            double[] rel = planetBinaryOffsetFromBarycentreMetres(child, mapId, bodies, outerNullId, now, p0, p1,
                    freezeBarycentreStars, null, bary);
            if (!isFiniteXYZ(rel)) {
                continue;
            }
            positions.put(e.getKey(), combineParentAndRelativeOffset(bary, rel, p0, p1));
        }
    }

    private static double[] mapPlaneOffsetMetres(BodyInfo child, int mapBodyId, Map<Integer, BodyInfo> bodies,
            int parentMapId, Instant now, int p0, int p1, boolean freezeBarycentreStars) {
        double[] rest = pseudoOffsetMetres(child, mapBodyId, bodies, parentMapId);
        double hintLs = journalOrbitRadiusLsFromParent(child, parentMapId, bodies, mapBodyId);
        if (!Double.isFinite(hintLs) || hintLs <= 0.0) {
            double pm = Math.sqrt(rest[0] * rest[0] + rest[1] * rest[1] + rest[2] * rest[2]);
            hintLs = pm > 1.0 ? pm / LIGHT_SECOND_METRES : 1.0;
        }
        double r = hintLs * LIGHT_SECOND_METRES;
        double px = worldAxisMetres(rest, p0);
        double py = worldAxisMetres(rest, p1);
        double pm = Math.hypot(px, py);
        if (!(pm > 1.0)) {
            px = 1.0;
            py = 0.0;
            pm = 1.0;
        }
        double ux = px / pm;
        double uy = py / pm;
        double M = freezeBarycentreStars && isBarycentreOrbitingStar(child, bodies, mapBodyId)
                ? wrapToTwoPi(angleRad(child.getMeanAnomaly()))
                : evolvedMeanAnomalyRadians(child, now);
        double cosM = Math.cos(M);
        double sinM = Math.sin(M);
        double ox = (ux * cosM - uy * sinM) * r;
        double oy = (ux * sinM + uy * cosM) * r;
        double[] out = new double[] { 0.0, 0.0, 0.0 };
        out[p0] = ox;
        out[p1] = oy;
        return out;
    }

    /** {@code "1 a"}, {@code "1a"}, {@code "12 a"} → parent designation {@code "1"} / {@code "12"}; plain {@code "1"} → no match. */
    private static final Pattern MOON_DESIGNATION = Pattern.compile("^(\\d+)\\s*([A-Za-z])\\s*$");

    /**
     * Parsed trailing Elite designation ({@code B 3 a}, {@code B 3}) from a body name tail — avoids regex
     * catastrophic backtracking on long system names.
     */
    private static final class TrailingStarBodyMatch {
        final String branchLetter;
        final String majorIndex;
        final String moonSuffix;

        TrailingStarBodyMatch(String branchLetter, String majorIndex, String moonSuffix) {
            this.branchLetter = branchLetter;
            this.majorIndex = majorIndex;
            this.moonSuffix = moonSuffix;
        }
    }

    /**
     * Parse trailing Elite body designation ({@code … B 3 a}, {@code … B 3}). Rejects {@code BCD 2} (letter not
     * isolated). Equivalent to legacy {@code TRAILING_STAR_BODY_DESIGNATION} without regex stack overflow.
     */
    private static TrailingStarBodyMatch parseTrailingStarBodyDesignation(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        String moonSuffix = null;
        int end = s.length();
        int lastSpace = s.lastIndexOf(' ', end - 1);
        if (lastSpace > 0 && lastSpace < end - 1) {
            String tail = s.substring(lastSpace + 1, end);
            if (!tail.isEmpty() && tail.chars().allMatch(ch -> ch >= 'a' && ch <= 'z')) {
                moonSuffix = tail;
                end = lastSpace;
                s = s.substring(0, end).trim();
            }
        }
        lastSpace = s.lastIndexOf(' ');
        if (lastSpace <= 0 || lastSpace >= s.length() - 1) {
            return null;
        }
        String majorIndex = s.substring(lastSpace + 1).trim();
        if (majorIndex.isEmpty() || !majorIndex.chars().allMatch(Character::isDigit)) {
            return null;
        }
        String beforeMajor = s.substring(0, lastSpace).trim();
        if (beforeMajor.isEmpty()) {
            return null;
        }
        int letterPos = beforeMajor.length() - 1;
        char letterCh = beforeMajor.charAt(letterPos);
        if (!Character.isLetter(letterCh)) {
            return null;
        }
        if (letterPos > 0 && Character.isLetter(beforeMajor.charAt(letterPos - 1))) {
            return null;
        }
        return new TrailingStarBodyMatch(String.valueOf(letterCh), majorIndex, moonSuffix);
    }

    /** Whether a body name ends with an Elite branch designation ({@code … B 3}, {@code … B 3 a}). */
    public static boolean hasTrailingStarBodyDesignationInName(String name) {
        return name != null && !name.isBlank() && parseTrailingStarBodyDesignation(name.trim()) != null;
    }

    /** Whether a body name ends with a branch moon suffix ({@code … A 3 e}), not compact {@code 1 b}. */
    public static boolean hasTrailingStarBodyMoonSuffix(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        TrailingStarBodyMatch match = parseTrailingStarBodyDesignation(name.trim());
        return match != null && match.moonSuffix != null && !match.moonSuffix.isEmpty();
    }

    /** Map label for trailing Elite designation ({@code A 3}, {@code B 4 a}); {@code null} when absent. */
    public static String eliteTrailingBodyDesignationLabel(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        TrailingStarBodyMatch match = parseTrailingStarBodyDesignation(name.trim());
        if (match == null) {
            return null;
        }
        StringBuilder label = new StringBuilder();
        label.append(match.branchLetter.toUpperCase(Locale.ROOT));
        label.append(' ').append(match.majorIndex);
        if (match.moonSuffix != null && !match.moonSuffix.isEmpty()) {
            label.append(' ').append(match.moonSuffix);
        }
        return label.toString();
    }

    /**
     * Map label for multi-token Elite designations ({@code BCD 1}, {@code ABC 2 a}); {@code null} when absent or when a
     * single-letter branch designation ({@code A 3}) applies instead.
     */
    public static String multiTokenDesignationMapLabel(String name) {
        if (name == null || name.isBlank() || parseTrailingStarBodyDesignation(name.trim()) != null) {
            return null;
        }
        String s = name.trim();
        String moonSuffix = null;
        int end = s.length();
        int lastSpace = s.lastIndexOf(' ', end - 1);
        if (lastSpace > 0 && lastSpace < end - 1) {
            String tail = s.substring(lastSpace + 1, end);
            if (!tail.isEmpty() && tail.chars().allMatch(ch -> ch >= 'a' && ch <= 'z')) {
                moonSuffix = tail;
                end = lastSpace;
                s = s.substring(0, end).trim();
            }
        }
        String[] parts = s.split("\\s+");
        if (parts.length < 2) {
            return null;
        }
        String majorIndex = parts[parts.length - 1];
        if (majorIndex.isEmpty() || !majorIndex.chars().allMatch(Character::isDigit)) {
            return null;
        }
        String prefix = parts[parts.length - 2];
        if (prefix.length() <= 1) {
            return null;
        }
        StringBuilder label = new StringBuilder();
        label.append(prefix).append(' ').append(majorIndex);
        if (moonSuffix != null && !moonSuffix.isEmpty()) {
            label.append(' ').append(moonSuffix);
        }
        return label.toString();
    }

    /** Minimum X/Y separation from parent (m) before drawing a fallback circular orbit. */
    private static final double MIN_FALLBACK_ORBIT_RADIUS_METRES = 50.0;

    /**
     * Moons around planets (e.g. {@code A 2 a}): enforce at least this many screen pixels of orbit radius when
     * {@code scalePixelsPerMetre} is known so the stroke stays visible at subsystem-detail zoom despite a wide layout span.
     */
    public static final double MIN_MOON_ORBIT_SCREEN_RADIUS_PX = 5.5;

    /**
     * Hide oversized hierarchical / branch guide rings when the viewport span is smaller than this fraction of the
     * ring radius (Ls). Keeps Null:2 concentric rings from filling the B+C cluster when zoomed in.
     */
    public static final double LARGE_RING_HIDE_WHEN_VIEW_SPAN_FRAC_OF_RADIUS = 0.72;

    /** Guide rings smaller than this (Ls) are never culled by the detail-view filter. */
    public static final double RING_DETAIL_VIEW_MIN_RADIUS_LS = 200.0;

    /** Ramanujan's second approximation to an ellipse perimeter (m). */
    private static double keplerEllipsePerimeterMetres(double semiMajorM, double eccentricity) {
        double a = semiMajorM;
        if (!(a > 0.0) || !Double.isFinite(a)) {
            return 0.0;
        }
        double e = clamp(eccentricity, 0.0, 0.999999);
        double b = a * Math.sqrt(Math.max(1e-18, 1.0 - e * e));
        if (!Double.isFinite(b)) {
            return 0.0;
        }
        double h = (a - b) * (a - b) / ((a + b) * (a + b));
        double root = Math.sqrt(Math.max(0.0, 4.0 - 3.0 * h));
        return Math.PI * (a + b) * (1.0 + (3.0 * h) / (10.0 + root));
    }

    /**
     * Vertex count for a closed orbit so typical segment length on screen stays near {@code targetChordPx}.
     * Uses a low floor when the projected ring is only a few pixels around so zoomed-out maps stay light.
     * <p>
     * Also honours {@code legacyN} (zoom-based segment budget from the map panel) so wide true-scale layouts
     * where the global layout span dwarfs a single orbit still get smooth rings when the user zooms in — the
     * chord estimate alone can sit at {@code softMin} while the stroke is still tens of pixels across.
     */
    /**
     * Closed-orbit vertex budget from projected perimeter and map zoom (see {@link #orbitPolylinesWorldMetresXY}).
     */
    public static int orbitRingSegmentCountForScreen(double scalePxPerM, double perimeterMetres, int legacyN) {
        return segmentCountForScreenChord(scalePxPerM, perimeterMetres, legacyN);
    }

    private static int segmentCountForScreenChord(double scalePxPerM, double perimeterMetres, int legacyN) {
        if (!Double.isFinite(perimeterMetres) || perimeterMetres <= 0.0) {
            return legacyN;
        }
        if (!Double.isFinite(scalePxPerM) || scalePxPerM <= 0.0) {
            return legacyN;
        }
        double circPx = perimeterMetres * scalePxPerM;
        final double targetChordPx = 2.5;
        int n = (int) Math.ceil(circPx / targetChordPx);
        int softMin = circPx < 80.0 ? 32 : (circPx < 200.0 ? 48 : 64);
        int legacyCap = legacyN > 0 ? Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, legacyN) : 0;
        n = Math.max(legacyCap, Math.max(softMin, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, n)));
        return n;
    }

    /**
     * Closed orbit polylines in world metres (X/Y only) for the system map.
     * <p>
     * When {@link BodyInfo#getSemiMajorAxisM()} is set (journal Scan), uses the Kepler ellipse.
     * Otherwise draws a <strong>guide</strong> circle in the X/Y plane at the body's current projected
     * separation from its parent so orbits still appear when orbital elements were never persisted (cache / EDSM).
     *
     * @param segments number of straight segments per closed orbit when {@code scalePixelsPerMetre} is not finite
     *        (legacy path); otherwise ignored except as a rough fallback if chord-based count fails
     * @param scalePixelsPerMetre world (X/Y metres) to screen pixel scale at the map centre; when finite and
     *        positive, each orbit chooses a segment count so the inscribed polygon stays near a target chord length
     *        in pixels (more segments when zoomed in / large orbits on screen; fewer when zoomed out).
     */
    public static List<OrbitPolylineWorldXY> orbitPolylinesWorldMetresXY(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int segments) {
        return orbitPolylinesWorldMetresXY(bodies, bodyWorldPositions, segments, Double.NaN, 0, 1);
    }

    /** Upper clamp for per-orbit vertex count (must stay within {@link #orbitPolylinesWorldMetresXY} loop budget). */
    public static final int ORBIT_POLYLINE_SEGMENTS_HARD_MAX = 768;

    /** Synthetic map id for the wide-binary barycentre ring (never collides with journal body ids in {@code uniq}). */
    public static final int BINARY_BARYCENTRE_ORBIT_RING_BODY_ID = -2;

    /**
     * A vs B+C guide mutual-orbit ring ({@link #isHierarchicalTripleStarMap}) — centre between A and the inner
     * {@code ScanBaryCentre} hub, not a straight chord.
     */
    public static final int HIERARCHICAL_TRIPLE_STAR_TRUNK_POLYLINE_ID = -10_003;

    /**
     * Four-star A vs BCD: mutual ring between primary A and the closest companion (e.g. B at ~225 Ls) when outer
     * companions sit much farther out — distinct from {@link #BINARY_BARYCENTRE_ORBIT_RING_BODY_ID}.
     */
    public static final int HIERARCHICAL_INNER_STELLAR_PAIR_POLYLINE_ID = -10_004;

    /**
     * Synthetic map keys for planet–planet binary barycentres ({@code Parents:[{"Null":N},…]} with no body row
     * {@code N}). Key = {@code PLANET_BINARY_BARYCENTRE_MAP_KEY_BASE - journalNullId}.
     */
    public static final int PLANET_BINARY_BARYCENTRE_MAP_KEY_BASE = -50_000;

    /** Mutual orbit stroke around a planet-binary barycentre ({@link #appendPlanetBinaryMutualOrbitRings}). */
    public static final int PLANET_BINARY_MUTUAL_ORBIT_RING_ID_BASE = -51_000;

    /** Heliocentric orbit of the pair barycentre around the star ({@link #appendPlanetBinaryBarycentreRingsAtStar}). */
    public static final int PLANET_BINARY_OUTER_ORBIT_RING_ID_BASE = -52_000;

    /**
     * When the map view spans less than this (Ls, min plot axis), hide {@link #isPlanetBinaryOuterBarycentreOrbitRingBodyId}
     * strokes so zoomed-in binary pairs show the mutual ring only.
     */
    public static final double PLANET_BINARY_OUTER_RING_MAX_VISIBLE_LS = 48.0;

    /** Synthetic ids for {@link #appendSingleStarGuideRings} ({@code -4000 - roundLs}). */
    private static final int SINGLE_STAR_RING_ID_BASE = -4000;

    /** Cached wide-binary flatten chord from {@link #captureWideBinaryFlattenFrame}. */
    public static final class WideBinaryFlattenFrame {
        public final int primaryId;
        public final int companionId;
        public final double chordUx;
        public final double chordUy;
        public final double journalSepM;

        public WideBinaryFlattenFrame(int primaryId, int companionId, double chordUx, double chordUy,
                double journalSepM) {
            this.primaryId = primaryId;
            this.companionId = companionId;
            this.chordUx = chordUx;
            this.chordUy = chordUy;
            this.journalSepM = journalSepM;
        }
    }

    public static List<OrbitPolylineWorldXY> orbitPolylinesWorldMetresXY(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int segments,
            double scalePixelsPerMetre) {
        return orbitPolylinesWorldMetresXY(bodies, bodyWorldPositions, segments, scalePixelsPerMetre, 0, 1);
    }

    /**
     * @param proj0 first world axis index (0=x,1=y,2=z) for map “horizontal” coordinate
     * @param proj1 second world axis index for map “vertical” coordinate (must differ from {@code proj0})
     */
    public static List<OrbitPolylineWorldXY> orbitPolylinesWorldMetresXY(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int segments,
            double scalePixelsPerMetre,
            int proj0,
            int proj1) {
        return orbitPolylinesWorldMetresXY(bodies, bodyWorldPositions, segments, scalePixelsPerMetre, proj0, proj1,
                true);
    }

    public static List<OrbitPolylineWorldXY> orbitPolylinesWorldMetresXY(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int segments,
            double scalePixelsPerMetre,
            int proj0,
            int proj1,
            boolean includeBinaryBarycentreRing) {
        return orbitPolylinesWorldMetresXY(bodies, bodyWorldPositions, segments, scalePixelsPerMetre, proj0, proj1,
                includeBinaryBarycentreRing, null);
    }

    /**
     * @param resolvedParentsByBodyId when non-null (e.g. from {@link org.dce.ed.systemmap.SystemMapModel}), orbit
     *        strokes use these parents and do not apply the primary-star fallback for unresolved planets — keeps GUI
     *        rings aligned with the committed topology contract.
     */
    public static List<OrbitPolylineWorldXY> orbitPolylinesWorldMetresXY(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int segments,
            double scalePixelsPerMetre,
            int proj0,
            int proj1,
            boolean includeBinaryBarycentreRing,
            Map<Integer, Integer> resolvedParentsByBodyId) {
        return orbitPolylinesWorldMetresXY(bodies, bodyWorldPositions, segments, scalePixelsPerMetre, proj0, proj1,
                includeBinaryBarycentreRing, resolvedParentsByBodyId, null, 0, null);
    }

    public static List<OrbitPolylineWorldXY> orbitPolylinesWorldMetresXY(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int segments,
            double scalePixelsPerMetre,
            int proj0,
            int proj1,
            boolean includeBinaryBarycentreRing,
            Map<Integer, Integer> resolvedParentsByBodyId,
            Map<Integer, double[]> ringRadiusReferencePositions,
            int viewTiltDegrees) {
        return orbitPolylinesWorldMetresXY(bodies, bodyWorldPositions, segments, scalePixelsPerMetre, proj0, proj1,
                includeBinaryBarycentreRing, resolvedParentsByBodyId, ringRadiusReferencePositions, viewTiltDegrees,
                null);
    }

    /**
     * @param strokeEpoch when non-null, Kepler orbit strokes sample mean anomaly at this instant (playback sim time);
     *        otherwise {@link Instant#now()}.
     */
    public static List<OrbitPolylineWorldXY> orbitPolylinesWorldMetresXY(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int segments,
            double scalePixelsPerMetre,
            int proj0,
            int proj1,
            boolean includeBinaryBarycentreRing,
            Map<Integer, Integer> resolvedParentsByBodyId,
            Map<Integer, double[]> ringRadiusReferencePositions,
            int viewTiltDegrees,
            Instant strokeEpoch) {
        if (bodies == null || bodies.isEmpty() || bodyWorldPositions == null || bodyWorldPositions.isEmpty()) {
            return Collections.emptyList();
        }
        Instant strokeNow = strokeEpoch != null ? strokeEpoch : Instant.now();
        int viewTilt = MapViewProjection.clampViewTiltDegrees(viewTiltDegrees);
        int p0 = clampWorldAxisIndex(proj0);
        int p1 = clampWorldAxisIndex(proj1);
        if (p0 == p1) {
            p1 = p0 == 2 ? 1 : 2;
        }
        int legacyN = Math.max(12, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, segments));
        boolean useScreenChord = Double.isFinite(scalePixelsPerMetre) && scalePixelsPerMetre > 0.0;
        boolean useModelParents = resolvedParentsByBodyId != null && !resolvedParentsByBodyId.isEmpty();
        List<OrbitPolylineWorldXY> out = new ArrayList<>();
        Set<String> seenOrbitCurveKeys = new HashSet<>();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int bodyId = e.getKey().intValue();
            BodyInfo b = e.getValue();
            if (b.isScanBarycentreRow() || isPlanetaryRingMapBody(b)) {
                continue;
            }
            int binaryMoonNull = journalNullIdFromRefs(b);
            if (binaryMoonNull <= 0) {
                binaryMoonNull = inferBinaryMoonNullFromCoOrbitSibling(b, bodies);
            }
            if (binaryMoonNull > 0 && isBinaryMoonPartnerAtJournalNull(b, binaryMoonNull, bodies)) {
                continue;
            }
            if (isSameStarCoOrbitMajorPairMember(bodyId, bodies)) {
                continue;
            }
            int pId;
            if (useModelParents) {
                Integer rp = resolvedParentsByBodyId.get(Integer.valueOf(bodyId));
                pId = rp != null ? rp.intValue() : resolveOrbitParentBodyId(b, bodies, bodyId);
            } else {
                pId = resolveOrbitParentBodyId(b, bodies, bodyId);
                if (pId < 0 && !isMapStellarBody(b) && !isPlanetBinaryBarycentreMapKey(pId)) {
                    int primary = primaryAnchorBodyMapKey(bodies);
                    if (primary >= 0 && primary != bodyId) {
                        pId = primary;
                    }
                }
            }
            if (isMapStellarBody(b) && pId < 0 && countMapStellarBodies(bodies) >= 2) {
                continue;
            }
            if (!isMapStellarBody(b) && isPlanetBinaryBarycentreMapKey(pId)) {
                continue;
            }
            if (shouldSkipOwnOrbitStrokeForInnerArrivalWideBinary(bodyId, b, bodies, pId)) {
                continue;
            }
            double[] bodyPos = bodyWorldPositions.get(Integer.valueOf(bodyId));
            if (bodyPos == null || bodyPos.length < 2) {
                continue;
            }
            int needLen = Math.max(p0, p1) + 1;
            if (bodyPos.length < needLen) {
                continue;
            }

            final double[] parentPos;
            if (pId < 0) {
                if (isPlanetBinaryBarycentreMapKey(pId)) {
                    parentPos = resolveParentWorldMetres(pId, bodies, bodyWorldPositions);
                    if (parentPos == null || parentPos.length < needLen) {
                        continue;
                    }
                } else if (!isMapStellarBody(b)) {
                    continue;
                } else {
                    parentPos = new double[] { 0.0, 0.0, 0.0 };
                }
            } else {
                parentPos = resolveParentWorldMetres(pId, bodies, bodyWorldPositions);
                if (parentPos == null || parentPos.length < needLen) {
                    continue;
                }
            }

            Double aObj = b.getSemiMajorAxisM();
            boolean haveKepler = aObj != null
                    && aObj.doubleValue() > 0
                    && !Double.isNaN(aObj.doubleValue());
            if (haveKepler && shouldApplySingleStarLayout(bodies) && !isMapStellarBody(b)) {
                double ecc = (b.getEccentricity() != null && !Double.isNaN(b.getEccentricity()))
                        ? clamp(b.getEccentricity().doubleValue(), 0, 0.999999)
                        : 0.0;
                if (ecc > 0.75) {
                    haveKepler = false;
                }
            }
            int n;
            double fallbackRadMetres = Double.NaN;
            if (useScreenChord) {
                if (haveKepler) {
                    double a = aObj.doubleValue();
                    double ecc = (b.getEccentricity() != null && !Double.isNaN(b.getEccentricity()))
                            ? clamp(b.getEccentricity().doubleValue(), 0, 0.999999)
                            : 0.0;
                    double perimM = keplerEllipsePerimeterMetres(a, ecc);
                    n = segmentCountForScreenChord(scalePixelsPerMetre, perimM, legacyN);
                } else {
                    double[] radiusBodyPos = orbitRadiusBodyPosition(bodyWorldPositions, ringRadiusReferencePositions,
                            Integer.valueOf(bodyId));
                    double[] radiusParentPos = orbitRadiusParentPosition(bodyWorldPositions, ringRadiusReferencePositions,
                            pId, parentPos);
                    double rad = journalOrbitRadiusMetres(b, pId, bodies, bodyId,
                            radiusBodyPos != null ? radiusBodyPos : bodyPos,
                            radiusParentPos != null ? radiusParentPos : parentPos, p0, p1);
                    if (!Double.isFinite(rad) || rad < MIN_FALLBACK_ORBIT_RADIUS_METRES) {
                        continue;
                    }
                    fallbackRadMetres = rad;
                    double perimM = Math.PI * 2.0 * rad;
                    n = segmentCountForScreenChord(scalePixelsPerMetre, perimM, legacyN);
                }
            } else {
                n = legacyN;
            }
            n = Math.max(48, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, n));

            double[] wx = null;
            double[] wy = null;
            boolean estimatedOrbit = !haveKepler;

            if (haveKepler) {
                wx = new double[n];
                wy = new double[n];
                boolean keplerOk = true;
                for (int i = 0; i < n; i++) {
                    double M = (Math.PI * 2.0 * i) / n;
                    double[] rel = mapStrokeKeplerDisplacementMetres(b, pId, bodies, bodyId, M, strokeNow, p0, p1,
                            parentPos, bodyWorldPositions, viewTilt, true);
                    if (rel == null || rel.length < (viewTilt > 0 ? 3 : needLen)) {
                        keplerOk = false;
                        break;
                    }
                    assignMapViewVertex(wx, wy, i, parentPos, rel, p0, p1, viewTilt);
                }
                if (!keplerOk) {
                    wx = null;
                    wy = null;
                } else if (!isMapStellarBody(b) && pId >= 0
                        && !isTrueScaleBranchStarPlanetStroke(b, pId, bodies)
                        && !trueScalePlanetKeplerStrokePlausible(b, pId, bodies, bodyId, parentPos, wx, wy,
                                bodyWorldPositions, p0, p1)) {
                    wx = null;
                    wy = null;
                    haveKepler = false;
                }
            }
            if (wx == null && haveKepler) {
                wx = new double[n];
                wy = new double[n];
                boolean keplerOk = true;
                for (int i = 0; i < n; i++) {
                    double M = (Math.PI * 2.0 * i) / n;
                    double[] rel = mapStrokeKeplerDisplacementMetres(b, pId, bodies, bodyId, M, strokeNow, p0, p1,
                            parentPos, bodyWorldPositions, viewTilt, true);
                    if (rel == null || rel.length < (viewTilt > 0 ? 3 : needLen)) {
                        keplerOk = false;
                        break;
                    }
                    assignMapViewVertex(wx, wy, i, parentPos, rel, p0, p1, viewTilt);
                }
                if (!keplerOk) {
                    wx = null;
                    wy = null;
                } else if (!isTrueScaleBranchStarPlanetStroke(b, pId, bodies)
                        && !trueScalePlanetKeplerStrokePlausible(b, pId, bodies, bodyId, parentPos, wx, wy,
                                bodyWorldPositions, p0, p1)) {
                    wx = null;
                    wy = null;
                    haveKepler = false;
                } else {
                    estimatedOrbit = false;
                }
            }
            if (wx == null) {
                if (haveKepler) {
                    continue;
                }
                double[] radiusBodyPos = orbitRadiusBodyPosition(bodyWorldPositions, ringRadiusReferencePositions,
                        Integer.valueOf(bodyId));
                double[] radiusParentPos = orbitRadiusParentPosition(bodyWorldPositions, ringRadiusReferencePositions,
                        pId, parentPos);
                double rad = journalOrbitRadiusMetres(b, pId, bodies, bodyId,
                        radiusBodyPos != null ? radiusBodyPos : bodyPos,
                        radiusParentPos != null ? radiusParentPos : parentPos, p0, p1);
                if (!Double.isFinite(rad) || rad < MIN_FALLBACK_ORBIT_RADIUS_METRES) {
                    continue;
                }
                fallbackRadMetres = rad;
                estimatedOrbit = bodyLayoutDataIsEstimated(b, bodyId, bodies);
                if (useScreenChord) {
                    int circleN = segmentCountForScreenChord(scalePixelsPerMetre, Math.PI * 2.0 * rad, legacyN);
                    circleN = Math.max(12, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, circleN));
                    if (circleN != n) {
                        n = circleN;
                    }
                }
                wx = new double[n];
                wy = new double[n];
                fillMapPlaneCircleVertices(wx, wy, parentPos, rad, p0, p1, viewTilt);
            }

            if (wx != null) {
                String curveKey = orbitCurveShapeKey(pId, bodyId, b, bodies, haveKepler, fallbackRadMetres);
                if (curveKey != null && !seenOrbitCurveKeys.add(curveKey)) {
                    continue;
                }
                out.add(new OrbitPolylineWorldXY(bodyId, wx, wy, estimatedOrbit));
            }
        }
        List<OrbitPolylineWorldXY> geomUnique = dedupeOrbitPolylinesUntilStable(out);
        Map<Integer, OrbitPolylineWorldXY> uniq = new LinkedHashMap<>();
        for (OrbitPolylineWorldXY p : geomUnique) {
            uniq.put(Integer.valueOf(p.bodyId), p);
        }
        List<OrbitPolylineWorldXY> merged = new ArrayList<>(uniq.values());
        if (includeBinaryBarycentreRing) {
            appendBinaryBarycentreOrbitRing(merged, bodies, bodyWorldPositions, p0, p1, legacyN, useScreenChord,
                    scalePixelsPerMetre, viewTilt, true);
        }
        appendPlanetBinaryMutualOrbitRings(merged, bodies, bodyWorldPositions, p0, p1, legacyN, useScreenChord,
                scalePixelsPerMetre, viewTilt, true);
        appendSameStarCloseMajorPairRings(merged, bodies, bodyWorldPositions, p0, p1, legacyN, useScreenChord,
                scalePixelsPerMetre, viewTilt);
        appendBinaryMoonBarycentreRingsAtHostPlanets(merged, bodies, bodyWorldPositions, p0, p1, legacyN,
                useScreenChord, scalePixelsPerMetre, viewTilt);
        int primaryStar = primaryAnchorBodyMapKey(bodies);
        if (primaryStar >= 0) {
            appendPlanetBinaryBarycentreRingsAtStar(merged, bodies, bodyWorldPositions, primaryStar, p0, p1,
                    legacyN, useScreenChord, scalePixelsPerMetre, viewTilt);
        }
        if (isHierarchicalWideBinary(bodies)) {
            if (isHierarchicalTripleStarMap(bodies)) {
                appendHierarchicalTripleStarTrunk(merged, bodies, bodyWorldPositions, p0, p1, legacyN,
                        useScreenChord, scalePixelsPerMetre, viewTilt);
            } else if (innerArrivalStellarPairBarycentreBodyId(bodies) >= 0) {
                appendInnerArrivalWideBinaryOrbitRings(merged, bodies, bodyWorldPositions, p0, p1, legacyN,
                        useScreenChord, scalePixelsPerMetre, viewTilt);
            } else {
                appendHierarchicalSystemBarycentreRing(merged, bodies, bodyWorldPositions, p0, p1, legacyN,
                        useScreenChord, scalePixelsPerMetre, viewTilt);
                appendHierarchicalInnerPrimaryCompanionRing(merged, bodies, bodyWorldPositions, p0, p1,
                        legacyN, useScreenChord, scalePixelsPerMetre, viewTilt);
            }
        }
        merged = removeTrueScaleBarycentricGhostPlanetStrokes(merged, bodies, bodyWorldPositions,
                resolvedParentsByBodyId, useModelParents, p0, p1);
        merged = removeSyntheticConcentricBranchRings(merged);
        return dedupeOrbitPolylinesUntilStable(merged);
    }

    private static void assignMapViewVertex(double[] wx, double[] wy, int i, double[] parentPos, double[] rel,
            int p0, int p1, int viewTiltDeg) {
        if (viewTiltDeg <= 0) {
            wx[i] = worldAxisMetres(parentPos, p0) + worldAxisMetres(rel, p0);
            wy[i] = worldAxisMetres(parentPos, p1) + worldAxisMetres(rel, p1);
            return;
        }
        double[] view = MapViewProjection.projectSum(parentPos, rel, p0, p1, viewTiltDeg);
        wx[i] = view[0];
        wy[i] = view[1];
    }

    /**
     * Fills {@code wx}/{@code wy} with a closed ring in the map plane ({@code p0}×{@code p1}), then projects each
     * vertex through {@link MapViewProjection} so view tilt opens continuously from 0° (no separate geometry path).
     */
    private static void fillMapPlaneCircleVertices(double[] wx, double[] wy, double[] centerWorldMetres,
            double radiusM, int p0, int p1, int viewTiltDeg) {
        int n = wx.length;
        int a0 = clampWorldAxisIndex(p0);
        int a1 = clampWorldAxisIndex(p1);
        double x = worldAxisMetres(centerWorldMetres, 0);
        double y = worldAxisMetres(centerWorldMetres, 1);
        double z = centerWorldMetres.length >= 3 ? worldAxisMetres(centerWorldMetres, 2) : 0.0;
        for (int i = 0; i < n; i++) {
            double theta = (Math.PI * 2.0 * i) / n;
            double du = radiusM * Math.cos(theta);
            double dv = radiusM * Math.sin(theta);
            double px = x;
            double py = y;
            double pz = z;
            if (a0 == 0) {
                px += du;
            } else if (a0 == 1) {
                py += du;
            } else {
                pz += du;
            }
            if (a1 == 0) {
                px += dv;
            } else if (a1 == 1) {
                py += dv;
            } else {
                pz += dv;
            }
            double[] view = MapViewProjection.projectWorldComponents(px, py, pz, p0, p1, viewTiltDeg);
            wx[i] = view[0];
            wy[i] = view[1];
        }
    }

    /** Mutual wide-binary ring through two star anchors in 3D, then view projection (all tilts). */
    private static void fillCircleThroughTwoWorldAnchors(double[] wx, double[] wy, double[] anchorAWorld,
            double[] anchorBWorld, int p0, int p1, int viewTiltDeg) {
        int n = wx.length;
        double ax = worldAxisMetres(anchorAWorld, 0);
        double ay = worldAxisMetres(anchorAWorld, 1);
        double az = anchorAWorld.length >= 3 ? worldAxisMetres(anchorAWorld, 2) : 0.0;
        double bx = worldAxisMetres(anchorBWorld, 0);
        double by = worldAxisMetres(anchorBWorld, 1);
        double bz = anchorBWorld.length >= 3 ? worldAxisMetres(anchorBWorld, 2) : 0.0;
        double cx = (ax + bx) * 0.5;
        double cy = (ay + by) * 0.5;
        double cz = (az + bz) * 0.5;
        double dux = bx - ax;
        double duy = by - ay;
        double duz = bz - az;
        double duLen = Math.hypot(duz, Math.hypot(dux, duy));
        if (!(duLen > 1.0)) {
            fillMapPlaneCircleVertices(wx, wy, mapPlaneCentreToWorldMetres(cx, cy, p0, p1), 0.5, p0, p1,
                    viewTiltDeg);
            return;
        }
        dux /= duLen;
        duy /= duLen;
        duz /= duLen;
        int third = MapViewProjection.thirdAxisIndex(clampWorldAxisIndex(p0), clampWorldAxisIndex(p1));
        double tx = third == 0 ? 1.0 : 0.0;
        double ty = third == 1 ? 1.0 : 0.0;
        double tz = third == 2 ? 1.0 : 0.0;
        double vx = ty * duz - tz * duy;
        double vy = tz * dux - tx * duz;
        double vz = tx * duy - ty * dux;
        double vLen = Math.hypot(vz, Math.hypot(vx, vy));
        if (!(vLen > 1e-6)) {
            fillMapPlaneCircleVertices(wx, wy, mapPlaneCentreToWorldMetres(cx, cy, p0, p1), duLen * 0.5, p0, p1,
                    viewTiltDeg);
            return;
        }
        vx /= vLen;
        vy /= vLen;
        vz /= vLen;
        double radiusM = duLen * 0.5;
        for (int i = 0; i < n; i++) {
            double theta = (Math.PI * 2.0 * i) / n;
            double cosT = Math.cos(theta);
            double sinT = Math.sin(theta);
            double px = cx + radiusM * (cosT * dux + sinT * vx);
            double py = cy + radiusM * (cosT * duy + sinT * vy);
            double pz = cz + radiusM * (cosT * duz + sinT * vz);
            double[] view = MapViewProjection.projectWorldComponents(px, py, pz, p0, p1, viewTiltDeg);
            wx[i] = view[0];
            wy[i] = view[1];
        }
    }


    /**
     * True when journal distance / semi-major axis are missing so layout falls back to deterministic pseudo radii.
     */
    public static boolean bodyLayoutDataIsEstimated(BodyInfo b, int mapBodyId, Map<Integer, BodyInfo> bodies) {
        if (b == null) {
            return true;
        }
        int pId = bodies != null ? resolveOrbitParentBodyId(b, bodies, mapBodyId) : -1;
        double ls = journalOrbitRadiusLsFromParent(b, pId, bodies, mapBodyId);
        if (Double.isFinite(ls) && ls > 0.0) {
            return false;
        }
        double dist = b.getDistanceLs();
        if (Double.isFinite(dist) && dist > 0.0) {
            return false;
        }
        Double aObj = b.getSemiMajorAxisM();
        if (aObj != null && aObj.doubleValue() > 0.0 && Double.isFinite(aObj.doubleValue())) {
            return false;
        }
        if (bodies != null && !bodies.isEmpty()) {
            double cum = cumulativeSemiMajorAxisChainLs(bodies, mapBodyId);
            if (Double.isFinite(cum) && cum > 0.0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Wide / multi-star: one concentric set per branch star (A, B, …) for planets that orbit that star directly — not
     * moons (those keep per-parent rings in the generic loop).
     */

    /**
     * Concentric guide rings at each hierarchical {@code ScanBaryCentre} hub (Null:2/3/49) so BCD planets show what
     * orbits the subsystem barycentre when companion stars are excluded from {@link #isMapStellarBody}.
     */


    /**
     * Concentric rings at {@code starId}: one circle per direct child distance. Skips moons and deeper descendants so
     * sub-system views do not stack a giant ring at the star for every moon distance.
     */

    /**
     * When a planet/moon's parent is a branch star (A/B orbiting the barycentre), the concentric guide rings at that star
     * replaces a per-body circle in the generic loop.
     */
    public static int branchStarOrbitHubId(Map<Integer, BodyInfo> bodies, int parentMapId) {
        if (bodies == null || parentMapId < 0) {
            return -1;
        }
        BodyInfo parent = bodies.get(Integer.valueOf(parentMapId));
        if (parent == null) {
            return -1;
        }
        boolean branchStar = isMapStellarBody(parent)
                || (isHierarchicalWideBinary(bodies) && isStellarBody(parent));
        if (!branchStar) {
            return -1;
        }
        if (!orbitsWideBinarySystemBarycentre(parent, bodies, parentMapId)
                && !isHierarchicalWideBinary(bodies)) {
            return -1;
        }
        if (countMapStellarBodies(bodies) >= 2 || isHierarchicalWideBinary(bodies)) {
            return parentMapId;
        }
        if (countMapStellarBodies(bodies) == 1 && isSingleStarMap(bodies)) {
            int central = centralStarMapKey(bodies);
            return parentMapId == central ? central : -1;
        }
        return -1;
    }

    /**
     * Wide-binary: both stars orbit the barycentre (parent {@code -1}) but journal semi-major axes are
     * often tiny (metres) while {@link BodyInfo#getDistanceLs()} implies thousands of Ls separation. Draw one large
     * ring at the origin so the map links the two stellar clusters.
     */
    private static void appendBinaryBarycentreOrbitRing(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg,
            boolean trueScale) {
        if (out == null || bodies == null || bodies.isEmpty() || bodyWorldPositions == null) {
            return;
        }
        /*
         * Four-star hierarchies (A vs BCD): only A orbits Null:0. A heliocentric mutual ring through B/C at ~50k Ls
         * is the screenshot failure mode — never draw it.
         */
        if (isHierarchicalWideBinary(bodies)) {
            return;
        }
        List<Integer> baryStarIds = new ArrayList<>();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (!isMapStellarBody(e.getValue())) {
                continue;
            }
            if (!orbitsWideBinarySystemBarycentre(e.getValue(), bodies, id)) {
                continue;
            }
            baryStarIds.add(Integer.valueOf(id));
        }
        if (baryStarIds.size() < 2) {
            return;
        }

        double maxSepLs = 0.0;
        int primaryId = primaryAnchorBodyMapKey(bodies);
        int needLen = Math.max(p0, p1) + 1;
        List<double[]> baryStarProj = new ArrayList<>();
        for (Integer sid : baryStarIds) {
            BodyInfo b = bodies.get(sid);
            if (b == null) {
                continue;
            }
            double dLs = b.getDistanceLs();
            if (Double.isFinite(dLs)) {
                maxSepLs = Math.max(maxSepLs, dLs);
            }
            double[] pos = bodyWorldPositions.get(sid);
            if (pos == null || pos.length < needLen) {
                continue;
            }
            double rx = worldAxisMetres(pos, p0);
            double ry = worldAxisMetres(pos, p1);
            if (Double.isFinite(rx) && Double.isFinite(ry)) {
                baryStarProj.add(new double[] { rx, ry, sid.intValue() });
            }
        }
        BodyInfo primary = primaryId >= 0 ? bodies.get(Integer.valueOf(primaryId)) : null;
        for (Integer sid : baryStarIds) {
            if (sid.intValue() == primaryId) {
                continue;
            }
            BodyInfo companion = bodies.get(sid);
            if (primary == null || companion == null) {
                continue;
            }
            double dp = primary.getDistanceLs();
            double dc = companion.getDistanceLs();
            if (Double.isFinite(dp) && Double.isFinite(dc)) {
                maxSepLs = Math.max(maxSepLs, Math.abs(dc - dp));
            }
        }

        double cx = 0.0;
        double cy = 0.0;
        double radiusM = 0.0;
        double sepProjLs = Double.NaN;
        double distPrimaryLs = Double.NaN;
        double distCompanionLs = Double.NaN;
        boolean journalRadiusFallback = false;
        double[] ringAnchorAWorld = null;
        double[] ringAnchorBWorld = null;
        if (baryStarProj.size() == 2) {
            double ax = baryStarProj.get(0)[0];
            double ay = baryStarProj.get(0)[1];
            int idA = (int) baryStarProj.get(0)[2];
            double bx = baryStarProj.get(1)[0];
            double by = baryStarProj.get(1)[1];
            int idB = (int) baryStarProj.get(1)[2];
            if (primaryId >= 0 && idB == primaryId) {
                double tx = ax;
                double ty = ay;
                int ti = idA;
                ax = bx;
                ay = by;
                idA = idB;
                bx = tx;
                by = ty;
                idB = ti;
            }
            double sepProjM = Math.hypot(bx - ax, by - ay);
            sepProjLs = sepProjM / LIGHT_SECOND_METRES;
            /*
             * True scale: ring must match flattened / Kepler map-plane A–B chord (journal heliocentric radius with a
             * 3D mean centre parks companion B off the stroke — Coeus screenshot ~60–1700 Ls miss).
             */
            if (trueScale && sepProjM > LIGHT_SECOND_METRES) {
                cx = (ax + bx) * 0.5;
                cy = (ay + by) * 0.5;
                radiusM = sepProjM * 0.5;
            } else if (Double.isFinite(maxSepLs) && maxSepLs >= WIDE_BINARY_MIN_JOURNAL_SEP_LS) {
                double journalSepM = maxSepLs * LIGHT_SECOND_METRES;
                double journalHalfSepM = journalSepM * 0.5;
                radiusM = journalHalfSepM;
                journalRadiusFallback = true;
                double dux = bx - ax;
                double duy = by - ay;
                double duLen = Math.hypot(dux, duy);
                if (duLen > LIGHT_SECOND_METRES) {
                    cx = ax + (dux / duLen) * journalHalfSepM;
                    cy = ay + (duy / duLen) * journalHalfSepM;
                } else if (primaryId >= 0) {
                    double[] pPrim = bodyWorldPositions.get(Integer.valueOf(primaryId));
                    if (pPrim != null && pPrim.length >= Math.max(p0, p1) + 1) {
                        cx = worldAxisMetres(pPrim, p0) + journalHalfSepM;
                        cy = worldAxisMetres(pPrim, p1);
                    } else {
                        cx = journalHalfSepM;
                        cy = 0.0;
                    }
                } else {
                    cx = ax + journalHalfSepM;
                    cy = ay;
                }
            } else {
                cx = (ax + bx) * 0.5;
                cy = (ay + by) * 0.5;
                radiusM = sepProjM * 0.5;
                if (sepProjM < LIGHT_SECOND_METRES * 50.0 && Double.isFinite(maxSepLs) && maxSepLs > 50.0) {
                    double halfSepM = (maxSepLs * LIGHT_SECOND_METRES) * 0.5;
                    radiusM = halfSepM;
                    journalRadiusFallback = true;
                }
            }
            distPrimaryLs = Math.hypot(ax - cx, ay - cy) / LIGHT_SECOND_METRES;
            distCompanionLs = Math.hypot(bx - cx, by - cy) / LIGHT_SECOND_METRES;
            if (trueScale) {
                ringAnchorAWorld = bodyWorldPositions.get(Integer.valueOf(idA));
                ringAnchorBWorld = bodyWorldPositions.get(Integer.valueOf(idB));
            }
        } else if (!baryStarProj.isEmpty()) {
            double sumCx = 0.0;
            double sumCy = 0.0;
            for (double[] p : baryStarProj) {
                sumCx += p[0];
                sumCy += p[1];
            }
            cx = sumCx / baryStarProj.size();
            cy = sumCy / baryStarProj.size();
            for (double[] p : baryStarProj) {
                radiusM = Math.max(radiusM, Math.hypot(p[0] - cx, p[1] - cy));
            }
            if (Double.isFinite(maxSepLs) && maxSepLs > 50.0) {
                double halfSepM = (maxSepLs * LIGHT_SECOND_METRES) * 0.5;
                radiusM = Math.max(radiusM, halfSepM);
                journalRadiusFallback = true;
            }
        }
        if (!Double.isFinite(radiusM) || radiusM < MIN_FALLBACK_ORBIT_RADIUS_METRES) {
            return;
        }

        int n = legacyN;
        if (useScreenChord && Double.isFinite(scalePixelsPerMetre) && scalePixelsPerMetre > 0.0) {
            double perimM = Math.PI * 2.0 * radiusM;
            n = segmentCountForScreenChord(scalePixelsPerMetre, perimM, legacyN);
        }
        n = Math.max(12, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, n));

        double[] wx = new double[n];
        double[] wy = new double[n];
        int[] fadeAnchors;
        if (trueScale && ringAnchorAWorld != null && ringAnchorBWorld != null
                && isFiniteXYZ(ringAnchorAWorld) && isFiniteXYZ(ringAnchorBWorld)) {
            fillCircleThroughTwoWorldAnchors(wx, wy, ringAnchorAWorld, ringAnchorBWorld, p0, p1, viewTiltDeg);
            // fillCircleThroughTwoWorldAnchors parameterization: vertex 0 = anchor B, n/2 = anchor A.
            fadeAnchors = new int[] { 0, n / 2 };
        } else {
            double[] centerWorld = mapPlaneCentreToWorldMetres(cx, cy, p0, p1);
            fillMapPlaneCircleVertices(wx, wy, centerWorld, radiusM, p0, p1, viewTiltDeg);
            fadeAnchors = new int[baryStarProj.size()];
            for (int i = 0; i < baryStarProj.size(); i++) {
                double[] p = baryStarProj.get(i);
                fadeAnchors[i] = ringVertexIndexAtMapPlaneAngle(Math.atan2(p[1] - cy, p[0] - cx), n);
            }
            if (fadeAnchors.length == 0) {
                fadeAnchors = null;
            }
        }
        out.add(new OrbitPolylineWorldXY(BINARY_BARYCENTRE_ORBIT_RING_BODY_ID, wx, wy, false, fadeAnchors));
    }

    private static double[] meanWorldMetresForBodyIds(Map<Integer, double[]> bodyWorldPositions,
            List<Integer> bodyIds) {
        if (bodyWorldPositions == null || bodyIds == null || bodyIds.isEmpty()) {
            return null;
        }
        double sx = 0.0;
        double sy = 0.0;
        double sz = 0.0;
        int count = 0;
        for (Integer id : bodyIds) {
            if (id == null) {
                continue;
            }
            double[] p = bodyWorldPositions.get(id);
            if (p == null || p.length < 2) {
                continue;
            }
            sx += worldAxisMetres(p, 0);
            sy += worldAxisMetres(p, 1);
            sz += p.length >= 3 ? worldAxisMetres(p, 2) : 0.0;
            count++;
        }
        if (count == 0) {
            return null;
        }
        return new double[] { sx / count, sy / count, sz / count };
    }

    /**
     * Stable key for one logical closed orbit: same parent plus Kepler shape (inclination / nodes / periapsis matter
     * for the projected ellipse) or, for the circular fallback, parent plus radius. Multiple bodies can map to one
     * curve (co-orbital data, twin fallback circles), which would otherwise be stroked twice.
     */
    private static String orbitCurveShapeKey(int parentBodyId, int mapBodyId, BodyInfo b,
            Map<Integer, BodyInfo> bodies, boolean kepler, double fallbackRadiusM) {
        if (bodies != null && b != null && isMoonSatelliteBody(b, bodies)) {
            return "M:" + parentBodyId + ":" + mapBodyId;
        }
        if (kepler) {
            Double aObj = b.getSemiMajorAxisM();
            if (aObj == null || aObj.doubleValue() <= 0 || Double.isNaN(aObj.doubleValue())) {
                return null;
            }
            double a = aObj.doubleValue();
            double e = (b.getEccentricity() != null && !Double.isNaN(b.getEccentricity()))
                    ? clamp(b.getEccentricity().doubleValue(), 0, 0.999999)
                    : 0;
            long ak = Math.round(a / 1000.0);
            long ek = Math.round(e * 1_000_000.0);
            long inc = Math.round(angleRad(b.getOrbitalInclination()) * 1e9);
            long om = Math.round(angleRad(b.getAscendingNode()) * 1e9);
            long wp = Math.round(angleRad(b.getPeriapsis()) * 1e9);
            /*
             * Planets/moons keep per-body keys — identical FSS elements on co-orbital rows must not collapse to one
             * invisible stroke (common on true-scale maps).
             */
            if (bodies != null && b != null && !isMapStellarBody(b)) {
                return "K:" + parentBodyId + ":" + mapBodyId + ":" + ak + ":" + ek + ":" + inc + ":" + om + ":" + wp;
            }
            return "K:" + parentBodyId + ":" + ak + ":" + ek + ":" + inc + ":" + om + ":" + wp;
        }
        if (!Double.isFinite(fallbackRadiusM)) {
            return null;
        }
        long rkLs = Math.max(1L, Math.round(fallbackRadiusM / LIGHT_SECOND_METRES));
        return "C:" + parentBodyId + ":" + mapBodyId + ":" + rkLs;
    }

    /**
     * Drops curves that coincide in world X/Y (duplicate journal/cache rows with different ids draw as a double line).
     */
    private static List<OrbitPolylineWorldXY> dedupeNearlyIdenticalOrbits(List<OrbitPolylineWorldXY> in) {
        if (in.size() <= 1) {
            return in;
        }
        List<OrbitPolylineWorldXY> res = new ArrayList<>(in.size());
        for (OrbitPolylineWorldXY p : in) {
            boolean dup = false;
            for (OrbitPolylineWorldXY q : res) {
                if (!orbitPolylinesEligibleForDedupe(p, q)) {
                    continue;
                }
                if (orbitPolylinesCoincide(p, q)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                res.add(p);
            }
        }
        return res;
    }

    /**
     * Greedy dedupe is not transitive: A may differ enough from B, and B from C, while A and C coincide. Re-run
     * bidirectional dedupe until the list stabilizes so near-duplicate journal rows do not leave parallel strokes.
     */
    private static List<OrbitPolylineWorldXY> dedupeOrbitPolylinesUntilStable(List<OrbitPolylineWorldXY> in) {
        if (in == null || in.size() <= 1) {
            return in;
        }
        List<OrbitPolylineWorldXY> cur = in;
        for (int pass = 0; pass < 12; pass++) {
            List<OrbitPolylineWorldXY> next = dedupeNearlyIdenticalOrbitsBidirectional(new ArrayList<>(cur));
            if (next.size() == cur.size()) {
                return next;
            }
            cur = next;
        }
        return cur;
    }

    /**
     * Greedy dedupe is order-sensitive; a second pass on the reversed list catches pairs that only matched the
     * wrong survivor the first time through.
     */
    private static List<OrbitPolylineWorldXY> dedupeNearlyIdenticalOrbitsBidirectional(List<OrbitPolylineWorldXY> in) {
        List<OrbitPolylineWorldXY> forward = dedupeNearlyIdenticalOrbits(in);
        ArrayList<OrbitPolylineWorldXY> rev = new ArrayList<>(forward);
        Collections.reverse(rev);
        List<OrbitPolylineWorldXY> back = dedupeNearlyIdenticalOrbits(rev);
        Collections.reverse(back);
        return back;
    }

    /** Synthetic rings ({@code bodyId < 0}) only dedupe with the same synthetic id; real bodies only with themselves. */
    private static boolean orbitPolylinesEligibleForDedupe(OrbitPolylineWorldXY a, OrbitPolylineWorldXY b) {
        if (a == null || b == null) {
            return false;
        }
        return a.bodyId == b.bodyId;
    }

    /** True when two closed polylines trace the same curve (metres tolerance), including cyclic phase and winding. */
    private static boolean orbitPolylinesCoincide(OrbitPolylineWorldXY a, OrbitPolylineWorldXY b) {
        if (a.wx == null || b.wx == null || a.wy == null || b.wy == null) {
            return false;
        }
        if (a.wx.length < 3 || b.wx.length < 3) {
            return false;
        }
        final int m = 56;
        double[] ax = resampleClosedPolyline1D(a.wx, m);
        double[] ay = resampleClosedPolyline1D(a.wy, m);
        double[] bx = resampleClosedPolyline1D(b.wx, m);
        double[] by = resampleClosedPolyline1D(b.wy, m);
        double span = Math.max(orbitPolylineWorldBoundingSpan(a), orbitPolylineWorldBoundingSpan(b));
        /*
         * Duplicate journal / cache rows often differ slightly in elements while projecting to the same X/Y ring.
         * Greedy dedupe can still leave pairs offset by tens of km; use span-relative slack (plus a metre floor).
         */
        final double eps = Math.max(220_000.0, span * 5e-6);
        for (int shift = 0; shift < m; shift++) {
            if (resampledClosedShiftMatch(ax, ay, bx, by, shift, false, m, eps)) {
                return true;
            }
            if (resampledClosedShiftMatch(ax, ay, bx, by, shift, true, m, eps)) {
                return true;
            }
        }
        return false;
    }

    private static double[] resampleClosedPolyline1D(double[] v, int m) {
        int n = v.length;
        double[] out = new double[m];
        for (int k = 0; k < m; k++) {
            double t = (k + 0.5) / m * n;
            int i0 = (int) Math.floor(t);
            if (i0 >= n) {
                i0 = n - 1;
            }
            int i1 = (i0 + 1) % n;
            double f = t - Math.floor(t);
            out[k] = v[i0] * (1.0 - f) + v[i1] * f;
        }
        return out;
    }

    private static boolean resampledClosedShiftMatch(double[] ax, double[] ay, double[] bx, double[] by,
            int shift, boolean reverse, int m, double eps) {
        for (int i = 0; i < m; i++) {
            int j = reverse ? Math.floorMod(shift - i, m) : Math.floorMod(i + shift, m);
            if (Math.abs(ax[i] - bx[j]) > eps || Math.abs(ay[i] - by[j]) > eps) {
                return false;
            }
        }
        return true;
    }

    private static double orbitPolylineWorldBoundingSpan(OrbitPolylineWorldXY p) {
        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < p.wx.length; i++) {
            minX = Math.min(minX, p.wx[i]);
            maxX = Math.max(maxX, p.wx[i]);
            minY = Math.min(minY, p.wy[i]);
            maxY = Math.max(maxY, p.wy[i]);
        }
        return Math.max(1.0, Math.max(maxX - minX, maxY - minY));
    }

    /**
     * Resolves the parent's journal body id for map orbits and related UI (declared parent, moon name, or primary).
     * <p>
     * Prefer {@link #resolveOrbitParentBodyId(BodyInfo, Map, int)} with the body's <strong>map key</strong> when
     * {@link BodyInfo#getBodyId()} may still be {@code -1} (cache / EDSM rows).
     */
    public static int resolveOrbitParentBodyId(BodyInfo child, Map<Integer, BodyInfo> bodies) {
        return resolveOrbitParentBodyId(child, bodies, inferMapBodyId(child, bodies));
    }

    /**
     * @param mapBodyId key in {@code bodies} for {@code child} (journal id when known)
     */
    public static int resolveOrbitParentBodyId(BodyInfo child, Map<Integer, BodyInfo> bodies, int mapBodyId) {
        return remembered(bodies, new Question("resolveOrbitParentBodyId", child, mapBodyId),
                () -> Integer.valueOf(computeResolveOrbitParentBodyId(child, bodies, mapBodyId))).intValue();
    }

    private static int computeResolveOrbitParentBodyId(BodyInfo child, Map<Integer, BodyInfo> bodies, int mapBodyId) {
        return stabilizePrimaryBranchMajorParent(child, bodies, mapBodyId,
                resolveOrbitParentBodyIdImpl(child, bodies, mapBodyId));
    }

    /**
     * Parent map key for the hierarchy graph. Co-orbit majors normally hang under {@code Null:N} hubs; when map
     * resolution already places an {@code A n} body on star {@code A} (not companion {@code Null:3}), the tree
     * follows that resolved parent.
     */
    public static int hierarchyTreeParentKey(BodyInfo body, int mapBodyId, int resolvedMapParent,
            Map<Integer, BodyInfo> bodies) {
        if (body == null || bodies == null) {
            return resolvedMapParent;
        }
        int ip = body.getImmediateParentBodyId();
        if (ip > 0 && (isPlanetBinaryNullParentId(ip, bodies) || isSharedNullBarycentreId(ip, bodies))
                && !isMoonSatelliteBody(body, bodies)) {
            int hubKey = planetBinaryBarycentreMapKey(ip);
            if (resolvedMapParent >= 0 && resolvedMapParent != hubKey
                    && !isPlanetBinaryBarycentreMapKey(resolvedMapParent)) {
                String branch = designationBranchLetter(body);
                if (branch != null && branch.length() == 1) {
                    int branchStar = findBodyIdByDesignationTailMatch(bodies, branch, true);
                    if (resolvedMapParent == branchStar
                            && companionStellarNullHasNonMatchingBranch(ip, branch, bodies)) {
                        return resolvedMapParent;
                    }
                }
            }
            return hubKey;
        }
        return resolvedMapParent;
    }

    private static int resolveOrbitParentBodyIdImpl(BodyInfo child, Map<Integer, BodyInfo> bodies, int mapBodyId) {
        if (child == null || bodies == null || bodies.isEmpty()) {
            return -1;
        }
        int declared = child.getImmediateParentBodyId();
        /*
         * Moons (A 3 a, A 3 e, …) must orbit their gas-giant host even when journal/cache also lists a co-orbit
         * {@code Null:N} pair. Without this, they parent to the synthetic barycentre map key and drift onto the
         * companion star during wide-binary layout/playback.
         */
        int journalNull = journalNullIdFromRefs(child);
        if (journalNull <= 0) {
            journalNull = inferBinaryMoonNullFromCoOrbitSibling(child, bodies);
        }
        if (journalNull > 0 && hasEliteMoonDesignationSuffix(child)
                && isBinaryMoonPartnerAtJournalNull(child, journalNull, bodies)) {
            return planetBinaryBarycentreMapKey(journalNull);
        }
        int moonHostPlanet = resolveMoonHostPlanetParent(child, bodies, mapBodyId);
        if (moonHostPlanet >= 0) {
            return moonHostPlanet;
        }
        int coOrbitNull = journalNullIdFromRefs(child);
        if (coOrbitNull > 0 && !isMoonSatelliteBody(child, bodies) && !isPlanetaryRingMapBody(child)
                && referencesJournalNull(child, coOrbitNull)
                && isCoOrbitMajorSharedNullHub(coOrbitNull, bodies)) {
            return planetBinaryBarycentreMapKey(coOrbitNull);
        }
        /*
         * ScanBaryCentre rows (Null:N) before wide-binary companion override — inner stellar multiples (B+C at Null:3)
         * must not be flattened to the system barycentre.
         */
        if (declared >= 0 && bodies.containsKey(Integer.valueOf(declared))) {
            BodyInfo declaredParent = bodies.get(Integer.valueOf(declared));
            if (declaredParent != null && declaredParent.isScanBarycentreRow()) {
                if (isMoonSatelliteBody(child, bodies)) {
                    int moonHost = inferParentFromBinarySystemDesignation(child, bodies, mapBodyId);
                    if (moonHost < 0) {
                        String moonHostDesig = moonParentDesignationFromName(child);
                        if (moonHostDesig != null) {
                            moonHost = findBodyIdByDesignationTailMatch(bodies, moonHostDesig, true);
                        }
                    }
                    if (moonHost >= 0 && moonHost != mapBodyId) {
                        return moonHost;
                    }
                }
                int bypass = designationParentOverCompanionStellarNull(child, bodies, mapBodyId, declared);
                if (bypass >= 0) {
                    return bypass;
                }
                return planetBinaryBarycentreMapKey(declared);
            }
        }
        /*
         * Parents:[{"Null":N}] before wide-binary companion override — works even when ScanBaryCentre rows are not
         * in the cache yet (FSS still scanning).
         */
        if (declared > 0 && isPlanetBinaryNullParentRef(declared, bodies)) {
            return planetBinaryBarycentreMapKey(declared);
        }
        /*
         * Hierarchical companion branch stars (B/C/D) wrongly parented to the arrival star in live cache — including
         * when EDSM syncs planet class and {@link #isMapStellarBody} is false.
         */
        if (isHierarchicalWideBinary(bodies) && isStellarDirectNullMember(child, bodies)) {
            int primary = primaryAnchorBodyMapKey(bodies);
            if (primary >= 0 && mapBodyId != primary && (declared == primary || declared == 0)) {
                int innerNull = inferInnerClusterNullForHierarchicalStar(child, bodies, mapBodyId);
                if (innerNull > 0) {
                    return planetBinaryBarycentreMapKey(innerNull);
                }
            }
        }
        /*
         * Wide-binary companion stars must orbit the barycentre (parent -1), not the primary star. Cache rows often
         * declare parent = primary body id; the primary-anchor fallback would also attach B to A and spin the frame.
         */
        if (isMapStellarBody(child) && isWideBinaryCompanionStar(child, bodies, mapBodyId)) {
            return -1;
        }
        /*
         * Journal {@code Parents:[{"Null":0}]} — id {@code 0} is the barycentre sentinel for stars, not "orbit body
         * row 0". Must run before {@code bodies.containsKey(0)} or companion B is parented to star A when A uses id 0.
         */
        if (declared == 0) {
            if (isMapStellarBody(child)) {
                if (isPrimaryHostedNumberedStellarCompanionMap(bodies)) {
                    int companionId = primaryHostedNumberedStellarCompanionId(bodies);
                    if (companionId >= 0 && mapBodyId == companionId) {
                        return primaryAnchorBodyMapKey(bodies);
                    }
                }
                return -1;
            }
            int inferredNullAtZero = inferPlanetBinaryNullParentId(child, bodies, mapBodyId);
            if (inferredNullAtZero > 0) {
                return planetBinaryBarycentreMapKey(inferredNullAtZero);
            }
            if (bodies.containsKey(Integer.valueOf(0))) {
                return 0;
            }
            int primary = primaryAnchorBodyMapKey(bodies);
            if (primary >= 0 && primary != mapBodyId) {
                return primary;
            }
            return -1;
        }
        if (declared >= 0 && bodies.containsKey(Integer.valueOf(declared))) {
            if (isMapStellarBody(child) && countMapStellarBodies(bodies) >= 2) {
                BodyInfo declaredParent = bodies.get(Integer.valueOf(declared));
                if (declaredParent != null && isMapStellarBody(declaredParent)) {
                    if (isHierarchicalWideBinary(bodies)) {
                        int primary = primaryAnchorBodyMapKey(bodies);
                        if (mapBodyId == primary) {
                            return -1;
                        }
                        if (declared == primary) {
                            int innerNull = inferInnerClusterNullForHierarchicalStar(child, bodies, mapBodyId);
                            if (innerNull > 0) {
                                return planetBinaryBarycentreMapKey(innerNull);
                            }
                            if (isHierarchicalTripleStarMap(bodies)) {
                                int tripleNull = hierarchicalTripleStellarNullId(bodies);
                                if (tripleNull > 0
                                        && isHierarchicalTripleCompanionShiftBody(mapBodyId, tripleNull, bodies)) {
                                    return planetBinaryBarycentreMapKey(tripleNull);
                                }
                            }
                        }
                    } else if (!isPrimaryHostedNumberedStellarCompanionMap(bodies)) {
                        return -1;
                    }
                }
            }
            if (!isMapStellarBody(child) && !isPrimaryBranchMajorOnAnchorStar(child, bodies, declared)) {
                int inferredNull = inferPlanetBinaryNullParentId(child, bodies, mapBodyId);
                if (inferredNull > 0) {
                    return planetBinaryBarycentreMapKey(inferredNull);
                }
                int primary = primaryAnchorBodyMapKey(bodies);
                if (isHierarchicalWideBinary(bodies) && (declared == primary || declared == 0)) {
                    if (isHierarchicalTripleStarMap(bodies)) {
                        int tripleNull = hierarchicalTripleStellarNullId(bodies);
                        if (tripleNull > 0
                                && isHierarchicalTripleCompanionShiftBody(mapBodyId, tripleNull, bodies)) {
                            return planetBinaryBarycentreMapKey(tripleNull);
                        }
                    }
                    if (isStellarDirectNullMember(child, bodies)) {
                        int innerNull = inferInnerClusterNullForHierarchicalStar(child, bodies, mapBodyId);
                        if (innerNull > 0) {
                            return planetBinaryBarycentreMapKey(innerNull);
                        }
                    }
                    int fromSiblings = inferNullParentFromDesignationSiblings(child, bodies, mapBodyId);
                    if (fromSiblings > 0) {
                        return planetBinaryBarycentreMapKey(fromSiblings);
                    }
                }
            }
            /*
             * Live cache often parents moons to the companion branch star (e.g. A 3 a–f → star B). Designation
             * {@code A 3 a} must attach to gas giant A 3 so guide rings and map dots stay on the correct branch.
             */
            if (!isMapStellarBody(child) && isMoonSatelliteBody(child, bodies)) {
                BodyInfo declaredParent = bodies.get(Integer.valueOf(declared));
                if (declaredParent != null && isDeclaredStellarBranchParent(declaredParent, bodies)) {
                    int desigParent = inferParentFromBinarySystemDesignation(child, bodies, mapBodyId);
                    if (desigParent < 0) {
                        String moonHost = moonParentDesignationFromName(child);
                        if (moonHost != null) {
                            desigParent = findBodyIdByDesignationTailMatch(bodies, moonHost, true);
                        }
                    }
                    if (desigParent >= 0 && desigParent != mapBodyId && desigParent != declared) {
                        return desigParent;
                    }
                }
            }
            if (!isMapStellarBody(child)) {
                int desigParent = inferParentFromBinarySystemDesignation(child, bodies, mapBodyId);
                if (desigParent >= 0 && desigParent != mapBodyId && desigParent != declared) {
                    BodyInfo declaredParent = bodies.get(Integer.valueOf(declared));
                    if (declaredParent != null && shouldPreferDesignationParent(child, declaredParent, bodies)) {
                        return desigParent;
                    }
                }
            }
            return declared;
        }
        if (declared > 0 && isPlanetBinaryNullParentId(declared, bodies)) {
            return planetBinaryBarycentreMapKey(declared);
        }
        int fromSuffix = inferParentFromBinarySystemDesignation(child, bodies, mapBodyId);
        if (fromSuffix >= 0) {
            return fromSuffix;
        }
        String moonParentDesig = moonParentDesignationFromName(child);
        if (moonParentDesig != null) {
            int inferred = findBodyIdByDesignation(bodies, moonParentDesig);
            if (inferred >= 0) {
                return inferred;
            }
        }
        /*
         * Do not attach unresolved bodies to the arrival star in wide binaries — B-branch planets would stack on A
         * and branch guide rings/labels break. Designation parsing above is authoritative when present.
         */
        if (countMapStellarBodies(bodies) < 2) {
            int ip = child.getImmediateParentBodyId();
            if (ip > 0 && isPlanetBinaryNullParentId(ip, bodies)) {
                return planetBinaryBarycentreMapKey(ip);
            }
            int primary = primaryAnchorBodyMapKey(bodies);
            if (primary >= 0 && mapBodyId >= 0 && mapBodyId != primary) {
                return primary;
            }
        }
        if (isPrimaryHostedNumberedStellarCompanionMap(bodies)) {
            int companionId = primaryHostedNumberedStellarCompanionId(bodies);
            if (companionId >= 0 && mapBodyId == companionId && isMapStellarBody(child)) {
                return primaryAnchorBodyMapKey(bodies);
            }
        }
        return -1;
    }

    private static int inferMapBodyId(BodyInfo child, Map<Integer, BodyInfo> bodies) {
        if (child == null || bodies == null) {
            return -1;
        }
        int bid = child.getBodyId();
        if (bid >= 0 && bodies.containsKey(Integer.valueOf(bid))) {
            return bid;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() != null && e.getValue() == child) {
                return e.getKey().intValue();
            }
        }
        return -1;
    }

    /**
     * Map key for the map root: journal body {@code 0} when present, else lowest-id body with a star type,
     * else lowest non-negative map key (EDSM-only systems without id {@code 0}).
     */
    /** Count of bodies treated as real stars on the map (not Sudarsky-tagged gas giants). */
    public static int countMapStellarBodies(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || bodies.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (isMapStellarBody(b)) {
                n++;
            }
        }
        return n;
    }

    /**
     * Central star for single-star plan maps — works when FSS has not set {@link BodyInfo#getStarType()} yet but
     * the table row is still the primary (short name = system name, or 0 Ls).
     */
    public static int centralStarMapKey(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || bodies.isEmpty()) {
            return -1;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (isPrimaryStarBodyByName(e.getValue())) {
                return e.getKey().intValue();
            }
        }
        if (countMapStellarBodies(bodies) == 1) {
            return primaryAnchorBodyMapKey(bodies);
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (b.getDistanceLs() <= 1.0 && isStellarBody(b) && !hasPlanetarySurfaceOrAtmosphere(b)) {
                return e.getKey().intValue();
            }
        }
        return primaryAnchorBodyMapKey(bodies);
    }

    /** True when the map should use lone-star concentric rings and a {@code *} central marker. */
    public static boolean isSingleStarMap(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || bodies.isEmpty()) {
            return false;
        }
        if (countMapStellarBodies(bodies) != 1) {
            return false;
        }
        int central = centralStarMapKey(bodies);
        if (central < 0) {
            return false;
        }
        int orbiting = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (e.getKey().intValue() == central) {
                continue;
            }
            if (isMapStellarBody(e.getValue())) {
                continue;
            }
            double d = e.getValue().getDistanceLs();
            if (Double.isFinite(d) && d > 2.0) {
                orbiting++;
            }
        }
        return orbiting >= 1;
    }

    /**
     * Lone-star map layout (positions, rings, planet-binary strokes) when {@link #isSingleStarMap}
     * is false but the system still has one map star and a resolvable central body — e.g. belt-cluster rows counted
     * as a second stellar body, or FSS distances not yet above the 2 Ls threshold.
     */
    public static boolean shouldApplySingleStarLayout(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || bodies.isEmpty()) {
            return false;
        }
        if (isHierarchicalWideBinary(bodies)) {
            return false;
        }
        if (isPrimaryHostedNumberedStellarCompanionMap(bodies)) {
            return true;
        }
        if (isSingleStarMap(bodies)) {
            return true;
        }
        int central = centralStarMapKey(bodies);
        if (central < 0) {
            return false;
        }
        if (hasPlanetBinaryNullParentInSystem(bodies) && countMapStellarBodies(bodies) < 2) {
            return true;
        }
        return countMapStellarBodies(bodies) == 1;
    }

    /**
     * Arrival {@code *} (system-name primary) with a numbered stellar companion ({@code 1}, {@code 2}) parented to the
     * host — not a letter-branch wide binary ({@code A}/{@code B} around Null:0).
     */
    public static boolean isPrimaryHostedNumberedStellarCompanionMap(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || isHierarchicalWideBinary(bodies) || countMapStellarBodies(bodies) != 2) {
            return false;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        BodyInfo primary = primaryId >= 0 ? bodies.get(Integer.valueOf(primaryId)) : null;
        if (primary == null || !isPrimaryStarBodyByName(primary)) {
            return false;
        }
        if (stellarBodyDeclaredParentIsSystemBarycentre(primary)) {
            return false;
        }
        int companionId = primaryHostedNumberedStellarCompanionId(bodies);
        if (companionId < 0) {
            return false;
        }
        BodyInfo companion = bodies.get(Integer.valueOf(companionId));
        if (companion == null || !isNumberedStellarCompanionDesignation(companion)
                || isLetterBranchStellarCompanion(companion)) {
            return false;
        }
        /*
         * Live journal often lists numbered companions with Parents:[{"Null":0}] even though they orbit the arrival
         * star — letter-branch wide binaries (B, C, …) are excluded above; primary must not be Null:0-hosted.
         */
        int declaredParent = companion.getImmediateParentBodyId();
        return declaredParent == primaryId || declaredParent == 0 || declaredParent < 0;
    }

    /** Map key of the numbered companion star in a {@link #isPrimaryHostedNumberedStellarCompanionMap} system. */
    public static int primaryHostedNumberedStellarCompanionId(Map<Integer, BodyInfo> bodies) {
        if (bodies == null) {
            return -1;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (id == primaryId || !isMapStellarBody(e.getValue())) {
                continue;
            }
            return id;
        }
        return -1;
    }

    /** Map label for a numbered companion star ({@code 1}, {@code 2}); {@code null} when not applicable. */
    public static String numberedStellarCompanionMapLabel(BodyInfo star) {
        if (star == null || !isNumberedStellarCompanionDesignation(star)
                || isLetterBranchStellarCompanion(star)) {
            return null;
        }
        String sn = firstNonBlank(star.getShortName(), star.getBodyName());
        if (sn == null) {
            return null;
        }
        sn = sn.trim();
        if (sn.chars().allMatch(Character::isDigit)) {
            return sn;
        }
        int lastSpace = sn.lastIndexOf(' ');
        if (lastSpace > 0 && lastSpace < sn.length() - 1) {
            String tail = sn.substring(lastSpace + 1).trim();
            if (!tail.isEmpty() && tail.chars().allMatch(Character::isDigit)) {
                return tail;
            }
        }
        return null;
    }

    private static boolean stellarBodyDeclaredParentIsSystemBarycentre(BodyInfo star) {
        return star != null && star.getImmediateParentBodyId() == 0;
    }

    private static boolean isNumberedStellarCompanionDesignation(BodyInfo star) {
        if (star == null) {
            return false;
        }
        String sn = firstNonBlank(star.getShortName(), star.getBodyName());
        if (sn == null || sn.isBlank()) {
            return false;
        }
        sn = sn.trim();
        if (hasTrailingStarBodyDesignationInName(sn)) {
            return false;
        }
        if (sn.chars().allMatch(Character::isDigit)) {
            return true;
        }
        int lastSpace = sn.lastIndexOf(' ');
        if (lastSpace > 0 && lastSpace < sn.length() - 1) {
            String tail = sn.substring(lastSpace + 1).trim();
            return !tail.isEmpty() && tail.chars().allMatch(Character::isDigit);
        }
        return false;
    }

    /** Letter-branch companion ({@code B}, {@code C}) — wide-binary barycentre layout, not numbered host companion. */
    private static boolean isLetterBranchStellarCompanion(BodyInfo companion) {
        if (companion == null) {
            return false;
        }
        String branch = stellarBranchLetter(companion);
        if (branch != null && branch.length() == 1) {
            char c = branch.charAt(0);
            if (c >= 'B' && c <= 'Z') {
                return true;
            }
        }
        String sn = firstNonBlank(companion.getShortName(), companion.getBodyName());
        if (sn == null) {
            return false;
        }
        sn = sn.trim();
        if (sn.length() == 1) {
            char c = Character.toUpperCase(sn.charAt(0));
            return c >= 'B' && c <= 'Z';
        }
        return hasTrailingStarBodyDesignationInName(sn);
    }

    /** True when any journal {@code Null:N} planet-binary barycentre is present. */
    public static boolean hasPlanetBinaryNullParentInSystem(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || bodies.isEmpty()) {
            return false;
        }
        HashSet<Integer> nullParents = new HashSet<>();
        for (BodyInfo b : bodies.values()) {
            if (b == null || isMapStellarBody(b) || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            int ip = b.getImmediateParentBodyId();
            if (isPlanetBinaryNullParentRef(ip, bodies)) {
                nullParents.add(Integer.valueOf(ip));
            }
        }
        for (Integer nullId : nullParents) {
            if (isPlanetBinaryNullParentId(nullId.intValue(), bodies)) {
                return true;
            }
        }
        return false;
    }

    /** OBAFGKM… and brown-dwarf letters used in Elite spectral tables — not binary branch letters at distance. */
    private static boolean isSpectralTypeLetter(char c) {
        return c == 'O' || c == 'B' || c == 'A' || c == 'F' || c == 'G' || c == 'K' || c == 'M' || c == 'L'
                || c == 'T' || c == 'Y' || c == 'D';
    }

    /**
     * FSS/EDSM often copies spectral class into {@link BodyInfo#getAtmoOrType()} before {@link #getStarType()} is set.
     */
    private static boolean isSpectralClassAtmosphereOnly(BodyInfo b) {
        if (b == null || isStellarBody(b) || hasJournalPlanetClass(b)) {
            return false;
        }
        String atmo = firstNonBlank(b.getAtmosphere(), b.getAtmoOrType());
        if (atmo == null || atmo.isBlank()) {
            return false;
        }
        return isSpectralTypeLetter(Character.toUpperCase(atmo.trim().charAt(0)));
    }

    /** Same rule as System tab Body column {@code *} (short name equals system name). */
    public static boolean isPrimaryStarBodyByName(BodyInfo b) {
        if (b == null) {
            return false;
        }
        String shortName = b.getShortName();
        if (shortName != null && b.getStarSystem() != null && !b.getStarSystem().isBlank()
                && shortName.trim().equals(b.getStarSystem().trim())) {
            return true;
        }
        /*
         * Arrival star row often shows short name {@code M}/{@code K} (spectral class) instead of the system name
         * until a full FSS scan fills {@link BodyInfo#getStarType()}.
         */
        if (shortName != null && !hasJournalPlanetClass(b)) {
            String sn = shortName.trim();
            if (sn.length() == 1) {
                char c = Character.toUpperCase(sn.charAt(0));
                if (isSpectralTypeLetter(c)) {
                    double d = b.getDistanceLs();
                    if (Double.isFinite(d) && d <= 1.0) {
                        /*
                         * Letter-branch primary ({code … A} at 0 Ls) is a named star, not the arrival * alias.
                         * Spectral-only short names (M/K at arrival) use the system name without a branch suffix.
                         */
                        String full = firstNonBlank(b.getBodyName(), shortName);
                        if (full != null) {
                            String trimmed = full.trim();
                            String branchSuffix = " " + sn;
                            if (trimmed.length() >= branchSuffix.length()
                                    && trimmed.regionMatches(true, trimmed.length() - branchSuffix.length(),
                                            branchSuffix, 0, branchSuffix.length())) {
                                return false;
                            }
                        }
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static int primaryAnchorBodyMapKey(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || bodies.isEmpty()) {
            return 0;
        }
        BodyInfo atZero = bodies.get(Integer.valueOf(0));
        if (atZero != null && isMapStellarBody(atZero)) {
            return 0;
        }
        int bestStar = -1;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (isMapStellarBody(e.getValue())) {
                int id = e.getKey().intValue();
                if (id >= 0 && (bestStar < 0 || id < bestStar)) {
                    bestStar = id;
                }
            }
        }
        if (bestStar >= 0) {
            return bestStar;
        }
        int minKey = Integer.MAX_VALUE;
        for (Integer k : bodies.keySet()) {
            if (k == null) {
                continue;
            }
            int id = k.intValue();
            if (id >= 0 && id < minKey) {
                minKey = id;
            }
        }
        return minKey != Integer.MAX_VALUE ? minKey : 0;
    }

    /**
     * Stellar branch letter from an Elite body name ({@code A 3 e} → {@code A}, {@code BCD 2} → no single letter).
     */
    public static String designationBranchLetter(BodyInfo body) {
        String s = firstNonBlank(body != null ? body.getShortName() : null,
                body != null ? body.getBodyName() : null);
        if (s == null || s.isBlank()) {
            return null;
        }
        TrailingStarBodyMatch match = parseTrailingStarBodyDesignation(s);
        if (match == null || match.branchLetter == null) {
            return null;
        }
        return match.branchLetter.toUpperCase(Locale.ROOT);
    }

    /**
     * Primary anchor branch letter from multi-token inner-pair prefixes ({@code AB 1} → {@code A}) when the prefix
     * starts with the arrival star's letter in a hierarchical wide binary.
     */
    private static String innerPairPrimaryBranchLetter(BodyInfo child, Map<Integer, BodyInfo> bodies) {
        if (child == null || bodies == null || !isHierarchicalWideBinary(bodies)) {
            return null;
        }
        String prefix = multiTokenDesignationPrefix(child);
        if (prefix == null || prefix.length() < 2) {
            return null;
        }
        int primary = primaryAnchorBodyMapKey(bodies);
        if (primary < 0) {
            return null;
        }
        BodyInfo anchor = bodies.get(Integer.valueOf(primary));
        String anchorLetter = branchLetterOfStellarBody(anchor, bodies);
        if (anchorLetter == null && anchor != null) {
            anchorLetter = designationBranchLetter(anchor);
        }
        if (anchorLetter == null || prefix.length() < anchorLetter.length()) {
            return null;
        }
        if (!prefix.regionMatches(true, 0, anchorLetter, 0, anchorLetter.length())) {
            return null;
        }
        return anchorLetter.toUpperCase(Locale.ROOT);
    }

    /** Resolved single-letter branch for parenting/placement guards ({@code A 3}, {@code AB 1} → {@code A}). */
    private static String resolvedDesignationBranchLetter(BodyInfo child, Map<Integer, BodyInfo> bodies) {
        String branch = designationBranchLetter(child);
        if (branch != null && branch.length() == 1) {
            return branch.toUpperCase(Locale.ROOT);
        }
        return innerPairPrimaryBranchLetter(child, bodies);
    }

    /**
     * Declared parent is a branch star ({@code A}/{@code B}/…), including when live cache synced planet class onto
     * B/C/D and {@link #isMapStellarBody} is false.
     */
    private static boolean isDeclaredStellarBranchParent(BodyInfo declaredParent, Map<Integer, BodyInfo> bodies) {
        if (declaredParent == null) {
            return false;
        }
        if (isMapStellarBody(declaredParent)) {
            return true;
        }
        return bodies != null && isStellarDirectNullMember(declaredParent, bodies)
                && stellarBranchLetter(declaredParent) != null;
    }

    /**
     * True when cache/journal parents a body to a branch star that does not match its name prefix ({@code A 3} → C).
     */
    private static boolean isWrongBranchStellarParent(BodyInfo child, BodyInfo declaredParent,
            Map<Integer, BodyInfo> bodies) {
        if (child == null || declaredParent == null) {
            return false;
        }
        String bodyBranch = resolvedDesignationBranchLetter(child, bodies);
        if (bodyBranch == null) {
            return false;
        }
        String starBranch = branchLetterOfStellarBody(declaredParent, bodies);
        return starBranch != null && !bodyBranch.equalsIgnoreCase(starBranch);
    }

    /**
     * Prefer designation-inferred parent when cache parents an {@code A n} body to another branch's planet/star
     * ({@code A 3} → {@code BCD 2}) or to a companion stellar {@code Null:N} (B+C at Null:3).
     */
    private static boolean shouldPreferDesignationParent(BodyInfo child, BodyInfo declaredParent,
            Map<Integer, BodyInfo> bodies) {
        if (isWrongBranchStellarParent(child, declaredParent, bodies)) {
            return true;
        }
        String childBranch = resolvedDesignationBranchLetter(child, bodies);
        String parentBranch = resolvedDesignationBranchLetter(declaredParent, bodies);
        if (parentBranch == null) {
            parentBranch = designationBranchLetter(declaredParent);
        }
        return childBranch != null && parentBranch != null
                && !childBranch.equalsIgnoreCase(parentBranch);
    }

    /**
     * Live cache often parents primary-branch planets to the inner B+C {@code Null:3} row; they must stay on star A.
     */
    private static int designationParentOverCompanionStellarNull(BodyInfo child, Map<Integer, BodyInfo> bodies,
            int mapBodyId, int nullId) {
        if (child == null || bodies == null || isMapStellarBody(child)
                || isStellarDirectNullMember(child, bodies)) {
            return -1;
        }
        String branch = resolvedDesignationBranchLetter(child, bodies);
        if (branch == null || !hasStellarDirectMemberAtNull(nullId, bodies)) {
            return -1;
        }
        if (!companionStellarNullHasNonMatchingBranch(nullId, branch, bodies)) {
            return -1;
        }
        return inferParentFromBinarySystemDesignation(child, bodies, mapBodyId);
    }

    private static boolean companionStellarNullHasNonMatchingBranch(int nullId, String branch,
            Map<Integer, BodyInfo> bodies) {
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.getImmediateParentBodyId() != nullId) {
                continue;
            }
            if (!isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            String letter = stellarBranchLetter(b);
            if (letter != null && !branch.equalsIgnoreCase(letter)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code A 1}/{@code A 2} cache-parented to arrival star A must not be re-parented to companion {@code Null:3}
     * via {@link #inferPlanetBinaryNullParentId} (live Eor Aowsy cache).
     */
    private static boolean isPrimaryBranchMajorOnAnchorStar(BodyInfo child, Map<Integer, BodyInfo> bodies,
            int declared) {
        if (child == null || bodies == null || isMapStellarBody(child)
                || hasEliteMoonDesignationSuffix(child)) {
            return false;
        }
        int primary = primaryAnchorBodyMapKey(bodies);
        if (primary < 0 || declared != primary) {
            return false;
        }
        String branch = resolvedDesignationBranchLetter(child, bodies);
        if (branch == null) {
            return false;
        }
        BodyInfo anchor = bodies.get(Integer.valueOf(primary));
        String anchorLetter = anchor != null ? stellarBranchLetter(anchor) : null;
        return anchorLetter != null && branch.equalsIgnoreCase(anchorLetter);
    }

    /**
     * Final guard: {@code A n} majors must orbit star {@code A}, not companion nulls or system root ({@code -1}).
     */
    private static int stabilizePrimaryBranchMajorParent(BodyInfo child, Map<Integer, BodyInfo> bodies,
            int mapBodyId, int resolved) {
        if (child == null || bodies == null || isMapStellarBody(child)
                || hasEliteMoonDesignationSuffix(child)) {
            return resolved;
        }
        String branch = resolvedDesignationBranchLetter(child, bodies);
        if (branch == null) {
            return resolved;
        }
        int branchStar = findBodyIdByDesignationTailMatch(bodies, branch, true);
        if (branchStar < 0 || branchStar == mapBodyId) {
            return resolved;
        }
        if (resolved == branchStar) {
            return resolved;
        }
        if (isPlanetBinaryBarycentreMapKey(resolved)) {
            int nullId = journalNullIdFromPlanetBinaryBarycentreMapKey(resolved);
            if (companionStellarNullHasNonMatchingBranch(nullId, branch, bodies)) {
                return branchStar;
            }
        }
        if (resolved == -1 || resolved == 0) {
            return branchStar;
        }
        if (resolved >= 0 && bodies.containsKey(Integer.valueOf(resolved))) {
            BodyInfo parent = bodies.get(Integer.valueOf(resolved));
            if (parent != null && !parent.isScanBarycentreRow()) {
                String parentBranch = designationBranchLetter(parent);
                if (parentBranch != null && parentBranch.length() == 1
                        && !branch.equalsIgnoreCase(parentBranch)) {
                    return branchStar;
                }
                if (parentBranch != null && parentBranch.length() > 1) {
                    return branchStar;
                }
            }
        }
        return resolved;
    }

    /**
     * Branch letter for a star row even when live cache synced {@link BodyInfo#setPlanetClass} and
     * {@link #isMapStellarBody} / {@link #isDeclaredStellarBranchParent} are false ({@code A 3} → C in cache).
     */
    private static String branchLetterOfStellarBody(BodyInfo star, Map<Integer, BodyInfo> bodies) {
        if (star == null) {
            return null;
        }
        String fromStellar = stellarBranchLetter(star);
        if (fromStellar != null) {
            return fromStellar.toUpperCase(Locale.ROOT);
        }
        if (isDeclaredStellarBranchParent(star, bodies) || isMapStellarBody(star) || isStellarBody(star)) {
            String sn = firstNonBlank(star.getShortName(), star.getBodyName());
            if (sn != null) {
                sn = sn.trim();
                if (sn.length() == 1) {
                    return sn.toUpperCase(Locale.ROOT);
                }
            }
        }
        String fromDesig = designationBranchLetter(star);
        return fromDesig != null && fromDesig.length() == 1 ? fromDesig.toUpperCase(Locale.ROOT) : null;
    }

    /**
     * Host planet for moon guide rings ({@code A 3 a} → A 3), not a co-orbit {@code Null:N} barycentre or branch star.
     */
    private static int resolveMoonHostPlanetParent(BodyInfo child, Map<Integer, BodyInfo> bodies, int mapBodyId) {
        if (child == null || bodies == null || !hasEliteMoonDesignationSuffix(child)) {
            return -1;
        }
        int journalHost = journalPlanetHostMapKey(child, bodies);
        if (journalHost >= 0) {
            int journalNull = journalNullIdFromRefs(child);
            if (journalNull <= 0) {
                journalNull = inferBinaryMoonNullFromCoOrbitSibling(child, bodies);
            }
            if (journalNull > 0 && isBinaryMoonPairAtJournalNull(journalNull, bodies)) {
                return -1;
            }
            return journalHost;
        }
        int declared = child.getImmediateParentBodyId();
        if (declared > 0 && isPlanetBinaryNullParentRef(declared, bodies)
                && isPlanetBinaryCoMajorAtNull(child, declared, bodies)) {
            return -1;
        }
        if (declared > 0) {
            BodyInfo declaredParent = bodies.get(Integer.valueOf(declared));
            if (declaredParent != null && !declaredParent.isScanBarycentreRow()
                    && !isMapStellarBody(declaredParent)
                    && !(isPlanetBinaryNullParentRef(declared, bodies) && isPlanetBinaryCoMajorAtNull(child, declared,
                            bodies))) {
                String moonHostDesig = moonParentDesignationFromName(child);
                if (moonHostDesig != null) {
                    String hostLabel = firstNonBlank(declaredParent.getShortName(), declaredParent.getBodyName());
                    if (hostLabel != null && moonHostDesig.equalsIgnoreCase(hostLabel.trim())) {
                        return declared;
                    }
                } else {
                    return declared;
                }
            }
        }
        int host = inferParentFromBinarySystemDesignation(child, bodies, mapBodyId);
        if (host < 0) {
            String moonHostDesig = moonParentDesignationFromName(child);
            if (moonHostDesig != null) {
                host = findBodyIdByDesignationTailMatch(bodies, moonHostDesig, true);
            }
        }
        if (host < 0 || host == mapBodyId) {
            return -1;
        }
        BodyInfo hostBody = bodies.get(Integer.valueOf(host));
        if (hostBody == null || hostBody.isScanBarycentreRow() || isMapStellarBody(hostBody)) {
            return -1;
        }
        return host;
    }

    private static String moonParentDesignationFromName(BodyInfo child) {
        String s = firstNonBlank(child.getShortName(), child.getBodyName());
        if (s == null) {
            return null;
        }
        s = s.trim();
        Matcher compact = MOON_DESIGNATION.matcher(s);
        if (compact.matches()) {
            return compact.group(1);
        }
        String[] parts = s.split("\\s+");
        if (parts.length >= 3) {
            String last = parts[parts.length - 1];
            String prev = parts[parts.length - 2];
            if (last.length() == 1 && Character.isLetter(last.charAt(0))
                    && prev.length() == 1 && Character.isLetter(prev.charAt(0))) {
                return String.join(" ", java.util.Arrays.copyOf(parts, parts.length - 1));
            }
        }
        if (parts.length >= 2) {
            String last = parts[parts.length - 1];
            String prev = parts[parts.length - 2];
            if (last.length() == 1 && Character.isLetter(last.charAt(0)) && prev.matches("\\d+")) {
                return String.join(" ", java.util.Arrays.copyOf(parts, parts.length - 1));
            }
        }
        return null;
    }

    /**
     * True for Elite-style moon designations ({@code 3 a}, {@code 12a}), not majors like {@code 2}.
     * <p>
     * The plan map uses this for subsystem hub cues only: twin blue rings mean “moon cluster host”, so a giant that
     * only has another gas giant co-orbiting as a hierarchical child must not qualify.
     */
    public static boolean isMoonSatelliteBody(BodyInfo b) {
        return isMoonSatelliteBody(b, null);
    }

    /**
     * @param bodies when non-null, direct children of a journal {@code ScanBaryCentre} / {@code Null:N} row are
     *               planet-binary majors ({@code 1 b}, {@code 1 c}), not moons — unless the name is a moon suffix
     *               ({@code A 3 e} co-orbiting at {@code Null:15} still orbits planet {@code A 3}).
     */
    public static boolean isMoonSatelliteBody(BodyInfo b, Map<Integer, BodyInfo> bodies) {
        return remembered(bodies, new Question("isMoonSatelliteBody", b, 0),
                () -> Boolean.valueOf(computeIsMoonSatelliteBody(b, bodies))).booleanValue();
    }

    private static boolean computeIsMoonSatelliteBody(BodyInfo b, Map<Integer, BodyInfo> bodies) {
        if (b == null || !hasEliteMoonDesignationSuffix(b)) {
            return false;
        }
        if (bodies != null) {
            int ip = b.getImmediateParentBodyId();
            if (ip > 0 && isPlanetBinaryNullParentRef(ip, bodies)
                    && isPlanetBinaryCoMajorAtNull(b, ip, bodies)) {
                return false;
            }
            if (journalPlanetHostMapKey(b, bodies) >= 0) {
                return true;
            }
            if (ip > 0 && isPlanetBinaryNullParentRef(ip, bodies)
                    && isCompactDigitLetterDesignation(b)) {
                return true;
            }
        }
        return true;
    }

    /**
     * Map key of the journal {@code Planet:N} host when it matches the moon designation ({@code 7 d} → planet {@code 7}).
     */
    private static int journalPlanetHostMapKey(BodyInfo child, Map<Integer, BodyInfo> bodies) {
        return remembered(bodies, new Question("journalPlanetHostMapKey", child, 0),
                () -> Integer.valueOf(computeJournalPlanetHostMapKey(child, bodies))).intValue();
    }

    private static int computeJournalPlanetHostMapKey(BodyInfo child, Map<Integer, BodyInfo> bodies) {
        if (child == null || bodies == null || child.getJournalParentRefs().isEmpty()) {
            return -1;
        }
        String hostDesig = moonParentDesignationFromName(child);
        for (String ref : child.getJournalParentRefs()) {
            if (ref == null || ref.length() < 8 || !ref.regionMatches(true, 0, "Planet:", 0, 7)) {
                continue;
            }
            try {
                int journalId = Integer.parseInt(ref.substring(7).trim());
                int mapKey = findMapKeyByJournalBodyId(journalId, bodies);
                if (mapKey < 0) {
                    continue;
                }
                BodyInfo host = bodies.get(Integer.valueOf(mapKey));
                if (host == null || host.isScanBarycentreRow() || isMapStellarBody(host)) {
                    continue;
                }
                if (hostDesig != null) {
                    int byDesig = findBodyIdByDesignationTailMatch(bodies, hostDesig, true);
                    if (byDesig >= 0 && byDesig != mapKey) {
                        continue;
                    }
                }
                return mapKey;
            } catch (NumberFormatException ignored) {
                // next ref
            }
        }
        return -1;
    }

    /** {@code Planet:N} host from journal parent refs (ScanBaryCentre row or moon scan), without moon designation match. */
    private static int journalPlanetHostFromParentRefs(List<String> refs, Map<Integer, BodyInfo> bodies) {
        if (refs == null || refs.isEmpty() || bodies == null) {
            return -1;
        }
        for (String ref : refs) {
            if (ref == null || ref.length() < 8 || !ref.regionMatches(true, 0, "Planet:", 0, 7)) {
                continue;
            }
            try {
                int journalId = Integer.parseInt(ref.substring(7).trim());
                int mapKey = findMapKeyByJournalBodyId(journalId, bodies);
                if (mapKey < 0) {
                    continue;
                }
                BodyInfo host = bodies.get(Integer.valueOf(mapKey));
                if (host != null && !host.isScanBarycentreRow() && !isMapStellarBody(host)) {
                    return mapKey;
                }
            } catch (NumberFormatException ignored) {
                // next ref
            }
        }
        return -1;
    }

    private static int findMapKeyByJournalBodyId(int journalBodyId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || journalBodyId < 0) {
            return -1;
        }
        if (bodies.containsKey(Integer.valueOf(journalBodyId))) {
            return journalBodyId;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && e.getValue().getBodyId() == journalBodyId) {
                return e.getKey().intValue();
            }
        }
        return -1;
    }

    /**
     * True for {@code 1 b}-style planet-binary components at a {@code Null:N} row (exactly two bodies: {@code 1} and
     * {@code 1 b}), not moons of a seated planet ({@code 2 a} at Null:2) nor binary moons of a distant host
     * ({@code 7 d} / {@code 7 e} at Null:32 orbiting planet {@code 7}).
     */
    private static boolean isPlanetBinaryCoMajorAtNull(BodyInfo child, int nullId, Map<Integer, BodyInfo> bodies) {
        if (child == null || bodies == null || nullId <= 0 || !isCompactDigitLetterDesignation(child)) {
            return false;
        }
        String hostDesig = moonParentDesignationFromName(child);
        if (hostDesig == null) {
            return false;
        }
        int atNull = 0;
        boolean hasBareMajor = false;
        boolean hasLetterSuffix = false;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (b.isScanBarycentreRow() || isMapStellarBody(b) || b.getImmediateParentBodyId() != nullId) {
                continue;
            }
            atNull++;
            String sn = firstNonBlank(b.getShortName(), b.getBodyName());
            if (sn == null) {
                continue;
            }
            sn = sn.trim();
            if (hostDesig.equalsIgnoreCase(sn)) {
                hasBareMajor = true;
            }
            Matcher m = MOON_DESIGNATION.matcher(sn);
            if (m.matches() && hostDesig.equalsIgnoreCase(m.group(1))) {
                hasLetterSuffix = true;
            }
        }
        if (atNull == 2 && hasBareMajor && hasLetterSuffix) {
            return true;
        }
        /* 2 a + 2 b at Null:N under a seated gas giant (no bare major on the null row). */
        if (atNull == 2 && !hasBareMajor && hasLetterSuffix) {
            return true;
        }
        /* Lone 1 b (or 2 b) at Null before the bare major is scanned — still a planet-binary co-orbiter. */
        BodyInfo nullRow = bodies.get(Integer.valueOf(nullId));
        if (nullRow != null && nullRow.isScanBarycentreRow()
                && child.getImmediateParentBodyId() == nullId
                && isCompactDigitLetterDesignation(child)) {
            return atNull <= 1 && !hasBareMajor;
        }
        return false;
    }

    /** {@code 7 d} / {@code 1 b} compact suffix — not {@code A 3 e} branch moons. */
    private static boolean isCompactDigitLetterDesignation(BodyInfo b) {
        String s = firstNonBlank(b.getShortName(), b.getBodyName());
        return s != null && MOON_DESIGNATION.matcher(s.trim()).matches();
    }

    /** @deprecated use {@link #isCompactDigitLetterDesignation} / {@link #isPlanetBinaryCoMajorAtNull} */
@Deprecated
    private static boolean isPlanetBinaryMajorDesignation(BodyInfo b) {
        return isCompactDigitLetterDesignation(b);
    }

    /** True when the body name ends with an Elite moon suffix ({@code 3 a}, {@code A 3 e}, {@code BCD 2 a}). */
    public static boolean hasEliteMoonDesignationSuffix(BodyInfo b) {
        return hasEliteMoonDesignationInName(firstNonBlank(b != null ? b.getShortName() : null,
                b != null ? b.getBodyName() : null));
    }

    public static boolean hasEliteMoonDesignationInName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String s = name.trim();
        Matcher compact = MOON_DESIGNATION.matcher(s);
        if (compact.matches()) {
            return true;
        }
        TrailingStarBodyMatch trailing = parseTrailingStarBodyDesignation(s);
        if (trailing != null) {
            return trailing.moonSuffix != null && !trailing.moonSuffix.isEmpty();
        }
        String[] parts = s.split("\\s+");
        if (parts.length >= 3) {
            String last = parts[parts.length - 1];
            String prev = parts[parts.length - 2];
            if (last.length() == 1 && Character.isLetter(last.charAt(0))
                    && prev.length() == 1 && Character.isLetter(prev.charAt(0))) {
                return true;
            }
        }
        if (parts.length >= 2) {
            String last = parts[parts.length - 1];
            String prev = parts[parts.length - 2];
            return prev.matches("\\d+") && last.length() == 1 && Character.isLetter(last.charAt(0));
        }
        return false;
    }

    public static boolean isPlanetBinaryBarycentreMapKey(int mapKey) {
        return mapKey <= PLANET_BINARY_BARYCENTRE_MAP_KEY_BASE
                && mapKey > PLANET_BINARY_BARYCENTRE_MAP_KEY_BASE - 100_000;
    }

    public static boolean isPlanetBinaryMutualOrbitRingBodyId(int bodyId) {
        return bodyId <= PLANET_BINARY_MUTUAL_ORBIT_RING_ID_BASE
                && bodyId > PLANET_BINARY_MUTUAL_ORBIT_RING_ID_BASE - 100_000;
    }

    public static boolean isPlanetBinaryOuterBarycentreOrbitRingBodyId(int bodyId) {
        return bodyId <= PLANET_BINARY_OUTER_ORBIT_RING_ID_BASE
                && bodyId > PLANET_BINARY_OUTER_ORBIT_RING_ID_BASE - 100_000;
    }

    /** Guide strokes tied to a {@code ScanBaryCentre} hub (mutual pair ring, heliocentric hub ring, wide-binary trunk). */
    public static boolean isBarycentreAssociatedOrbitRingBodyId(int bodyId) {
        return isPlanetBinaryBarycentreMapKey(bodyId)
                || bodyId == BINARY_BARYCENTRE_ORBIT_RING_BODY_ID
                || bodyId == HIERARCHICAL_INNER_STELLAR_PAIR_POLYLINE_ID
                || isPlanetBinaryMutualOrbitRingBodyId(bodyId)
                || isPlanetBinaryOuterBarycentreOrbitRingBodyId(bodyId);
    }

    /** Dashed orbit: bary hub path and any body orbiting a {@code Null:N} hub (map key or resolved parent). */
    public static boolean isBarycentreAssociatedOrbitStroke(int bodyId, int orbitParentBodyId) {
        return isBarycentreAssociatedOrbitRingBodyId(bodyId)
                || isPlanetBinaryBarycentreMapKey(orbitParentBodyId);
    }

    public static int planetBinaryBarycentreMapKey(int journalNullParentId) {
        return PLANET_BINARY_BARYCENTRE_MAP_KEY_BASE - journalNullParentId;
    }

    public static int journalNullIdFromPlanetBinaryBarycentreMapKey(int mapKey) {
        return PLANET_BINARY_BARYCENTRE_MAP_KEY_BASE - mapKey;
    }

    /** Parses {@code Null:N} from {@link BodyInfo#getJournalParentRefs()} (e.g. {@code 7 d} → 32). */
    private static int journalNullIdFromRefs(BodyInfo child) {
        if (child == null) {
            return -1;
        }
        for (String ref : child.getJournalParentRefs()) {
            if (ref == null || ref.length() < 6 || !ref.regionMatches(true, 0, "Null:", 0, 5)) {
                continue;
            }
            try {
                return Integer.parseInt(ref.substring(5).trim());
            } catch (NumberFormatException ignored) {
                // next ref
            }
        }
        return -1;
    }

    private static boolean referencesJournalNull(BodyInfo body, int journalNullId) {
        if (body == null || journalNullId <= 0) {
            return false;
        }
        if (body.getImmediateParentBodyId() == journalNullId) {
            return true;
        }
        return journalNullIdFromRefs(body) == journalNullId;
    }

    /** Non-moon, non-stellar body at a shared {@code Null:N} (co-orbit planets, not B+C stellar pairs). */
    private static boolean isSharedNullHubMajor(BodyInfo b, int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (b == null || b.isScanBarycentreRow() || isMapStellarBody(b) || isMoonSatelliteBody(b, bodies)
                || isPlanetaryRingMapBody(b)) {
            return false;
        }
        if (b.getImmediateParentBodyId() == journalNullId) {
            BodyInfo row = bodies != null ? bodies.get(Integer.valueOf(journalNullId)) : null;
            if (row != null && row.isScanBarycentreRow()) {
                return true;
            }
        }
        return referencesJournalNull(b, journalNullId);
    }

    /**
     * Co-orbit gas giant / planet pair at {@code Null:N} (e.g. {@code 5}+{@code 6}), not icy moons ({@code 5 a}) that
     * also list the same null in journal parents.
     */
    private static boolean isCoOrbitMajorBodyAtNull(BodyInfo b, int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (!isSharedNullHubMajor(b, journalNullId, bodies)) {
            return false;
        }
        if (hasEliteMoonDesignationSuffix(b) || isCompactDigitLetterDesignation(b)) {
            return false;
        }
        return true;
    }

    private static int countCoOrbitMajorBodiesAtNull(int journalNullId, Map<Integer, BodyInfo> bodies) {
        return remembered(bodies, new Question("countCoOrbitMajorBodiesAtNull", null, journalNullId),
                () -> Integer.valueOf(computeCountCoOrbitMajorBodiesAtNull(journalNullId, bodies))).intValue();
    }

    private static int computeCountCoOrbitMajorBodiesAtNull(int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || journalNullId <= 0) {
            return 0;
        }
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (isCoOrbitMajorBodyAtNull(b, journalNullId, bodies)) {
                n++;
            }
        }
        return n;
    }

    /** Stars and planets that journal-reference the same {@code Null:N} (e.g. B+C at Null:2). */
    private static boolean isSharedNullHubMember(BodyInfo b, int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (b == null || b.isScanBarycentreRow() || isMoonSatelliteBody(b, bodies)
                || isPlanetaryRingMapBody(b)) {
            return false;
        }
        if (b.getImmediateParentBodyId() == journalNullId) {
            BodyInfo row = bodies != null ? bodies.get(Integer.valueOf(journalNullId)) : null;
            if (row != null && row.isScanBarycentreRow()) {
                return true;
            }
        }
        return referencesJournalNull(b, journalNullId);
    }

    private static int countSharedNullHubMajors(int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || journalNullId <= 0) {
            return 0;
        }
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (isSharedNullHubMajor(b, journalNullId, bodies)) {
                n++;
            }
        }
        return n;
    }

    private static int countSharedNullHubMembers(int journalNullId, Map<Integer, BodyInfo> bodies) {
        return remembered(bodies, new Question("countSharedNullHubMembers", null, journalNullId),
                () -> Integer.valueOf(computeCountSharedNullHubMembers(journalNullId, bodies))).intValue();
    }

    private static int computeCountSharedNullHubMembers(int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || journalNullId <= 0) {
            return 0;
        }
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (isSharedNullHubMember(b, journalNullId, bodies)) {
                n++;
            }
        }
        return n;
    }

    /** {@code Null:N} hosting two or more co-orbit majors (e.g. planets 5 and 6 at {@code Null:20}). */
    public static boolean isCoOrbitMajorSharedNullHub(int journalNullId, Map<Integer, BodyInfo> bodies) {
        return remembered(bodies, new Question("isCoOrbitMajorSharedNullHub", null, journalNullId),
                () -> Boolean.valueOf(computeIsCoOrbitMajorSharedNullHub(journalNullId, bodies))).booleanValue();
    }

    private static boolean computeIsCoOrbitMajorSharedNullHub(int journalNullId, Map<Integer, BodyInfo> bodies) {
        return countCoOrbitMajorBodiesAtNull(journalNullId, bodies) >= 2;
    }

    private static boolean moonSharesPlanetHostDesignation(BodyInfo moon, int hostMapKey,
            Map<Integer, BodyInfo> bodies) {
        if (moon == null || hostMapKey < 0 || bodies == null) {
            return false;
        }
        if (moon.getImmediateParentBodyId() == hostMapKey) {
            return true;
        }
        String desig = moonParentDesignationFromName(moon);
        return desig != null && findBodyIdByDesignationTailMatch(bodies, desig, true) == hostMapKey;
    }

    /**
     * {@code 7 d}/{@code 7 e} at {@code Null:32}: partner if journal lists the null, or cache parents to host {@code 7}
     * while a sibling already references the same {@code Null:N}.
     */
    private static boolean isBinaryMoonPartnerAtJournalNull(BodyInfo body, int journalNullId,
            Map<Integer, BodyInfo> bodies) {
        if (body == null || body.isScanBarycentreRow() || !isCompactDigitLetterDesignation(body)
                || isPlanetBinaryCoMajorAtNull(body, journalNullId, bodies)) {
            return false;
        }
        if (referencesJournalNull(body, journalNullId)) {
            int planetHost = journalPlanetHostMapKey(body, bodies);
            if (planetHost >= 0) {
                BodyInfo host = bodies.get(Integer.valueOf(planetHost));
                if (host != null && isMapStellarBody(host) && referencesJournalNull(host, journalNullId)) {
                    /* e.g. 9 a → Y dwarf 9 at Null:35 — not a binary-icy-moon partner on the null hub. */
                    return false;
                }
                if (planetHost >= 0 && isCoOrbitMajorSharedNullHub(journalNullId, bodies)
                        && moonSharesPlanetHostDesignation(body, planetHost, bodies)) {
                    return false;
                }
                if (host != null && countCoOrbitMajorBodiesAtNull(journalNullId, bodies) >= 1
                        && moonSharesPlanetHostDesignation(body, planetHost, bodies)) {
                    /* Moons of co-orbit majors (8 a of gas giant 8 at Null:35) are not binary-moon pair dots. */
                    return false;
                }
            }
            return true;
        }
        int listedNull = journalNullIdFromRefs(body);
        if (listedNull > 0 && listedNull != journalNullId) {
            return false;
        }
        if (journalPlanetHostMapKey(body, bodies) >= 0) {
            return false;
        }
        int host = binaryMoonHostPlanetMapKey(journalNullId, bodies);
        if (host < 0 || !moonSharesPlanetHostDesignation(body, host, bodies)) {
            return false;
        }
        String hostDesig = moonParentDesignationFromName(body);
        if (hostDesig == null) {
            return false;
        }
        for (BodyInfo other : bodies.values()) {
            if (other == null || other == body || other.isScanBarycentreRow()
                    || !isCompactDigitLetterDesignation(other)) {
                continue;
            }
            if (!referencesJournalNull(other, journalNullId)) {
                continue;
            }
            String otherDesig = moonParentDesignationFromName(other);
            if (otherDesig != null && hostDesig.equalsIgnoreCase(otherDesig)
                    && sharesBinaryMoonDistanceBand(body, other, journalNullId, bodies)) {
                return true;
            }
        }
        return false;
    }

    /** Co-orbit icy moon pair: similar heliocentric distance (7 d/7 e), not a distant sibling (7 a). */
    public static boolean sharesBinaryMoonDistanceBand(BodyInfo body, BodyInfo nullRefPartner,
            int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (body == null || nullRefPartner == null) {
            return false;
        }
        double d1 = body.getDistanceLs();
        double d2 = nullRefPartner.getDistanceLs();
        if (!Double.isFinite(d1) || !Double.isFinite(d2)) {
            return false;
        }
        /* Fixed band — do not call planetBinaryMutualOrbitRadiusLs here (recurses into partner detection). */
        return Math.abs(d1 - d2) <= 2.0;
    }

    /** When cache rows parent a moon to the host planet only, infer {@code Null:N} from a co-orbit sibling's journal. */
    private static int inferBinaryMoonNullFromCoOrbitSibling(BodyInfo child, Map<Integer, BodyInfo> bodies) {
        if (child == null || bodies == null || !isCompactDigitLetterDesignation(child)) {
            return -1;
        }
        if (journalNullIdFromRefs(child) > 0) {
            return -1;
        }
        if (journalPlanetHostMapKey(child, bodies) >= 0) {
            return -1;
        }
        String hostDesig = moonParentDesignationFromName(child);
        if (hostDesig == null) {
            return -1;
        }
        for (BodyInfo other : bodies.values()) {
            if (other == null || other == child) {
                continue;
            }
            int nullId = journalNullIdFromRefs(other);
            if (nullId <= 0) {
                continue;
            }
            String otherDesig = moonParentDesignationFromName(other);
            if (otherDesig == null || !hostDesig.equalsIgnoreCase(otherDesig)) {
                continue;
            }
            if (!referencesJournalNull(other, nullId)) {
                continue;
            }
            if (!sharesBinaryMoonDistanceBand(child, other, nullId, bodies)) {
                continue;
            }
            BodyInfo scan = bodies.get(Integer.valueOf(nullId));
            if (scan != null && scan.isScanBarycentreRow() && binaryMoonHostPlanetMapKey(nullId, bodies) >= 0) {
                return nullId;
            }
        }
        return -1;
    }

    /** Icy moon pair at {@code Null:N} under a gas giant ({@code 7 d}/{@code 7 e} at Null:32 orbiting {@code 7}). */
    private static int countBinaryMoonPartnersAtJournalNull(int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || journalNullId <= 0) {
            return 0;
        }
        BodyInfo scanRow = bodies.get(Integer.valueOf(journalNullId));
        if (scanRow != null && !scanRow.isScanBarycentreRow()) {
            return 0;
        }
        int hostId = scanRow != null ? scanRow.getImmediateParentBodyId() : -1;
        BodyInfo host = hostId > 0 ? bodies.get(Integer.valueOf(hostId)) : null;
        if (host == null || host.isScanBarycentreRow() || isMapStellarBody(host)) {
            hostId = binaryMoonHostPlanetMapKey(journalNullId, bodies);
            host = hostId > 0 ? bodies.get(Integer.valueOf(hostId)) : null;
        }
        if (host == null || host.isScanBarycentreRow() || isMapStellarBody(host)) {
            return 0;
        }
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow() || !isCompactDigitLetterDesignation(b)) {
                continue;
            }
            if (!isBinaryMoonPartnerAtJournalNull(b, journalNullId, bodies)) {
                continue;
            }
            n++;
        }
        return n;
    }

    private static boolean isBinaryMoonPairAtJournalNull(int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (isCoOrbitMajorSharedNullHub(journalNullId, bodies)) {
            return false;
        }
        if (isMixedPlanetStellarCoOrbitNull(journalNullId, bodies)) {
            return false;
        }
        return countBinaryMoonPartnersAtJournalNull(journalNullId, bodies) >= 2;
    }

    private static boolean isBinaryMoonNullGroupMember(BodyInfo body, int journalNullId, Map<Integer, BodyInfo> bodies) {
        return body != null && isBinaryMoonPairAtJournalNull(journalNullId, bodies)
                && isBinaryMoonPartnerAtJournalNull(body, journalNullId, bodies);
    }

    private static void collectPlanetBinaryNullParentIds(Map<Integer, BodyInfo> bodies, HashSet<Integer> out) {
        if (bodies == null || out == null) {
            return;
        }
        for (BodyInfo b : bodies.values()) {
            if (b == null) {
                continue;
            }
            int journalNull = journalNullIdFromRefs(b);
            if (journalNull > 0) {
                out.add(Integer.valueOf(journalNull));
            }
            int ip = b.getImmediateParentBodyId();
            if (isPlanetBinaryNullParentRef(ip, bodies)) {
                out.add(Integer.valueOf(ip));
            }
        }
    }

    private static int binaryMoonHostPlanetMapKey(int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || journalNullId <= 0) {
            return -1;
        }
        BodyInfo scanRow = bodies.get(Integer.valueOf(journalNullId));
        if (scanRow != null && scanRow.isScanBarycentreRow()) {
            int host = scanRow.getImmediateParentBodyId();
            if (host > 0) {
                BodyInfo hostBody = bodies.get(Integer.valueOf(host));
                if (hostBody != null && !hostBody.isScanBarycentreRow() && !isMapStellarBody(hostBody)) {
                    return host;
                }
            }
            int fromScanRefs = journalPlanetHostFromParentRefs(scanRow.getJournalParentRefs(), bodies);
            if (fromScanRefs >= 0) {
                return fromScanRefs;
            }
        }
        for (BodyInfo b : bodies.values()) {
            if (b == null || !referencesJournalNull(b, journalNullId)) {
                continue;
            }
            int host = journalPlanetHostMapKey(b, bodies);
            if (host >= 0) {
                return host;
            }
            if (isCompactDigitLetterDesignation(b)) {
                String hostDesig = moonParentDesignationFromName(b);
                if (hostDesig != null) {
                    int byDesig = findBodyIdByDesignationTailMatch(bodies, hostDesig, true);
                    if (byDesig >= 0) {
                        BodyInfo hostBody = bodies.get(Integer.valueOf(byDesig));
                        if (hostBody != null && !hostBody.isScanBarycentreRow() && !isMapStellarBody(hostBody)) {
                            return byDesig;
                        }
                    }
                }
                int ip = b.getImmediateParentBodyId();
                if (ip > 0 && ip != journalNullId) {
                    BodyInfo hostBody = bodies.get(Integer.valueOf(ip));
                    if (hostBody != null && !hostBody.isScanBarycentreRow() && !isMapStellarBody(hostBody)) {
                        return ip;
                    }
                }
            }
        }
        return -1;
    }

    private static double binaryMoonBarycentreOrbitRadiusLs(int journalNullId, Map<Integer, BodyInfo> bodies) {
        BodyInfo scanRow = bodies != null ? bodies.get(Integer.valueOf(journalNullId)) : null;
        if (scanRow == null || !scanRow.isScanBarycentreRow()) {
            return Double.NaN;
        }
        int hostId = scanRow.getImmediateParentBodyId();
        BodyInfo host = hostId > 0 && bodies != null ? bodies.get(Integer.valueOf(hostId)) : null;
        double dBary = scanRow.getDistanceLs();
        double dHost = host != null ? host.getDistanceLs() : Double.NaN;
        if (Double.isFinite(dBary) && Double.isFinite(dHost)) {
            return Math.max(0.5, Math.abs(dBary - dHost));
        }
        int resolvedHostId = binaryMoonHostPlanetMapKey(journalNullId, bodies);
        BodyInfo resolvedHost = resolvedHostId >= 0 && bodies != null
                ? bodies.get(Integer.valueOf(resolvedHostId)) : null;
        double resolvedHostLs = resolvedHost != null ? resolvedHost.getDistanceLs() : Double.NaN;
        if (Double.isFinite(resolvedHostLs)) {
            return Math.max(0.5, planetBinaryMutualOrbitRadiusLs(journalNullId, bodies));
        }
        return planetBinaryMutualOrbitRadiusLs(journalNullId, bodies);
    }

    private static boolean hasStellarJournalRefAtNull(int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (journalNullId <= 0 || bodies == null) {
            return false;
        }
        for (BodyInfo b : bodies.values()) {
            if (b != null && referencesJournalNull(b, journalNullId) && isStellarDirectNullMember(b, bodies)) {
                return true;
            }
        }
        return false;
    }

    /** Co-orbit planet hub at {@code Null:N} without stellar members (used during nested-stellar hub discovery). */
    private static boolean isPlanetOnlyCoOrbitNullHub(int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (!isCoOrbitMajorSharedNullHub(journalNullId, bodies)) {
            return false;
        }
        return !hasStellarDirectMemberAtNull(journalNullId, bodies)
                && !hasStellarJournalRefAtNull(journalNullId, bodies);
    }

    /**
     * Tree/hierarchy parent for a synthetic planet-binary hub: primary-branch co-orbiters (e.g. {@code A 2}+{@code A 3}
     * at {@code Null:14}) hang under star {@code A}, not {@code Null:0}. In four-star hierarchies, inner hubs
     * (e.g. {@code Null:3} for B+C, {@code Null:49} for BCD 2+3) nest under the outer trunk {@code Null:2}.
     */
    public static int planetBinaryBarycentreHierarchyParentMapKey(int pbMapKey, Map<Integer, BodyInfo> bodies) {
        if (!isPlanetBinaryBarycentreMapKey(pbMapKey) || bodies == null || bodies.isEmpty()) {
            return -1;
        }
        int nullId = journalNullIdFromPlanetBinaryBarycentreMapKey(pbMapKey);
        int outerNested = hierarchicalOuterNullForNestedHub(nullId, bodies);
        if (outerNested > 0) {
            return planetBinaryBarycentreMapKey(outerNested);
        }
        if (isBinaryMoonPairAtJournalNull(nullId, bodies)) {
            int host = binaryMoonHostPlanetMapKey(nullId, bodies);
            if (host >= 0) {
                return host;
            }
        }
        if (isCoOrbitMajorSharedNullHub(nullId, bodies)
                && !isHierarchicalOuterStellarNullPair(nullId, bodies)) {
            int branchStar = coOrbitMajorHostStarFromBranchDesignation(nullId, bodies);
            if (branchStar >= 0) {
                return branchStar;
            }
            int primary = primaryAnchorBodyMapKey(bodies);
            if (primary >= 0) {
                return primary;
            }
            return centralStarMapKey(bodies);
        }
        int planetHosted = binaryMoonHostPlanetMapKey(nullId, bodies);
        if (planetHosted >= 0) {
            BodyInfo hostBody = bodies.get(Integer.valueOf(planetHosted));
            if (hostBody != null && !hostBody.isScanBarycentreRow() && !isMapStellarBody(hostBody)) {
                return planetHosted;
            }
        }
        if (isHierarchicalOuterStellarNullPair(nullId, bodies)) {
            return -1;
        }
        if (!isPlanetBinaryNullParentId(nullId, bodies) && !isSharedNullBarycentreId(nullId, bodies)) {
            return -1;
        }
        int primary = primaryAnchorBodyMapKey(bodies);
        if (primary < 0) {
            return -1;
        }
        BodyInfo anchor = bodies.get(Integer.valueOf(primary));
        String anchorBranch = branchLetterOfStellarBody(anchor, bodies);
        if (anchorBranch == null) {
            if (countMapStellarBodies(bodies) < 2) {
                return centralStarMapKey(bodies);
            }
            return -1;
        }
        boolean anyMajor = false;
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow() || isMapStellarBody(b) || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            if (b.getImmediateParentBodyId() != nullId) {
                continue;
            }
            String branch = designationBranchLetter(b);
            if (branch == null || !anchorBranch.equalsIgnoreCase(branch)) {
                return -1;
            }
            anyMajor = true;
        }
        return anyMajor ? primary : -1;
    }

    /**
     * Journal {@code Parents:[{"Null":N},…]} where {@code N} is not a scanned body row — two or more majors share it.
     */
    public static boolean isPlanetBinaryNullParentId(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        if (journalNullParentId <= 0 || bodies == null || bodies.isEmpty()) {
            return false;
        }
        BodyInfo sentinel = bodies.get(Integer.valueOf(journalNullParentId));
        if (sentinel != null && !sentinel.isScanBarycentreRow()) {
            return false;
        }
        if (isCoOrbitMajorSharedNullHub(journalNullParentId, bodies)) {
            return true;
        }
        if (isBinaryMoonPairAtJournalNull(journalNullParentId, bodies)) {
            return true;
        }
        return isSharedNullBarycentreId(journalNullParentId, bodies);
    }

    /**
     * {@code ScanBaryCentre} Null parent shared by two or more non-moon bodies (planets and/or stars), e.g. B+C at
     * Null:3 or BCD 2+BCD 3 at Null:49.
     */
    public static boolean isSharedNullBarycentreId(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        return remembered(bodies, new Question("isSharedNullBarycentreId", null, journalNullParentId),
                () -> Boolean.valueOf(computeIsSharedNullBarycentreId(journalNullParentId, bodies))).booleanValue();
    }

    private static boolean computeIsSharedNullBarycentreId(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        if (journalNullParentId <= 0 || bodies == null || bodies.isEmpty()) {
            return false;
        }
        BodyInfo sentinel = bodies.get(Integer.valueOf(journalNullParentId));
        if (sentinel != null && !sentinel.isScanBarycentreRow()) {
            return false;
        }
        return countSharedNullHubMembers(journalNullParentId, bodies) >= 2;
    }

    /** {@code Parents:[{"Null":N}]} — {@code N} absent from bodies or present as {@code ScanBaryCentre} sentinel. */
    private static boolean isPlanetBinaryNullParentRef(int parentId, Map<Integer, BodyInfo> bodies) {
        if (parentId <= 0 || bodies == null) {
            return false;
        }
        BodyInfo row = bodies.get(Integer.valueOf(parentId));
        if (row == null) {
            return true;
        }
        return row.isScanBarycentreRow();
    }

    private static BodyInfo firstPlanetBinarySibling(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        return firstCoOrbitMajorAtJournalNull(journalNullParentId, bodies);
    }

    /** First major referencing {@code Null:N} via journal parents (cache may parent the row to the star). */
    private static BodyInfo firstCoOrbitMajorAtJournalNull(int journalNullId, Map<Integer, BodyInfo> bodies) {
        BodyInfo best = null;
        int bestKey = Integer.MAX_VALUE;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (!isCoOrbitMajorBodyAtNull(e.getValue(), journalNullId, bodies)
                    && !isPlanetBinaryCoMajorAtNull(e.getValue(), journalNullId, bodies)) {
                continue;
            }
            int k = e.getKey().intValue();
            if (k < bestKey) {
                bestKey = k;
                best = e.getValue();
            }
        }
        return best;
    }

    private static BodyInfo firstSharedNullMember(int journalNullParentId, Map<Integer, BodyInfo> bodies,
            boolean includeStars) {
        BodyInfo best = null;
        int bestKey = Integer.MAX_VALUE;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (!includeStars && isMapStellarBody(b)) {
                continue;
            }
            if (isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            if (b.getImmediateParentBodyId() != journalNullParentId) {
                continue;
            }
            int k = e.getKey().intValue();
            if (k < bestKey) {
                bestKey = k;
                best = b;
            }
        }
        return best;
    }

    private static double sharedNullBarycentreDistanceLs(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        double sum = 0.0;
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (b == null || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            if (b.getImmediateParentBodyId() != journalNullParentId) {
                continue;
            }
            double d = b.getDistanceLs();
            if (Double.isFinite(d) && d > 0.0) {
                sum += d;
                n++;
            }
        }
        return n > 0 ? sum / n : Double.NaN;
    }

    /** Mean {@link BodyInfo#getDistanceLs()} of majors sharing a planet-binary Null parent (barycentre from star). */
    private static double planetBinaryBarycentreDistanceLsFromStar(int journalNullParentId,
            Map<Integer, BodyInfo> bodies) {
        double sum = 0.0;
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (!referencesJournalNull(b, journalNullParentId)) {
                continue;
            }
            if (!isCoOrbitMajorBodyAtNull(b, journalNullParentId, bodies)
                    && !isPlanetBinaryCoMajorAtNull(b, journalNullParentId, bodies)) {
                continue;
            }
            double d = b.getDistanceLs();
            if (Double.isFinite(d) && d > 0.0) {
                sum += d;
                n++;
            }
        }
        if (n > 0) {
            return sum / n;
        }
        int seatedHost = binaryMoonHostPlanetMapKey(journalNullParentId, bodies);
        if (seatedHost >= 0) {
            BodyInfo host = bodies.get(Integer.valueOf(seatedHost));
            double dHost = host != null ? host.getDistanceLs() : Double.NaN;
            if (Double.isFinite(dHost) && dHost > 0.0) {
                return dHost;
            }
        }
        BodyInfo scanRow = bodies.get(Integer.valueOf(journalNullParentId));
        if (scanRow != null && scanRow.isScanBarycentreRow()) {
            double d = scanRow.getDistanceLs();
            if (Double.isFinite(d) && d > 0.0) {
                return d;
            }
        }
        return Double.NaN;
    }

    private static void seedPlanetBinaryBarycentresForSingleStarMap(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> memo,
            int centralStarId,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        seedPrimaryBranchPlanetBinaryBarycentresAtStar(bodies, memo, centralStarId, now, p0, p1,
                freezeBarycentreStars);
    }

    /**
     * Seeds synthetic {@code Null:N} hub keys on a journal-radius circle around a branch star (e.g. Coeus {@code Null:14}
     * around A). Skips companion-cluster pairs (e.g. Eor Aowsy {@code Null:49} on BCD).
     */
    private static void seedPrimaryBranchPlanetBinaryBarycentresAtStar(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> memo,
            int centralStarId,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        if (bodies == null || memo == null || centralStarId < 0) {
            return;
        }
        HashSet<Integer> nullParents = new HashSet<>();
        collectPlanetBinaryNullParentIds(bodies, nullParents);
        double[] starPos = memo.get(Integer.valueOf(centralStarId));
        if (starPos == null) {
            return;
        }
        Instant t = now != null ? now : Instant.now();
        for (Integer nullIdObj : nullParents) {
            int nullId = nullIdObj.intValue();
            if (!isPlanetBinaryNullParentId(nullId, bodies) || isBinaryMoonPairAtJournalNull(nullId, bodies)) {
                continue;
            }
            int bKey = planetBinaryBarycentreMapKey(nullId);
            if (planetBinaryBarycentreHierarchyParentMapKey(bKey, bodies) != centralStarId) {
                continue;
            }
            if (memo.containsKey(Integer.valueOf(bKey))) {
                continue;
            }
            double distLs = planetBinaryBarycentreDistanceLsFromStar(nullId, bodies);
            if (isHierarchicalWideBinary(bodies) && Double.isFinite(distLs)
                    && distLs > HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS) {
                distLs = HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS;
            }
            BodyInfo outer = planetBinaryOuterOrbitalSource(nullId, bodies);
            BodyInfo ref = firstPlanetBinarySibling(nullId, bodies);
            if (ref == null || !Double.isFinite(distLs) || distLs <= 0.0) {
                continue;
            }
            BodyInfo angleSource = outer != null ? outer : ref;
            double[] rel = mapPlaneOffsetMetresAtHintLs(angleSource, distLs, t, p0, p1,
                    freezeBarycentreStars);
            memo.put(Integer.valueOf(bKey), combineParentAndRelativeOffset(starPos, rel, p0, p1));
            BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
            if (scanRow != null && scanRow.isScanBarycentreRow()) {
                memo.put(Integer.valueOf(nullId), memo.get(Integer.valueOf(bKey)));
            }
        }
    }

    /**
     * True-scale wide binary (A+B): journal flatten leaves primary-branch planet binaries (e.g. Coeus {@code A 2}+{@code A 3}
     * at {@code Null:14}) on the A–B chord; shift each group onto its star's orbit radius while preserving mutual separation.
     */
    public static void placeTrueScalePrimaryBranchPlanetBinaryHubs(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            Instant now,
            int mapProjA0,
            int mapProjA1,
            boolean freezeBarycentreStars) {
        if (positions == null || bodies == null || isHierarchicalWideBinary(bodies)) {
            return;
        }
        int p0 = clampWorldAxisIndex(mapProjA0);
        int p1 = clampWorldAxisIndex(mapProjA1);
        if (p0 == p1) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return;
        }
        double[] starPos = positions.get(Integer.valueOf(primaryId));
        if (starPos == null || starPos.length <= Math.max(p0, p1)) {
            return;
        }
        HashSet<Integer> nullParents = new HashSet<>();
        collectPlanetBinaryNullParentIds(bodies, nullParents);
        Instant t = now != null ? now : Instant.now();
        for (Integer nullIdObj : nullParents) {
            int nullId = nullIdObj.intValue();
            if (!isPlanetBinaryNullParentId(nullId, bodies) || isBinaryMoonPairAtJournalNull(nullId, bodies)) {
                continue;
            }
            int bKey = planetBinaryBarycentreMapKey(nullId);
            if (planetBinaryBarycentreHierarchyParentMapKey(bKey, bodies) != primaryId) {
                continue;
            }
            double distLs = planetBinaryBarycentreDistanceLsFromStar(nullId, bodies);
            BodyInfo ref = firstPlanetBinarySibling(nullId, bodies);
            if (ref == null || !Double.isFinite(distLs) || distLs <= 0.0) {
                continue;
            }
            BodyInfo angleSource = planetBinaryOuterOrbitalSource(nullId, bodies);
            if (angleSource == null) {
                angleSource = ref;
            }
            double[] rel = mapPlaneOffsetMetresAtHintLs(angleSource, distLs, t, p0, p1,
                    freezeBarycentreStars);
            double[] targetHub = combineParentAndRelativeOffset(starPos, rel, p0, p1);
            double[] baryNow = positions.get(Integer.valueOf(bKey));
            double dx;
            double dy;
            if (isCoOrbitMajorSharedNullHub(nullId, bodies)) {
                dx = worldAxisMetres(targetHub, p0) - (baryNow != null ? worldAxisMetres(baryNow, p0) : 0.0);
                dy = worldAxisMetres(targetHub, p1) - (baryNow != null ? worldAxisMetres(baryNow, p1) : 0.0);
            } else {
                double[] centroid = planetBinaryMemberCentroidWorldXY(nullId, bodies, positions, p0, p1);
                if (centroid == null) {
                    positions.put(Integer.valueOf(bKey), targetHub);
                    BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
                    if (scanRow != null && scanRow.isScanBarycentreRow()) {
                        positions.put(Integer.valueOf(nullId), Arrays.copyOf(targetHub, targetHub.length));
                    }
                    continue;
                }
                dx = worldAxisMetres(targetHub, p0) - centroid[0];
                dy = worldAxisMetres(targetHub, p1) - centroid[1];
                if (Math.hypot(dx, dy) < LIGHT_SECOND_METRES * 0.5) {
                    positions.put(Integer.valueOf(bKey), targetHub);
                    BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
                    if (scanRow != null && scanRow.isScanBarycentreRow()) {
                        positions.put(Integer.valueOf(nullId), Arrays.copyOf(targetHub, targetHub.length));
                    }
                    continue;
                }
            }
            if (Math.hypot(dx, dy) >= LIGHT_SECOND_METRES * 0.05) {
                shiftPlanetBinaryNullGroupOnMapPlane(positions, bodies, nullId, dx, dy, p0, p1);
            }
            positions.put(Integer.valueOf(bKey), targetHub);
            BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
            if (scanRow != null && scanRow.isScanBarycentreRow()) {
                positions.put(Integer.valueOf(nullId), Arrays.copyOf(targetHub, targetHub.length));
            }
        }
    }

    private static void shiftPlanetBinaryNullGroupOnMapPlane(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int journalNullId,
            double shift0,
            double shift1,
            int p0,
            int p1) {
        if (positions == null || bodies == null) {
            return;
        }
        int bKey = planetBinaryBarycentreMapKey(journalNullId);
        HashSet<Integer> keys = new HashSet<>();
        keys.add(Integer.valueOf(bKey));
        keys.add(Integer.valueOf(journalNullId));
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (b.getImmediateParentBodyId() == journalNullId
                    || referencesJournalNull(b, journalNullId)
                    || isBinaryMoonNullGroupMember(b, journalNullId, bodies)) {
                keys.add(e.getKey());
            }
        }
        for (Integer key : keys) {
            double[] p = positions.get(key);
            if (p == null || p.length <= Math.max(p0, p1)) {
                continue;
            }
            double[] next = Arrays.copyOf(p, Math.max(3, p.length));
            next[p0] = worldAxisMetres(p, p0) + shift0;
            next[p1] = worldAxisMetres(p, p1) + shift1;
            positions.put(key, next);
        }
    }

    /**
     * Seeds {@code ScanBaryCentre} map keys on the companion side of a wide binary so inner multiples (B+C, BCD 2+3)
     * and their planets can be placed before the iterative wide-binary pass.
     */
    private static void seedSharedNullBarycentresForWideBinaryMap(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> memo,
            int primaryStarId,
            Map<Integer, double[]> starAnchoredPositions,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        if (bodies == null || memo == null || primaryStarId < 0) {
            return;
        }
        int anchorStarId = wideBinaryCompanionAnchorStarId(bodies, memo, primaryStarId);
        if (anchorStarId < 0) {
            return;
        }
        double[] hostPos = memo.get(Integer.valueOf(anchorStarId));
        if (hostPos == null && starAnchoredPositions != null) {
            double[] anchored = starAnchoredPositions.get(Integer.valueOf(anchorStarId));
            if (anchored != null && anchored.length >= 3 && isFiniteXYZ(anchored)) {
                hostPos = new double[] {
                        worldAxisMetres(anchored, 0),
                        worldAxisMetres(anchored, 1),
                        worldAxisMetres(anchored, 2)
                };
                memo.put(Integer.valueOf(anchorStarId), hostPos);
            }
        }
        List<Integer> nullIds = new ArrayList<>();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            nullIds.add(e.getKey());
        }
        Collections.sort(nullIds);
        Instant t = now != null ? now : Instant.now();
        for (Integer nullIdObj : nullIds) {
            int nullId = nullIdObj.intValue();
            if (!isSharedNullBarycentreId(nullId, bodies) && !isPlanetBinaryNullParentId(nullId, bodies)) {
                continue;
            }
            int bKey = planetBinaryBarycentreMapKey(nullId);
            if (memo.containsKey(Integer.valueOf(bKey))) {
                continue;
            }
            double[] loopHost = memo.get(Integer.valueOf(anchorStarId));
            if (loopHost == null) {
                continue;
            }
            BodyInfo anchorBody = bodies.get(Integer.valueOf(anchorStarId));
            if (anchorBody != null && anchorBody.getImmediateParentBodyId() == nullId) {
                memo.put(Integer.valueOf(bKey), new double[] {
                        loopHost[0],
                        loopHost[1],
                        loopHost[2]
                });
                continue;
            }
            int outerNullId = -1;
            for (Integer on : nullIds) {
                if (on.intValue() >= nullId) {
                    continue;
                }
                double[] outerPos = memo.get(Integer.valueOf(planetBinaryBarycentreMapKey(on.intValue())));
                if (outerPos != null) {
                    outerNullId = on.intValue();
                    loopHost = outerPos;
                    break;
                }
            }
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getValue() == null) {
                    continue;
                }
                int ip = e.getValue().getImmediateParentBodyId();
                if (ip <= 0 || ip == nullId || !isPlanetBinaryNullParentRef(ip, bodies)) {
                    continue;
                }
                if (!isSharedNullBarycentreId(ip, bodies) && !isPlanetBinaryNullParentId(ip, bodies)) {
                    continue;
                }
                outerNullId = ip;
                double[] outerPos = memo.get(Integer.valueOf(planetBinaryBarycentreMapKey(ip)));
                if (outerPos != null) {
                    loopHost = outerPos;
                    break;
                }
            }
            double baryLs = isHierarchicalOuterStellarNullPair(nullId, bodies)
                    ? stellarNullHostDistanceLs(nullId, bodies)
                    : sharedNullBarycentreDistanceLs(nullId, bodies);
            if (!Double.isFinite(baryLs) || baryLs <= 0.0) {
                baryLs = planetBinaryBarycentreDistanceLsFromStar(nullId, bodies);
            }
            double distLs = baryLs;
            if (outerNullId > 0) {
                double hostLs = isHierarchicalOuterStellarNullPair(outerNullId, bodies)
                        ? stellarNullHostDistanceLs(outerNullId, bodies)
                        : sharedNullBarycentreDistanceLs(outerNullId, bodies);
                if (!Double.isFinite(hostLs)) {
                    BodyInfo hostStar = bodies.get(Integer.valueOf(anchorStarId));
                    hostLs = hostStar != null ? hostStar.getDistanceLs() : Double.NaN;
                }
                if (isNestedStellarInnerNullOfOuterPair(nullId, bodies) && !Double.isFinite(hostLs)) {
                    hostLs = stellarNullHostDistanceLs(outerNullId, bodies);
                }
                if (!Double.isFinite(baryLs) && isNestedStellarInnerNullOfOuterPair(nullId, bodies)) {
                    baryLs = stellarNullHostDistanceLs(nullId, bodies);
                }
                if (Double.isFinite(hostLs) && Double.isFinite(baryLs)) {
                    distLs = Math.max(1.0, Math.abs(baryLs - hostLs));
                }
            } else if (isPlanetBinaryNullParentId(nullId, bodies)) {
                distLs = Math.max(1.0, planetBinaryMutualOrbitRadiusLs(nullId, bodies));
            }
            BodyInfo ref = firstSharedNullMember(nullId, bodies, true);
            if (ref == null || !Double.isFinite(distLs) || distLs <= 0.0) {
                continue;
            }
            if (outerNullId < 0 && isSharedNullBarycentreId(nullId, bodies)
                    && firstSharedNullMember(nullId, bodies, true) != null
                    && isMapStellarBody(firstSharedNullMember(nullId, bodies, true))) {
                memo.put(Integer.valueOf(bKey), new double[] {
                        loopHost[0],
                        loopHost[1],
                        loopHost[2]
                });
                continue;
            }
            BodyInfo outer = planetBinaryOuterOrbitalSource(nullId, bodies);
            BodyInfo angleSource = outer != null ? outer : ref;
            double[] rel = mapPlaneOffsetMetresAtHintLs(angleSource, distLs, t, p0, p1,
                    freezeBarycentreStars);
            memo.put(Integer.valueOf(bKey), combineParentAndRelativeOffset(loopHost, rel, p0, p1));
        }
    }

    /**
     * Stars sharing a {@code ScanBaryCentre} row (e.g. B+C at Null:3) are drawn on a mutual-orbit circle around the
     * synthetic barycentre map key — not stacked at the flatten anchor.
     */
    private static void placeSharedNullStellarMembersOnMutualOrbit(Map<Integer, double[]> memo,
            Map<Integer, BodyInfo> bodies,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        if (memo == null || bodies == null) {
            return;
        }
        Instant t = now != null ? now : Instant.now();
        for (Map.Entry<Integer, BodyInfo> row : bodies.entrySet()) {
            if (row.getKey() == null || row.getValue() == null || !row.getValue().isScanBarycentreRow()) {
                continue;
            }
            int nullId = row.getKey().intValue();
            if (!isSharedNullBarycentreId(nullId, bodies)) {
                continue;
            }
            int bKey = planetBinaryBarycentreMapKey(nullId);
            double[] parentPos = memo.get(Integer.valueOf(bKey));
            if (parentPos == null) {
                continue;
            }
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                BodyInfo star = e.getValue();
                if (!isMapStellarBody(star) || star.getImmediateParentBodyId() != nullId) {
                    continue;
                }
                int mapId = e.getKey().intValue();
                double[] rel = planetBinaryOffsetFromBarycentreMetres(star, mapId, bodies, nullId, t, p0, p1,
                        freezeBarycentreStars, null, parentPos);
                if (!isFiniteXYZ(rel)) {
                    continue;
                }
                memo.put(e.getKey(), combineParentAndRelativeOffset(parentPos, rel, p0, p1));
            }
        }
    }

    private static int wideBinaryCompanionAnchorStarId(Map<Integer, BodyInfo> bodies, Map<Integer, double[]> memo,
            int primaryStarId) {
        if (bodies == null || memo == null || primaryStarId < 0) {
            return -1;
        }
        if (innerArrivalStellarPairBarycentreBodyId(bodies) >= 0) {
            int outerId = hierarchicalOuterBranchStarIdByHelio(bodies, primaryStarId);
            int innerId = hierarchicalInnerBranchStarIdByHelio(bodies, primaryStarId, outerId);
            if (innerId >= 0) {
                return innerId;
            }
        }
        boolean hierarchical = isHierarchicalWideBinary(bodies);
        BodyInfo primary = bodies.get(Integer.valueOf(primaryStarId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        int bestId = -1;
        double bestSep = -1.0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (id == primaryStarId) {
                continue;
            }
            boolean companionStar = isMapStellarBody(e.getValue())
                    || (hierarchical && isStellarBody(e.getValue()));
            if (!companionStar) {
                continue;
            }
            int sharedNull = journalNullIdFromRefs(e.getValue());
            if (sharedNull > 0 && isPlanetBinaryNullParentId(sharedNull, bodies)
                    && referencesJournalNull(e.getValue(), sharedNull)
                    && !isHierarchicalCompanionBranchStarMisParentedToPrimary(e.getValue(), primaryStarId, bodies)) {
                continue;
            }
            if (isWideBinaryPrimaryBranchBody(id, primaryStarId, bodies)) {
                continue;
            }
            double dC = e.getValue().getDistanceLs();
            if (!Double.isFinite(dC) || !Double.isFinite(dP)) {
                continue;
            }
            double sep = Math.abs(dC - dP);
            if (sep > bestSep) {
                bestSep = sep;
                bestId = id;
            }
        }
        return bestId;
    }

    /**
     * Display radius of the mutual orbit around a planet-binary barycentre: max {@code |d_child − d_bary|} from
     * heliocentric FSS distances, or half the widest pair separation when those collapse to zero.
     */
    private static boolean isStellarDirectNullMember(BodyInfo b, Map<Integer, BodyInfo> bodies) {
        if (b == null) {
            return false;
        }
        if (isMapStellarBody(b) || isStellarBody(b)) {
            return true;
        }
        /*
         * Live cache may sync planet class onto B/C/D so {@link #isMapStellarBody} is false and starType is blank;
         * still treat single-letter BCD branch stars at a Null parent as mutual-orbit members (Eor Aowsy B+C at Null:3).
         */
        if (!isHierarchicalWideBinary(bodies)) {
            return false;
        }
        String sn = b.getShortName();
        if (sn == null || sn.isBlank()) {
            sn = b.getBodyName();
        }
        if (sn == null) {
            return false;
        }
        sn = sn.trim();
        if (sn.length() == 1) {
            char c = Character.toUpperCase(sn.charAt(0));
            return c >= 'B' && c <= 'Z';
        }
        return false;
    }

    private static boolean hasStellarDirectMemberAtNull(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        for (BodyInfo b : bodies.values()) {
            if (b == null || isMoonSatelliteBody(b, bodies) || b.getImmediateParentBodyId() != journalNullParentId) {
                continue;
            }
            if (isStellarDirectNullMember(b, bodies)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gas giant + brown dwarf (or similar) co-orbit at {@code Null:N} — not a wide-binary stellar pair and not two
     * co-orbit planets (e.g. Eol Prou VK-N d7-1976 bodies 8+9 at {@code Null:35}).
     */
    private static boolean isMixedPlanetStellarCoOrbitNull(int journalNullId, Map<Integer, BodyInfo> bodies) {
        if (journalNullId <= 0 || bodies == null || bodies.isEmpty()) {
            return false;
        }
        if (isNestedPlanetBinaryNullUnderOuterTrunk(journalNullId, bodies)) {
            return false;
        }
        if (isHierarchicalWideBinary(bodies) && (isNestedStellarInnerNullOfOuterPair(journalNullId, bodies)
                || isHierarchicalOuterStellarNullPair(journalNullId, bodies))) {
            return false;
        }
        if (countSharedNullHubMembers(journalNullId, bodies) < 2) {
            return false;
        }
        boolean hasPlanetMajor = false;
        boolean hasStellarMajor = false;
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow() || isMoonSatelliteBody(b, bodies)
                    || !referencesJournalNull(b, journalNullId)) {
                continue;
            }
            if (isStellarDirectNullMember(b, bodies)) {
                hasStellarMajor = true;
            } else if (isCoOrbitMajorBodyAtNull(b, journalNullId, bodies)) {
                hasPlanetMajor = true;
            }
        }
        return hasPlanetMajor && hasStellarMajor;
    }

    /**
     * Outer Null hosts one stellar major (D) plus an inner stellar binary Null (B+C at Null:3) — not a single mutual
     * ring shared with distant BCD giants.
     */
    private static final ThreadLocal<HashSet<Integer>> HIERARCHICAL_OUTER_NULL_PAIR_VISIT =
            ThreadLocal.withInitial(HashSet::new);

    /** One question about a body map: {@code body} (by identity) and {@code id} are its other arguments. */
    private record Question(String name, BodyInfo body, int id) {
    }

    /**
     * Answers from {@link BodyTopologyMemo} when possible. While {@link #HIERARCHICAL_OUTER_NULL_PAIR_VISIT} is
     * breaking a cycle, an answer can depend on where the cycle was entered, so those are neither kept nor reused.
     */
    private static <T> T remembered(Map<Integer, BodyInfo> bodies, Question question, Supplier<T> compute) {
        if (bodies == null || !HIERARCHICAL_OUTER_NULL_PAIR_VISIT.get().isEmpty()) {
            return compute.get();
        }
        return BodyTopologyMemo.forBodies(bodies).answer(question, compute);
    }

    private static boolean isHierarchicalOuterStellarNullPair(int outerNullId, Map<Integer, BodyInfo> bodies) {
        if (!isHierarchicalWideBinary(bodies) || outerNullId <= 0) {
            return false;
        }
        return remembered(bodies, new Question("isHierarchicalOuterStellarNullPair", null, outerNullId),
                () -> Boolean.valueOf(computeHierarchicalOuterStellarNullPair(outerNullId, bodies)))
                .booleanValue();
    }

    private static boolean computeHierarchicalOuterStellarNullPair(int outerNullId, Map<Integer, BodyInfo> bodies) {
        HashSet<Integer> visiting = HIERARCHICAL_OUTER_NULL_PAIR_VISIT.get();
        if (!visiting.add(Integer.valueOf(outerNullId))) {
            return false;
        }
        try {
            if (nestedStellarInnerNullIds(outerNullId, bodies).isEmpty()) {
                return false;
            }
            if (hasStellarDirectMemberAtNull(outerNullId, bodies)) {
                return true;
            }
            if (nestedStellarInnerNullIds(outerNullId, bodies).isEmpty()) {
                return false;
            }
            /*
             * Planet-binary hubs (Null:49 for BCD 2+3) are not outer stellar pairs even though Null:3 also exists as a
             * scan row. Four-star A+BCD cache case: infer outer pair only when this Null has no planet-binary majors.
             */
            if (isPlanetOnlyCoOrbitNullHub(outerNullId, bodies)
                    && countStellarDirectNullMembers(outerNullId, bodies) == 0) {
                return false;
            }
            /*
             * Four-star A+BCD: live cache may parent D to star A while ScanBaryCentre still has Null:2 vs inner Null:3
             * (B+C). Treat as outer pair when three branch stars exist and an inner stellar ScanBaryCentre is present.
             */
            return countNonPrimaryHierarchicalBranchStars(bodies) >= 3;
        } finally {
            visiting.remove(Integer.valueOf(outerNullId));
        }
    }

    /**
     * Inner Null ids hosting a stellar pair (e.g. B+C at Null:3 under outer Null:2). Uses {@code ScanBaryCentre} rows
     * when present and journal {@code immediateParentBodyId} refs when live cache rows are not loaded yet.
     */
    /**
     * Planet–planet binaries under a hierarchical outer Null trunk (e.g. BCD 2+3 at Null:49 under Null:2), not the
     * inner stellar pair (B+C at Null:3).
     */
    private static List<Integer> nestedPlanetBinaryNullIdsUnderOuterTrunk(int outerNullId, Map<Integer, BodyInfo> bodies) {
        ArrayList<Integer> out = new ArrayList<>();
        if (!isHierarchicalWideBinary(bodies) || outerNullId <= 0) {
            return out;
        }
        HashSet<Integer> candidates = new HashSet<>();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (e.getValue().isScanBarycentreRow()) {
                int rowId = e.getKey().intValue();
                if (rowId != outerNullId) {
                    candidates.add(Integer.valueOf(rowId));
                }
            }
        }
        for (Integer nullIdObj : candidates) {
            int nullId = nullIdObj.intValue();
            if (nullId == outerNullId || isNestedStellarInnerNullOfOuterPair(nullId, bodies)) {
                continue;
            }
            if (countStellarDirectNullMembers(nullId, bodies) >= 2) {
                continue;
            }
            /*
             * Planet-binary hubs under an outer stellar trunk (e.g. BCD 2+3 at Null:49). Do not call
             * {@link #isPlanetBinaryNullParentId} here — it reaches {@link #isBinaryMoonPairAtJournalNull} →
             * {@link #isMixedPlanetStellarCoOrbitNull} → {@link #isNestedPlanetBinaryNullUnderOuterTrunk} → this
             * method (Eol Prou WK-N d7-440 nested ScanBaryCentre rows).
             */
            if (!isCoOrbitMajorSharedNullHub(nullId, bodies) && !isSharedNullBarycentreId(nullId, bodies)) {
                continue;
            }
            out.add(Integer.valueOf(nullId));
        }
        Collections.sort(out);
        return out;
    }

    private static boolean isNestedPlanetBinaryNullUnderOuterTrunk(int nullId, Map<Integer, BodyInfo> bodies) {
        if (!isHierarchicalWideBinary(bodies) || nullId <= 0) {
            return false;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int outerNullId = e.getKey().intValue();
            if (!isHierarchicalOuterStellarNullPair(outerNullId, bodies)) {
                continue;
            }
            return nestedPlanetBinaryNullIdsUnderOuterTrunk(outerNullId, bodies).contains(Integer.valueOf(nullId));
        }
        return false;
    }

    private static List<Integer> nestedStellarInnerNullIds(int outerNullId, Map<Integer, BodyInfo> bodies) {
        ArrayList<Integer> inners = new ArrayList<>();
        if (!isHierarchicalWideBinary(bodies)) {
            return inners;
        }
        HashSet<Integer> candidates = new HashSet<>();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (e.getValue().isScanBarycentreRow()) {
                int rowId = e.getKey().intValue();
                if (rowId != outerNullId) {
                    candidates.add(Integer.valueOf(rowId));
                }
                continue;
            }
            int ip = e.getValue().getImmediateParentBodyId();
            if (ip > 0 && ip != outerNullId
                    && (isPlanetBinaryNullParentRef(ip, bodies) || isSharedNullBarycentreId(ip, bodies))) {
                candidates.add(Integer.valueOf(ip));
            }
        }
        for (Integer innerIdObj : candidates) {
            int innerId = innerIdObj.intValue();
            if (innerId == outerNullId) {
                continue;
            }
            if (countStellarDirectNullMembers(innerId, bodies) >= 2) {
                inners.add(Integer.valueOf(innerId));
                continue;
            }
            /*
             * Four-star B+C at ScanBaryCentre Null:3 under outer Null:2 — cache may parent B/C to star A so
             * countStellarDirectNullMembers(3) is 0; still align via {@link #alignHierarchicalOuterStellarNullPair}.
             */
            BodyInfo scanRow = bodies.get(Integer.valueOf(innerId));
            if (scanRow != null && scanRow.isScanBarycentreRow()
                    && innerId != outerNullId
                    && !isPlanetOnlyCoOrbitNullHub(innerId, bodies)
                    /*
                     * Outer trunk Null (e.g. Null:2 with D) must not nest under inner Null:3; cache-only inner B+C at
                     * Null:3 has zero stellar direct members when B/C rows parent to star A.
                     */
                    && countStellarDirectNullMembers(innerId, bodies) == 0
                    && countNonPrimaryHierarchicalBranchStars(bodies) >= 3) {
                inners.add(Integer.valueOf(innerId));
            }
        }
        return inners;
    }

    /** Mean heliocentric distance of stellar majors at a Null (excludes BCD giants on the same Null row). */
    private static double stellarNullHostDistanceLs(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        double sum = 0.0;
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (b == null || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            if (b.getImmediateParentBodyId() != journalNullParentId) {
                continue;
            }
            if (!isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            double d = b.getDistanceLs();
            if (Double.isFinite(d) && d > 0.0) {
                sum += d;
                n++;
            }
        }
        return n > 0 ? sum / n : Double.NaN;
    }

    private static double planetBinaryOuterStellarPairOrbitRadiusLs(int outerNullId, Map<Integer, BodyInfo> bodies) {
        double dOuter = stellarNullHostDistanceLs(outerNullId, bodies);
        if (!Double.isFinite(dOuter)) {
            dOuter = sharedNullBarycentreDistanceLs(outerNullId, bodies);
        }
        if (!Double.isFinite(dOuter)) {
            dOuter = planetBinaryBarycentreDistanceLsFromStar(outerNullId, bodies);
        }
        double maxSep = STELLAR_SHARED_NULL_MUTUAL_ORBIT_MIN_LS;
        for (Integer innerId : nestedStellarInnerNullIds(outerNullId, bodies)) {
            double dInner = stellarNullHostDistanceLs(innerId.intValue(), bodies);
            if (!Double.isFinite(dInner)) {
                dInner = sharedNullBarycentreDistanceLs(innerId.intValue(), bodies);
            }
            if (Double.isFinite(dInner) && Double.isFinite(dOuter)) {
                maxSep = Math.max(maxSep, Math.abs(dInner - dOuter));
            }
        }
        for (BodyInfo b : bodies.values()) {
            if (b == null || isMoonSatelliteBody(b, bodies) || b.getImmediateParentBodyId() != outerNullId) {
                continue;
            }
            if (!isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            double dC = b.getDistanceLs();
            if (Double.isFinite(dC) && Double.isFinite(dOuter)) {
                maxSep = Math.max(maxSep, Math.abs(dC - dOuter));
            }
        }
        return Math.max(maxSep, HIERARCHICAL_OUTER_STELLAR_PAIR_MIN_LS);
    }

    /** Centroid for hierarchical outer stellar pair mutual ring (D + inner Null hub, not BCD giants). */
    private static double[] planetBinaryStellarPairCentroidWorldXY(int outerNullId, Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions, int p0, int p1) {
        if (bodies == null || bodyWorldPositions == null) {
            return null;
        }
        double sx = 0.0;
        double sy = 0.0;
        int n = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (isMoonSatelliteBody(b, bodies) || b.getImmediateParentBodyId() != outerNullId) {
                continue;
            }
            if (!isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            double[] p = bodyWorldPositions.get(e.getKey());
            if (p == null || p.length <= Math.max(p0, p1)) {
                continue;
            }
            sx += worldAxisMetres(p, p0);
            sy += worldAxisMetres(p, p1);
            n++;
        }
        for (Integer innerId : nestedStellarInnerNullIds(outerNullId, bodies)) {
            int ik = planetBinaryBarycentreMapKey(innerId.intValue());
            double[] p = bodyWorldPositions.get(Integer.valueOf(ik));
            if (p == null || p.length <= Math.max(p0, p1)) {
                continue;
            }
            sx += worldAxisMetres(p, p0);
            sy += worldAxisMetres(p, p1);
            n++;
        }
        if (n < 2) {
            return null;
        }
        return new double[] { sx / n, sy / n };
    }

    /** Map-plane centroid of non-moon bodies sharing a Null barycentre (for mutual-orbit ring placement). */
    /** Current map-plane {@code (x, y)} of each planet-binary member at {@code journalNullParentId}. */
    private static List<double[]> planetBinaryMemberMapPlanePositions(int journalNullParentId,
            Map<Integer, BodyInfo> bodies, Map<Integer, double[]> bodyWorldPositions, int p0, int p1) {
        List<double[]> members = new ArrayList<>();
        if (bodies == null || bodyWorldPositions == null) {
            return members;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (b.isScanBarycentreRow()) {
                continue;
            }
            if (!referencesJournalNull(b, journalNullParentId)) {
                continue;
            }
            if (isPlanetBinaryCoMajorAtNull(b, journalNullParentId, bodies)) {
                // compact co-majors ({@code 1 b}/{@code 1 c} at Null:12 under gas giant {@code 1})
            } else if (isCoOrbitMajorSharedNullHub(journalNullParentId, bodies)) {
                if (!isCoOrbitMajorBodyAtNull(b, journalNullParentId, bodies)) {
                    continue;
                }
            } else if (isMoonSatelliteBody(b, bodies)
                    && !isBinaryMoonNullGroupMember(b, journalNullParentId, bodies)) {
                continue;
            }
            double[] p = bodyWorldPositions.get(e.getKey());
            if (p == null || p.length <= Math.max(p0, p1)) {
                continue;
            }
            double x = worldAxisMetres(p, p0);
            double y = worldAxisMetres(p, p1);
            if (!Double.isFinite(x) || !Double.isFinite(y)) {
                continue;
            }
            members.add(new double[] { x, y });
        }
        return members;
    }

    private static double[] planetBinaryMemberCentroidWorldXY(int journalNullParentId, Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions, int p0, int p1) {
        List<double[]> members = planetBinaryMemberMapPlanePositions(journalNullParentId, bodies,
                bodyWorldPositions, p0, p1);
        double sx = 0.0;
        double sy = 0.0;
        int n = 0;
        for (double[] m : members) {
            sx += m[0];
            sy += m[1];
            n++;
        }
        if (n < 2) {
            return null;
        }
        return new double[] { sx / n, sy / n };
    }

    /** Minimum drawn mutual-orbit radius for a stellar pair at a shared {@code ScanBaryCentre} (e.g. B+C at Null:3). */
    private static final double STELLAR_SHARED_NULL_MUTUAL_ORBIT_MIN_LS = 10.5;

    /**
     * Display floor for B+C at Null:3 when nested under Null:2 in a four-star hierarchy — journal separations are only
     * ~4 Ls but must read on the map beside 7500 Ls branch trunks.
     */
    private static final double HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS = 84.0;

    /** Display floor for D vs B+C hub at Null:2 (opposite sides of the outer mutual ring). */
    private static final double HIERARCHICAL_OUTER_STELLAR_PAIR_MIN_LS = 180.0;

    /** Agent/debug: display mutual-orbit radius (Ls) for Null:N. */
    public static double planetBinaryMutualOrbitRadiusLsPublic(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        return planetBinaryMutualOrbitRadiusLs(journalNullParentId, bodies);
    }

    public static boolean hierarchicalOuterStellarNullPairForDebug(int outerNullId, Map<Integer, BodyInfo> bodies) {
        return isHierarchicalOuterStellarNullPair(outerNullId, bodies);
    }

    public static int countStellarDirectNullMembersPublic(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        return countStellarDirectNullMembers(journalNullParentId, bodies);
    }

    /**
     * BCD 2+3 at Null:49 under Null:2: journal parent-relative separation (~tens of Ls), not heliocentric trunk scale.
     */
    private static double nestedPlanetBinaryMutualOrbitRadiusLs(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        int bKey = planetBinaryBarycentreMapKey(journalNullParentId);
        double maxHint = 0.0;
        double dBary = sharedNullBarycentreDistanceLs(journalNullParentId, bodies);
        if (!Double.isFinite(dBary)) {
            dBary = planetBinaryBarycentreDistanceLsFromStar(journalNullParentId, bodies);
        }
        double maxRadial = 0.0;
        double minD = Double.POSITIVE_INFINITY;
        double maxD = Double.NEGATIVE_INFINITY;
        int n = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (!referencesJournalNull(b, journalNullParentId)) {
                continue;
            }
            if (isMoonSatelliteBody(b, bodies) && !isBinaryMoonNullGroupMember(b, journalNullParentId, bodies)) {
                continue;
            }
            int mapId = e.getKey().intValue();
            double hintLs = journalOrbitRadiusLsFromParent(b, bKey, bodies, mapId);
            if (Double.isFinite(hintLs) && hintLs > 0.5) {
                maxHint = Math.max(maxHint, hintLs);
            }
            double dC = b.getDistanceLs();
            if (Double.isFinite(dC) && dC > 0.0) {
                n++;
                minD = Math.min(minD, dC);
                maxD = Math.max(maxD, dC);
                if (Double.isFinite(dBary)) {
                    maxRadial = Math.max(maxRadial, Math.abs(dC - dBary));
                }
            }
        }
        if (maxRadial < 0.5 && n >= 2 && Double.isFinite(minD) && Double.isFinite(maxD)) {
            maxRadial = Math.max(0.5, (maxD - minD) * 0.5);
        }
        double rad = Math.max(maxRadial, maxHint);
        return Math.max(rad, STELLAR_SHARED_NULL_MUTUAL_ORBIT_MIN_LS);
    }

    private static double planetBinaryMutualOrbitRadiusLs(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        if (isHierarchicalTripleStarMap(bodies) && journalNullParentId == hierarchicalTripleStellarNullId(bodies)) {
            return hierarchicalTripleStellarPairOrbitRadiusLs(journalNullParentId, bodies);
        }
        if (isHierarchicalOuterStellarNullPair(journalNullParentId, bodies)) {
            return planetBinaryOuterStellarPairOrbitRadiusLs(journalNullParentId, bodies);
        }
        if (isNestedPlanetBinaryNullUnderOuterTrunk(journalNullParentId, bodies)) {
            return nestedPlanetBinaryMutualOrbitRadiusLs(journalNullParentId, bodies);
        }
        if (isBinaryMoonPairAtJournalNull(journalNullParentId, bodies)) {
            double minD = Double.POSITIVE_INFINITY;
            double maxD = Double.NEGATIVE_INFINITY;
            for (BodyInfo b : bodies.values()) {
                if (b == null || !isBinaryMoonNullGroupMember(b, journalNullParentId, bodies)) {
                    continue;
                }
                double d = b.getDistanceLs();
                if (Double.isFinite(d)) {
                    minD = Math.min(minD, d);
                    maxD = Math.max(maxD, d);
                }
            }
            if (Double.isFinite(minD) && Double.isFinite(maxD)) {
                return Math.max(0.25, (maxD - minD) * 0.5);
            }
            return 0.5;
        }
        double dBary = sharedNullBarycentreDistanceLs(journalNullParentId, bodies);
        if (!Double.isFinite(dBary)) {
            dBary = planetBinaryBarycentreDistanceLsFromStar(journalNullParentId, bodies);
        }
        double maxRadial = 0.0;
        double minD = Double.POSITIVE_INFINITY;
        double maxD = Double.NEGATIVE_INFINITY;
        int n = 0;
        boolean allStellar = true;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (!referencesJournalNull(b, journalNullParentId)) {
                continue;
            }
            if (isMoonSatelliteBody(b, bodies) && !isBinaryMoonNullGroupMember(b, journalNullParentId, bodies)) {
                continue;
            }
            if (!isStellarDirectNullMember(b, bodies)) {
                allStellar = false;
            }
            double dC = b.getDistanceLs();
            if (!Double.isFinite(dC) || dC <= 0.0) {
                continue;
            }
            n++;
            minD = Math.min(minD, dC);
            maxD = Math.max(maxD, dC);
            if (Double.isFinite(dBary)) {
                maxRadial = Math.max(maxRadial, Math.abs(dC - dBary));
            }
        }
        if (maxRadial < 0.5 && n >= 2 && Double.isFinite(minD) && Double.isFinite(maxD)) {
            maxRadial = Math.max(0.5, (maxD - minD) * 0.5);
        }
        if (allStellar && n >= 2) {
            double rad = Math.max(maxRadial, STELLAR_SHARED_NULL_MUTUAL_ORBIT_MIN_LS);
            if (isNestedStellarInnerNullOfOuterPair(journalNullParentId, bodies)) {
                rad = Math.max(rad, HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS);
            }
            return rad;
        }
        if (isHierarchicalWideBinary(bodies) && n >= 2 && countStellarDirectNullMembers(journalNullParentId, bodies) >= 2) {
            double rad = Math.max(maxRadial, STELLAR_SHARED_NULL_MUTUAL_ORBIT_MIN_LS);
            if (isNestedStellarInnerNullOfOuterPair(journalNullParentId, bodies)) {
                rad = Math.max(rad, HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS);
            }
            return rad;
        }
        return Math.max(maxRadial, 1.0);
    }

    private static int countStellarDirectNullMembers(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (b == null || isMoonSatelliteBody(b, bodies) || b.getImmediateParentBodyId() != journalNullParentId) {
                continue;
            }
            if (isStellarDirectNullMember(b, bodies)) {
                n++;
            }
        }
        return n;
    }

    private static int countDirectNonMoonChildren(int hostMapId, Map<Integer, BodyInfo> bodies) {
        int n = 0;
        if (bodies == null || hostMapId < 0) {
            return n;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (e.getValue().getImmediateParentBodyId() == hostMapId
                    && !isMoonSatelliteBody(e.getValue(), bodies)) {
                n++;
            }
        }
        return n;
    }

    private static int planetBinarySiblingOrderIndex(int journalNullParentId, int mapBodyId,
            Map<Integer, BodyInfo> bodies) {
        int idx = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (isMoonSatelliteBody(b, bodies) || b.getImmediateParentBodyId() != journalNullParentId) {
                continue;
            }
            if (!isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            int k = e.getKey().intValue();
            if (k == mapBodyId) {
                return idx;
            }
            idx++;
        }
        return mapBodyId & 1;
    }

    /**
     * Each major on the display mutual-orbit circle ({@link #appendPlanetBinaryMutualOrbitRings}) in map axes.
     * Mutual phase uses each planet's journal {@code OrbitalPeriod} (mutual orbit); heliocentric barycentre motion
     * uses {@link #planetBinaryOuterOrbitalSource} ({@code ScanBaryCentre} period).
     */
    private static double[] planetBinaryOffsetFromBarycentreMetres(BodyInfo child, int mapBodyId,
            Map<Integer, BodyInfo> bodies,
            int journalNullId,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars,
            double[] starPosWorld,
            double[] baryPosWorld) {
        if (child == null) {
            return new double[] { 0.0, 0.0, 0.0 };
        }
        double mutualRingLs = planetBinaryMutualOrbitRadiusLs(journalNullId, bodies);
        double dBary = planetBinaryBarycentreDistanceLsFromStar(journalNullId, bodies);
        double dC = child.getDistanceLs();
        double radialLs = mutualRingLs;
        boolean stellarMember = isMapStellarBody(child) || isStellarBody(child);
        if (!stellarMember) {
            int bKey = planetBinaryBarycentreMapKey(journalNullId);
            double hintLs = journalOrbitRadiusLsFromParent(child, bKey, bodies, mapBodyId);
            if (isHierarchicalOuterStellarNullPair(journalNullId, bodies)) {
                double rOuter = planetBinaryOuterStellarPairOrbitRadiusLs(journalNullId, bodies);
                if (Double.isFinite(hintLs) && hintLs > 0.5) {
                    int moonSats = countDirectNonMoonChildren(mapBodyId, bodies);
                    if (hintLs > rOuter * 1.12 && moonSats >= 2) {
                        radialLs = hintLs;
                    } else {
                        radialLs = Math.min(rOuter * 0.95, Math.max(rOuter * 0.55, hintLs));
                    }
                }
            } else if (Double.isFinite(hintLs) && hintLs > 0.5) {
                radialLs = hintLs;
            }
        } else if (bodies == null || countMapStellarBodies(bodies) < 2) {
            if (Double.isFinite(dC) && Double.isFinite(dBary) && dC > 0.0) {
                radialLs = Math.max(mutualRingLs, Math.max(0.5, Math.abs(dC - dBary)));
            }
        }
        double r = radialLs * LIGHT_SECOND_METRES;
        /* freezeBarycentreStars is for wide-binary stellar barycentres, not mutual phase on this ring. */
        double phase = planetBinaryMutualPhaseRadians(child, journalNullId, mapBodyId, bodies, now);
        double[] out = new double[] { 0.0, 0.0, 0.0 };
        out[p0] = r * Math.cos(phase);
        out[p1] = r * Math.sin(phase);
        return out;
    }

    /**
     * Mutual-orbit phase on the drawn ring (map cos/sin) at {@code ω_mut = 2π/P_mutual} from the planet's journal
     * elements — independent of heliocentric barycentre motion ({@link #planetBinaryOuterOrbitalSource}).
     */
    private static double planetBinaryMutualPhaseRadians(BodyInfo child, int journalNullId, int mapBodyId,
            Map<Integer, BodyInfo> bodies, Instant now) {
        Instant t = now != null ? now : Instant.now();
        double M0 = angleRad(child.getMeanAnomaly());
        double pSec = orbitalPeriodSecondsForEvolution(child);
        if (!(pSec > 1e-6) || !Double.isFinite(pSec)) {
            return wrapToTwoPi(M0 + (planetBinarySiblingOrderIndex(journalNullId, mapBodyId, bodies) & 1) * Math.PI);
        }
        long epochMs = orbitalEpochMillisForEvolution(child);
        double dtSec = (t.toEpochMilli() - epochMs) / 1000.0;
        double n = (Math.PI * 2.0) / pSec;
        double mutualM = M0 + n * dtSec;
        return wrapToTwoPi(mutualM + (planetBinarySiblingOrderIndex(journalNullId, mapBodyId, bodies) & 1) * Math.PI);
    }

    /**
     * Journal {@code ScanBaryCentre} row for {@code Null:N} heliocentric elements (persisted in {@link CachedBody}).
     * Legacy caches without {@link BodyInfo#isScanBarycentreRow()} may still match via {@link #hasUsableOuterOrbitalElements}.
     */
    private static BodyInfo planetBinaryOuterOrbitalSource(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        if (journalNullParentId <= 0 || bodies == null) {
            return null;
        }
        BodyInfo row = bodies.get(Integer.valueOf(journalNullParentId));
        if (row != null && row.isScanBarycentreRow()) {
            return row;
        }
        BodyInfo sibling = firstPlanetBinarySibling(journalNullParentId, bodies);
        if (row != null && sibling != null && hasUsableOuterOrbitalElements(row, sibling)) {
            return row;
        }
        return null;
    }

    /** Pre-persistence row at {@code Null:N} with {@code P_outer} much longer than mutual {@code P_mutual}. */
    private static boolean hasUsableOuterOrbitalElements(BodyInfo candidate, BodyInfo mutualRef) {
        if (candidate == null || mutualRef == null) {
            return false;
        }
        double pOuter = orbitalPeriodSecondsForEvolution(candidate);
        double pMutual = orbitalPeriodSecondsForEvolution(mutualRef);
        return pOuter > 1e-6 && pMutual > 1e-6 && pOuter > pMutual * 1.5;
    }

    /** Ratio {@code P_outer / P_mutual} for debug (H10); {@code NaN} when unavailable. */
    public static double planetBinaryOuterToMutualPeriodRatio(int journalNullParentId, Map<Integer, BodyInfo> bodies) {
        BodyInfo outer = planetBinaryOuterOrbitalSource(journalNullParentId, bodies);
        BodyInfo sibling = firstPlanetBinarySibling(journalNullParentId, bodies);
        if (outer == null || sibling == null) {
            return Double.NaN;
        }
        double pOuter = orbitalPeriodSecondsForEvolution(outer);
        double pMutual = orbitalPeriodSecondsForEvolution(sibling);
        if (!(pOuter > 1e-6) || !(pMutual > 1e-6)) {
            return Double.NaN;
        }
        return pOuter / pMutual;
    }

    /**
     * Recover {@code Null:N} when cache still has {@code immediateParentBodyId = 0} (star) but a co-orbiting sibling
     * already stores the shared barycentre id (common after partial FSS before detailed scan).
     */
    /**
     * When cache wrongly parents a body to the arrival star, copy the {@code Null:N} id already stored on a
     * designation sibling (e.g. {@code BCD 4} still has parent {@code 2} while {@code BCD 1} was flattened to star A).
     */
    private static int inferNullParentFromDesignationSiblings(BodyInfo child, Map<Integer, BodyInfo> bodies,
            int mapBodyId) {
        if (child == null || bodies == null) {
            return -1;
        }
        String prefix = multiTokenDesignationPrefix(child);
        if (prefix == null) {
            return -1;
        }
        String prefixKey = prefix + " ";
        int bestNull = -1;
        int bestVotes = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getKey().intValue() == mapBodyId) {
                continue;
            }
            BodyInfo other = e.getValue();
            String otherName = firstNonBlank(other.getShortName(), other.getBodyName());
            if (otherName == null || !otherName.startsWith(prefixKey)) {
                continue;
            }
            int otherIp = other.getImmediateParentBodyId();
            if (otherIp <= 0 || (!isPlanetBinaryNullParentId(otherIp, bodies)
                    && !isPlanetBinaryNullParentRef(otherIp, bodies))) {
                continue;
            }
            int votes = 0;
            for (BodyInfo peer : bodies.values()) {
                if (peer != null && peer.getImmediateParentBodyId() == otherIp) {
                    String peerName = firstNonBlank(peer.getShortName(), peer.getBodyName());
                    if (peerName != null && peerName.startsWith(prefixKey)) {
                        votes++;
                    }
                }
            }
            if (votes > bestVotes || (votes == bestVotes && votes > 0 && otherIp < bestNull)) {
                bestVotes = votes;
                bestNull = otherIp;
            }
        }
        return bestNull;
    }

    /** Leading designation tokens before the major index, e.g. {@code BCD 1} → {@code BCD}. */
    public static String multiTokenDesignationPrefix(BodyInfo child) {
        String s = firstNonBlank(child.getShortName(), child.getBodyName());
        if (s == null) {
            return null;
        }
        int lastSpace = s.trim().lastIndexOf(' ');
        if (lastSpace <= 0) {
            return null;
        }
        String tail = s.trim().substring(lastSpace + 1);
        if (!tail.matches("\\d+[a-z]*")) {
            return null;
        }
        String head = s.trim().substring(0, lastSpace).trim();
        if (head.isEmpty() || head.length() == 1) {
            return null;
        }
        return head;
    }

    /**
     * Most common multi-token companion-trunk designation in a hierarchical wide binary ({@code BCD}, {@code ABC}, …).
     */
    public static String hierarchicalCompanionTrunkDesignationPrefix(Map<Integer, BodyInfo> bodies) {
        return remembered(bodies, new Question("hierarchicalCompanionTrunkDesignationPrefix", null, 0),
                () -> computeHierarchicalCompanionTrunkDesignationPrefix(bodies));
    }

    private static String computeHierarchicalCompanionTrunkDesignationPrefix(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || !isHierarchicalWideBinary(bodies)) {
            return null;
        }
        Map<String, Integer> counts = new HashMap<>();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (b.isScanBarycentreRow() || isMapStellarBody(b) || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            if (isWideBinaryPrimaryBranchBody(e.getKey().intValue(), bodies)) {
                continue;
            }
            String prefix = multiTokenDesignationPrefix(b);
            if (prefix != null && prefix.length() > 1) {
                counts.merge(prefix, 1, Integer::sum);
            }
        }
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> ce : counts.entrySet()) {
            if (ce.getValue().intValue() > bestCount) {
                bestCount = ce.getValue().intValue();
                best = ce.getKey();
            }
        }
        return bestCount > 0 ? best : null;
    }

    private static int inferPlanetBinaryNullParentId(BodyInfo child, Map<Integer, BodyInfo> bodies, int mapBodyId) {
        if (child == null || bodies == null) {
            return -1;
        }
        int ip = child.getImmediateParentBodyId();
        if (isPlanetBinaryNullParentRef(ip, bodies)) {
            if (isPlanetBinaryNullParentId(ip, bodies)) {
                return ip;
            }
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getValue() != null && e.getValue().getImmediateParentBodyId() == ip) {
                    return ip;
                }
            }
        }
        int primary = primaryAnchorBodyMapKey(bodies);
        if (ip != primary && ip != 0) {
            return -1;
        }
        Double period = child.getOrbitalPeriod();
        if (period == null || !Double.isFinite(period.doubleValue()) || period.doubleValue() <= 0.0) {
            return -1;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getKey().intValue() == mapBodyId) {
                continue;
            }
            BodyInfo other = e.getValue();
            if (isMapStellarBody(other) || isMoonSatelliteBody(other, bodies)) {
                continue;
            }
            int otherIp = other.getImmediateParentBodyId();
            if (otherIp > 0 && !bodies.containsKey(Integer.valueOf(otherIp))) {
                Double op = other.getOrbitalPeriod();
                if (op != null && Math.abs(op.doubleValue() - period.doubleValue()) < 0.01) {
                    return otherIp;
                }
            }
        }
        return -1;
    }

    private static double[] mapPlaneOffsetMetresAtHintLs(BodyInfo angleSource, double hintLs, Instant now,
            int p0, int p1, boolean freezeBarycentreStars) {
        if (angleSource == null || !Double.isFinite(hintLs) || hintLs <= 0.0) {
            return new double[] { 0.0, 0.0, 0.0 };
        }
        double r = hintLs * LIGHT_SECOND_METRES;
        double[] rest = pseudoOffsetMetres(angleSource, 0, null, -1);
        double px = worldAxisMetres(rest, p0);
        double py = worldAxisMetres(rest, p1);
        double pm = Math.hypot(px, py);
        if (!(pm > 1.0)) {
            px = 1.0;
            py = 0.0;
            pm = 1.0;
        }
        double ux = px / pm;
        double uy = py / pm;
        /* Planet-binary barycentre only — always evolve (playback freeze is for wide-binary barycentric stars). */
        double M = evolvedMeanAnomalyRadians(angleSource, now != null ? now : Instant.now());
        double cosM = Math.cos(M);
        double sinM = Math.sin(M);
        double ox = (ux * cosM - uy * sinM) * r;
        double oy = (ux * sinM + uy * cosM) * r;
        double[] out = new double[] { 0.0, 0.0, 0.0 };
        out[p0] = ox;
        out[p1] = oy;
        return out;
    }

    private static void appendPlanetBinaryBarycentreRingsAtStar(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int starId,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg) {
        if (out == null || bodies == null || bodyWorldPositions == null || starId < 0) {
            return;
        }
        HashSet<Integer> nullParents = new HashSet<>();
        collectPlanetBinaryNullParentIds(bodies, nullParents);
        double[] starPos = bodyWorldPositions.get(Integer.valueOf(starId));
        int needLen = Math.max(p0, p1) + 1;
        if (starPos == null || starPos.length < needLen) {
            return;
        }
        for (Integer nullIdObj : nullParents) {
            int nullId = nullIdObj.intValue();
            if (!isPlanetBinaryNullParentId(nullId, bodies) || isBinaryMoonPairAtJournalNull(nullId, bodies)) {
                continue;
            }
            if (countMapStellarBodies(bodies) >= 2) {
                int hubKey = planetBinaryBarycentreMapKey(nullId);
                int hierarchyStar = planetBinaryBarycentreHierarchyParentMapKey(hubKey, bodies);
                if (hierarchyStar != starId) {
                    if (!isCoOrbitMajorSharedNullHub(nullId, bodies)
                            || starId != primaryAnchorBodyMapKey(bodies)) {
                        continue;
                    }
                }
            }
            double distLs = planetBinaryBarycentreDistanceLsFromStar(nullId, bodies);
            if (isHierarchicalWideBinary(bodies) && Double.isFinite(distLs)
                    && distLs > HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS) {
                distLs = HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS;
            }
            if (!Double.isFinite(distLs) || distLs < 2.0) {
                continue;
            }
            double radM = distLs * LIGHT_SECOND_METRES;
            int n = legacyN;
            if (useScreenChord && Double.isFinite(scalePixelsPerMetre) && scalePixelsPerMetre > 0.0) {
                n = segmentCountForScreenChord(scalePixelsPerMetre, Math.PI * 2.0 * radM, legacyN);
            }
            n = Math.max(12, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, n));
            double[] wx = new double[n];
            double[] wy = new double[n];
            fillMapPlaneCircleVertices(wx, wy, starPos, radM, p0, p1, viewTiltDeg);
            int ringId = PLANET_BINARY_OUTER_ORBIT_RING_ID_BASE - nullId;
            out.add(new OrbitPolylineWorldXY(ringId, wx, wy, false,
                    hubFadeAnchorVertexIndices(bodyWorldPositions, nullId, starPos, p0, p1, n)));
        }
    }

    /** Single fade anchor at the barycentre hub's current map-plane bearing from the ring centre; null if unknown. */
    private static int[] hubFadeAnchorVertexIndices(Map<Integer, double[]> bodyWorldPositions, int nullId,
            double[] centerPos, int p0, int p1, int n) {
        double[] hubPos = bodyWorldPositions.get(Integer.valueOf(planetBinaryBarycentreMapKey(nullId)));
        int needLen = Math.max(p0, p1) + 1;
        if (hubPos == null || hubPos.length < needLen || centerPos == null || centerPos.length < needLen) {
            return null;
        }
        double dx = worldAxisMetres(hubPos, p0) - worldAxisMetres(centerPos, p0);
        double dy = worldAxisMetres(hubPos, p1) - worldAxisMetres(centerPos, p1);
        if (!Double.isFinite(dx) || !Double.isFinite(dy) || Math.hypot(dx, dy) < 1.0) {
            return null;
        }
        return new int[] { ringVertexIndexAtMapPlaneAngle(Math.atan2(dy, dx), n) };
    }

    /**
     * Binary icy moons ({@code 7 d}/{@code 7 e} at Null:32): barycentre orbits the host gas giant, not the star.
     */
    private static void appendBinaryMoonBarycentreRingsAtHostPlanets(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg) {
        if (out == null || bodies == null || bodyWorldPositions == null) {
            return;
        }
        HashSet<Integer> nullParents = new HashSet<>();
        collectPlanetBinaryNullParentIds(bodies, nullParents);
        int needLen = Math.max(p0, p1) + 1;
        for (Integer nullIdObj : nullParents) {
            int nullId = nullIdObj.intValue();
            if (!isBinaryMoonPairAtJournalNull(nullId, bodies)) {
                continue;
            }
            int hostId = binaryMoonHostPlanetMapKey(nullId, bodies);
            if (hostId < 0) {
                continue;
            }
            double[] hostPos = bodyWorldPositions.get(Integer.valueOf(hostId));
            if (hostPos == null || hostPos.length < needLen) {
                continue;
            }
            double radLs = binaryMoonBarycentreOrbitRadiusLs(nullId, bodies);
            if (!Double.isFinite(radLs) || radLs < 0.5) {
                continue;
            }
            double radM = radLs * LIGHT_SECOND_METRES;
            int n = legacyN;
            if (useScreenChord && Double.isFinite(scalePixelsPerMetre) && scalePixelsPerMetre > 0.0) {
                n = segmentCountForScreenChord(scalePixelsPerMetre, Math.PI * 2.0 * radM, legacyN);
            }
            n = Math.max(12, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, n));
            double[] wx = new double[n];
            double[] wy = new double[n];
            fillMapPlaneCircleVertices(wx, wy, hostPos, radM, p0, p1, viewTiltDeg);
            int ringId = PLANET_BINARY_OUTER_ORBIT_RING_ID_BASE - nullId;
            out.add(new OrbitPolylineWorldXY(ringId, wx, wy, false,
                    hubFadeAnchorVertexIndices(bodyWorldPositions, nullId, hostPos, p0, p1, n)));
        }
    }

    /** One mutual-orbit ring per planet-binary barycentre (members share the same curve in the generic loop). */
    private static void appendPlanetBinaryMutualOrbitRings(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg,
            boolean trueScaleCapMutualRadius) {
        if (out == null || bodies == null || bodyWorldPositions == null) {
            return;
        }
        HashSet<Integer> nullParents = new HashSet<>();
        collectPlanetBinaryNullParentIds(bodies, nullParents);
        int needLen = Math.max(p0, p1) + 1;
        for (Integer nullIdObj : nullParents) {
            int nullId = nullIdObj.intValue();
            if (!isSharedNullBarycentreId(nullId, bodies) && !isPlanetBinaryNullParentId(nullId, bodies)) {
                continue;
            }
            int innerArrivalBary = innerArrivalStellarPairBarycentreBodyId(bodies);
            if (innerArrivalBary >= 0 && nullId == innerArrivalBary) {
                continue;
            }
            int bKey = planetBinaryBarycentreMapKey(nullId);
            double[] centerWorld = planetBinaryMutualRingCenterWorldMetres(nullId, bodies, bodyWorldPositions,
                    p0, p1, needLen);
            if (centerWorld == null) {
                continue;
            }
            double radM = planetBinaryMutualOrbitRadiusLs(nullId, bodies) * LIGHT_SECOND_METRES;
            if (!trueScaleCapMutualRadius) {
                double memberRadM = planetBinaryMutualRingMemberRadiusMetres(nullId, bodies, bodyWorldPositions,
                        centerWorld, p0, p1, needLen);
                if (Double.isFinite(memberRadM) && memberRadM > radM) {
                    radM = memberRadM;
                }
            }
            if (!Double.isFinite(radM) || radM < MIN_FALLBACK_ORBIT_RADIUS_METRES) {
                continue;
            }
            int n = legacyN;
            if (useScreenChord && Double.isFinite(scalePixelsPerMetre) && scalePixelsPerMetre > 0.0) {
                n = segmentCountForScreenChord(scalePixelsPerMetre, Math.PI * 2.0 * radM, legacyN);
            }
            n = Math.max(12, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, n));
            double[] wx = new double[n];
            double[] wy = new double[n];
            fillMapPlaneCircleVertices(wx, wy, centerWorld, radM, p0, p1, viewTiltDeg);
            List<double[]> members = planetBinaryMemberMapPlanePositions(nullId, bodies, bodyWorldPositions,
                    p0, p1);
            int[] fadeAnchors = null;
            if (!members.isEmpty()) {
                double ccx = worldAxisMetres(centerWorld, p0);
                double ccy = worldAxisMetres(centerWorld, p1);
                fadeAnchors = new int[members.size()];
                for (int mi = 0; mi < members.size(); mi++) {
                    double[] m = members.get(mi);
                    fadeAnchors[mi] = ringVertexIndexAtMapPlaneAngle(Math.atan2(m[1] - ccy, m[0] - ccx), n);
                }
            }
            out.add(new OrbitPolylineWorldXY(PLANET_BINARY_MUTUAL_ORBIT_RING_ID_BASE - nullId, wx, wy, false,
                    fadeAnchors));
        }
    }

    /** 3D centre for a planet-binary mutual guide ring (hub position, else member mean). */
    private static double[] planetBinaryMutualRingCenterWorldMetres(int nullId,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int needLen) {
        if (bodies == null || bodyWorldPositions == null) {
            return null;
        }
        int bKey = planetBinaryBarycentreMapKey(nullId);
        double[] baryPos = bodyWorldPositions.get(Integer.valueOf(bKey));
        boolean nestedPlanetPair = isNestedPlanetBinaryNullUnderOuterTrunk(nullId, bodies);
        if (nestedPlanetPair && baryPos != null && baryPos.length >= needLen) {
            return baryPos;
        }
        if (baryPos != null && baryPos.length >= needLen
                && Double.isFinite(worldAxisMetres(baryPos, p0))
                && Double.isFinite(worldAxisMetres(baryPos, p1))) {
            return baryPos;
        }
        List<Integer> memberKeys = new ArrayList<>();
        boolean outerStellarPair = isHierarchicalOuterStellarNullPair(nullId, bodies);
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (isMoonSatelliteBody(b, bodies) || b.getImmediateParentBodyId() != nullId) {
                continue;
            }
            if (outerStellarPair && !isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            memberKeys.add(e.getKey());
        }
        if (outerStellarPair) {
            for (Integer innerId : nestedStellarInnerNullIds(nullId, bodies)) {
                memberKeys.add(Integer.valueOf(planetBinaryBarycentreMapKey(innerId.intValue())));
            }
        }
        return meanWorldMetresForBodyIds(bodyWorldPositions, memberKeys);
    }

    /**
     * Largest map-plane separation from {@code centerWorld} to majors on this Null mutual ring — matches
     * {@link #planetBinaryOffsetFromBarycentreMetres} radial placement so zoomed-in strokes pass through dots.
     */
    private static double planetBinaryMutualRingMemberRadiusMetres(int nullId,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            double[] centerWorld,
            int p0,
            int p1,
            int needLen) {
        if (bodies == null || bodyWorldPositions == null || centerWorld == null
                || centerWorld.length < needLen) {
            return Double.NaN;
        }
        double cx = worldAxisMetres(centerWorld, p0);
        double cy = worldAxisMetres(centerWorld, p1);
        if (!Double.isFinite(cx) || !Double.isFinite(cy)) {
            return Double.NaN;
        }
        double maxR = 0.0;
        boolean any = false;
        boolean outerStellarPair = isHierarchicalOuterStellarNullPair(nullId, bodies);
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (isMoonSatelliteBody(b, bodies)) {
                if (!isBinaryMoonNullGroupMember(b, nullId, bodies)) {
                    continue;
                }
            } else if (b.getImmediateParentBodyId() != nullId) {
                continue;
            }
            if (outerStellarPair && !isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            double[] pos = bodyWorldPositions.get(e.getKey());
            if (pos == null || pos.length < needLen) {
                continue;
            }
            double r = Math.hypot(worldAxisMetres(pos, p0) - cx, worldAxisMetres(pos, p1) - cy);
            if (Double.isFinite(r) && r > maxR) {
                maxR = r;
                any = true;
            }
        }
        return any ? maxR : Double.NaN;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return null;
    }

    private static int findBodyIdByDesignation(Map<Integer, BodyInfo> bodies, String designation) {
        return findBodyIdByDesignationIgnoreCase(bodies, designation, false);
    }

    private static int findBodyIdByDesignationIgnoreCase(Map<Integer, BodyInfo> bodies, String designation,
            boolean ignoreCase) {
        if (designation == null || designation.isBlank()) {
            return -1;
        }
        String d = designation.trim();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            String sn = e.getValue().getShortName();
            if (sn == null) {
                continue;
            }
            sn = sn.trim();
            boolean match = ignoreCase ? sn.equalsIgnoreCase(d) : sn.equals(d);
            if (match) {
                return e.getKey().intValue();
            }
        }
        return -1;
    }

    /**
     * Like {@link #findBodyIdByDesignationIgnoreCase} but also matches full {@link BodyInfo#getBodyName()} tails
     * {@code " …B 1"} when the stored short name still includes the system prefix (cache / EDSM / name mismatch).
     */
    private static int findBodyIdByDesignationTailMatch(Map<Integer, BodyInfo> bodies, String designation,
            boolean ignoreCase) {
        if (bodies == null || designation == null || designation.isBlank()) {
            return -1;
        }
        String d = designation.trim();
        int exact = findBodyIdByDesignationIgnoreCase(bodies, d, ignoreCase);
        if (exact >= 0) {
            return exact;
        }
        String spacePlus = " " + d;
        int bestId = -1;
        int bestLen = Integer.MAX_VALUE;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            String sn = firstNonBlank(e.getValue().getShortName(), e.getValue().getBodyName());
            if (sn == null || sn.isBlank()) {
                continue;
            }
            sn = sn.trim();
            if (endsWithSpaceThenDesignation(sn, spacePlus, ignoreCase) && sn.length() < bestLen) {
                bestLen = sn.length();
                bestId = e.getKey().intValue();
            }
        }
        return bestId;
    }

    /** {@code full} ends with {@code spacePlusDesignation} (e.g. {@code " Foo B 1"}) with a space boundary. */
    private static boolean endsWithSpaceThenDesignation(String full, String spacePlusDesignation,
            boolean ignoreCase) {
        if (full == null || spacePlusDesignation == null || spacePlusDesignation.length() < 2
                || !spacePlusDesignation.startsWith(" ")) {
            return false;
        }
        if (full.length() < spacePlusDesignation.length()) {
            return false;
        }
        String tail = full.substring(full.length() - spacePlusDesignation.length());
        boolean eq = ignoreCase ? tail.equalsIgnoreCase(spacePlusDesignation) : tail.equals(spacePlusDesignation);
        if (!eq) {
            return false;
        }
        int before = full.length() - spacePlusDesignation.length();
        return before == 0 || full.charAt(before - 1) == ' ';
    }

    private static boolean isStellarBody(BodyInfo b) {
        return b != null && b.getStarType() != null && !b.getStarType().isBlank();
    }

    /** Elite labels gas giants with a Sudarsky {@link BodyInfo#getStarType()} — exclude {@code … A 1} style bodies. */
    private static boolean hasPlanetStyleDesignation(BodyInfo b) {
        String s = firstNonBlank(b.getShortName(), b.getBodyName());
        if (s == null) {
            return false;
        }
        return parseTrailingStarBodyDesignation(s) != null;
    }

    /**
     * Bodies Elite tags with {@link BodyInfo#getStarType()} for Sudarsky gas-giant classes but that still have
     * planetary atmosphere/class (e.g. c16-241 body 6). Must not use stellar Kepler rings or barycentre-star logic.
     */
    private static boolean hasJournalPlanetClass(BodyInfo b) {
        if (b == null) {
            return false;
        }
        String pc = b.getPlanetClass();
        return pc != null && !pc.isBlank();
    }

    private static boolean hasPlanetarySurfaceOrAtmosphere(BodyInfo b) {
        if (b == null) {
            return false;
        }
        if (hasJournalPlanetClass(b)) {
            return true;
        }
        if (isStellarBody(b)) {
            return false;
        }
        String atmo = firstNonBlank(b.getAtmosphere(), b.getAtmoOrType());
        return atmo != null && !atmo.isBlank();
    }

    /**
     * FSS discovery sometimes fills {@link BodyInfo#getStarType()} with Elite’s Sudarsky gas-giant label before
     * {@code PlanetClass} / atmosphere arrive — counting that world as the second stellar body trips wide-binary
     * flattening and breaks the plan map / ship anchor (see TT-X thin partial scans).
     */
    private static boolean isSudarskyGasGiantStarTypeHold(BodyInfo b) {
        if (b == null) {
            return false;
        }
        String st = b.getStarType();
        if (st == null || st.isBlank()) {
            return false;
        }
        String sl = st.toLowerCase(Locale.ROOT);
        return sl.contains("sudarsky") || sl.contains("gas giant");
    }

    /** Planetary ring belt scan rows ({@code 5 A Ring}) — not map dots; ring art stays on the host planet. */
    public static boolean isPlanetaryRingMapBody(BodyInfo b) {
        if (b == null || b.isScanBarycentreRow()) {
            return false;
        }
        String name = b.getBodyName();
        if (name == null || name.isBlank()) {
            name = b.getShortName();
        }
        if (name != null) {
            String n = name.trim().toLowerCase(Locale.ROOT);
            if (n.contains("planetary ring") || n.contains("planetaryring")) {
                return true;
            }
            if (n.contains("belt cluster") || n.contains("belt ")) {
                return true;
            }
            if (n.contains(" ring") || n.endsWith("ring")) {
                return true;
            }
        }
        String planetClass = b.getPlanetClass();
        if (planetClass != null) {
            String pc = planetClass.trim().toLowerCase(Locale.ROOT);
            return pc.contains("planetary ring") || pc.contains("planetaryring");
        }
        return false;
    }

    /** True stars for map/UI, not Sudarsky-class gas giants (starType + atmosphere/planet class). */
    public static boolean isMapStellarBody(BodyInfo b) {
        if (b == null || hasPlanetStyleDesignation(b)) {
            return false;
        }
        /*
         * Sudarsky / gas giant in starType alone must never count as stellar even when planet class is not synced yet.
         */
        if (isSudarskyGasGiantStarTypeHold(b)) {
            return false;
        }
        /* Primary row often keeps the system name as short name until FSS fills {@code starType}. */
        if (isPrimaryStarBodyByName(b)) {
            return true;
        }
        /*
         * Scan rows copy spectral type into {@link BodyInfo#getAtmoOrType()} for the table ({@code K}, {@code M}, …).
         * That must not disqualify the star via {@link #hasPlanetarySurfaceOrAtmosphere}.
         */
        if (isStellarBody(b) && !hasJournalPlanetClass(b)) {
            return true;
        }
        if (isSpectralClassAtmosphereOnly(b)) {
            double d = b.getDistanceLs();
            if (Double.isFinite(d) && d <= 1.0) {
                return true;
            }
        }
        if (hasPlanetarySurfaceOrAtmosphere(b)) {
            return false;
        }
        if (isStellarBody(b)) {
            return true;
        }
        /* FSS rows like short name {@code A} / {@code B} with spectral type in the table but no {@code starType} yet. */
        String sn = firstNonBlank(b.getShortName(), b.getBodyName());
        if (sn != null) {
            sn = sn.trim();
            if (sn.length() == 1) {
                char c = sn.charAt(0);
                if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<Integer> barycentricMapStellarIds(Map<Integer, BodyInfo> bodies) {
        List<Integer> ids = new ArrayList<>();
        if (bodies == null) {
            return ids;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (!isMapStellarBody(e.getValue())) {
                continue;
            }
            if (orbitsWideBinarySystemBarycentre(e.getValue(), bodies, e.getKey().intValue())) {
                ids.add(e.getKey());
            }
        }
        return ids;
    }

    /**
     * Stellar body orbiting the wide-binary system barycentre (parent {@code -1}), not an inner {@code ScanBaryCentre}
     * row ({@link #planetBinaryBarycentreMapKey}).
     */
    public static boolean orbitsWideBinarySystemBarycentre(BodyInfo body, Map<Integer, BodyInfo> bodies, int mapBodyId) {
        if (body == null || bodies == null) {
            return false;
        }
        int p = resolveOrbitParentBodyId(body, bodies, mapBodyId);
        return p < 0 && !isPlanetBinaryBarycentreMapKey(p);
    }

    /**
     * Shift all positions so the map-plane centroid of barycentric stars (A/B orbiting Null) is at the origin — neither
     * star sits in the middle of the view by default.
     */
    public static void recenterBinaryBarycentreInMapPlane(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int mapProjA0,
            int mapProjA1) {
        if (positions == null || positions.isEmpty() || bodies == null) {
            return;
        }
        List<Integer> stars = barycentricMapStellarIds(bodies);
        if (stars.isEmpty()) {
            return;
        }
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return;
        }
        double sumX = 0.0;
        double sumY = 0.0;
        int n = 0;
        for (Integer sid : stars) {
            double[] p = positions.get(sid);
            if (p == null || p.length <= Math.max(a0, a1)) {
                continue;
            }
            double x = worldAxisMetres(p, a0);
            double y = worldAxisMetres(p, a1);
            if (Double.isFinite(x) && Double.isFinite(y)) {
                sumX += x;
                sumY += y;
                n++;
            }
        }
        if (n < 1) {
            return;
        }
        double cx = sumX / n;
        double cy = sumY / n;
        if (!Double.isFinite(cx) || !Double.isFinite(cy)) {
            return;
        }
        for (Map.Entry<Integer, double[]> e : positions.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            double[] p = e.getValue();
            if (p.length <= Math.max(a0, a1)) {
                continue;
            }
            double x = worldAxisMetres(p, a0) - cx;
            double y = worldAxisMetres(p, a1) - cy;
            double[] shifted = Arrays.copyOf(p, Math.max(3, p.length));
            shifted[a0] = x;
            shifted[a1] = y;
            positions.put(e.getKey(), shifted);
        }
    }

    /**
     * Display orbit radius from journal {@link BodyInfo#getDistanceLs()}: for children of a mapped parent, use
     * {@code |child − parent|} because arrival distances are measured from the drop-in star, not each orbit parent
     * (companion-branch planets otherwise stack on star {@code B} at ~3300 Ls).
     */
    static double journalOrbitRadiusLsFromParent(BodyInfo child, int parentMapId, Map<Integer, BodyInfo> bodies,
            int mapBodyId) {
        if (child == null) {
            return Double.NaN;
        }
        if (bodies != null) {
            int nullId = isPlanetBinaryBarycentreMapKey(parentMapId)
                    ? journalNullIdFromPlanetBinaryBarycentreMapKey(parentMapId)
                    : parentMapId;
            if (isPlanetBinaryNullParentId(nullId, bodies)) {
                double dChild = child.getDistanceLs();
                double dBary = planetBinaryBarycentreDistanceLsFromStar(nullId, bodies);
                if (Double.isFinite(dChild) && Double.isFinite(dBary)) {
                    return Math.max(0.5, Math.abs(dChild - dBary));
                }
            }
        }
        double dC = child.getDistanceLs();
        if (!Double.isFinite(dC)) {
            return Double.NaN;
        }
        if (parentMapId >= 0 && bodies != null) {
            BodyInfo par = bodies.get(Integer.valueOf(parentMapId));
            if (par != null) {
                double dP = par.getDistanceLs();
                if (Double.isFinite(dP)) {
                    return Math.abs(dC - dP);
                }
            }
        }
        if (parentMapId < 0 && bodies != null && isStellarBody(child)) {
            int primaryId = primaryAnchorBodyMapKey(bodies);
            if (primaryId >= 0 && mapBodyId != primaryId) {
                BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
                if (primary != null) {
                    double dP = primary.getDistanceLs();
                    if (Double.isFinite(dP)) {
                        return Math.abs(dC - dP);
                    }
                }
            }
        }
        return Math.abs(dC);
    }

    /**
     * Planet-hosted moons: optional minimum on-screen orbit radius (see {@link #orbitPolylinesWorldMetresXY} moon-min flag).
     */
    private static double enforceMinMoonOrbitRadiusMetres(BodyInfo child, int parentMapId, Map<Integer, BodyInfo> bodies,
            double radiusM, double scalePixelsPerMetre) {
        if (!(radiusM > 0.0) || !Double.isFinite(radiusM) || bodies == null || child == null) {
            return radiusM;
        }
        if (!(scalePixelsPerMetre > 0.0) || !Double.isFinite(scalePixelsPerMetre)) {
            return radiusM;
        }
        if (!isMoonSatelliteBody(child, bodies) || parentMapId < 0) {
            return radiusM;
        }
        BodyInfo parent = bodies.get(Integer.valueOf(parentMapId));
        if (parent == null || isMapStellarBody(parent)) {
            return radiusM;
        }
        double minM = MIN_MOON_ORBIT_SCREEN_RADIUS_PX / scalePixelsPerMetre;
        return minM > radiusM ? minM : radiusM;
    }

    /**
     * Guide ring radius for map strokes: journal parent-relative distance when known, else projected separation
     * from the parent's current position.
     */
    private static double[] orbitRadiusBodyPosition(Map<Integer, double[]> livePositions,
            Map<Integer, double[]> radiusReferencePositions, Integer bodyId) {
        if (radiusReferencePositions != null && bodyId != null) {
            double[] ref = radiusReferencePositions.get(bodyId);
            if (ref != null) {
                return ref;
            }
        }
        return livePositions != null && bodyId != null ? livePositions.get(bodyId) : null;
    }

    private static double[] orbitRadiusParentPosition(Map<Integer, double[]> livePositions,
            Map<Integer, double[]> radiusReferencePositions, int parentMapId, double[] liveParentPos) {
        if (parentMapId >= 0) {
            double[] ref = orbitRadiusBodyPosition(livePositions, radiusReferencePositions,
                    Integer.valueOf(parentMapId));
            if (ref != null) {
                return ref;
            }
        }
        return liveParentPos;
    }

    private static double journalOrbitRadiusMetres(BodyInfo b, int parentMapId, Map<Integer, BodyInfo> bodies,
            int mapBodyId, double[] bodyPos, double[] parentPos, int p0, int p1) {
        double dx = worldAxisMetres(bodyPos, p0) - worldAxisMetres(parentPos, p0);
        double dy = worldAxisMetres(bodyPos, p1) - worldAxisMetres(parentPos, p1);
        double projM = Math.hypot(dx, dy);
        /*
         * Closed guide circles must pass through the placed body dot. Journal parent-relative distance can
         * disagree with map-plane placement after hierarchical align / planet-binary mutual rings.
         */
        if (projM >= MIN_FALLBACK_ORBIT_RADIUS_METRES) {
            return projM;
        }
        double hintLs = journalOrbitRadiusLsFromParent(b, parentMapId, bodies, mapBodyId);
        if (Double.isFinite(hintLs) && hintLs > 2.0) {
            return hintLs * LIGHT_SECOND_METRES;
        }
        if (bodies != null && countMapStellarBodies(bodies) >= 2 && branchStarOrbitHubId(bodies, parentMapId) >= 0
                && Double.isFinite(hintLs) && hintLs > 0.5) {
            return hintLs * LIGHT_SECOND_METRES;
        }
        return projM;
    }

    /** Planets/moons: if Kepler radius exceeds journal parent-relative arrival distance by more than this, use pseudo. */
    private static final double KEPLER_MAX_OVER_HINT_RATIO = 1.18;
    /**
     * When projected apoapsis/periapsis span in the map plane exceeds this ratio, stroke a guide circle instead
     * (FSS AutoScan often supplies barycentric / high-e elements that look like a spirograph on the 2D map).
     */
    private static final double KEPLER_STROKE_MAX_PROJ_SPREAD_RATIO = 1.42;
    /**
     * True-scale planets parented to a branch star: reject Kepler strokes whose centroid sits nearer the wide-binary
     * system barycentre than the resolved star (barycentric FSS elements drawn at the origin).
     */
    private static final double TRUE_SCALE_ORBIT_STROKE_BARY_CENTRE_MAX_FRAC_OF_PARENT = 0.58;
    /**
     * True-scale branch-star planets: when map-plane Kepler span exceeds this, redraw in the parent stellar frame
     * (inclination forced to the map plane) instead of a barycentric / edge-on needle.
     */
    private static final double TRUE_SCALE_BRANCH_PLANET_EDGE_ON_SPREAD_RATIO = 10.0;
    /** Reject needle-like 2D projections after parent-centred correction (edge-on + bad elements). */
    private static final double TRUE_SCALE_ORBIT_STROKE_MAX_PROJ_SPREAD_RATIO = 12.0;
    /**
     * After parent-frame correction, reject strokes whose centroid is still far from the branch star.
     */
    private static final double TRUE_SCALE_ORBIT_STROKE_MAX_PARENT_CENTRE_FRAC = 0.42;

    /**
     * Orbit strokes must match body placement. Journal SMA often describes a barycentric orbit while the
     * dot uses reconciled parent-relative distance; drawing the raw Kepler ellipse yields identical huge rings that
     * dedupe away — use the circular fallback through the body instead.
     */

    /**
     * Sample the closed Kepler curve in the map plane; reject strokes that swing between very different radii
     * (spirograph / star polygon) while the body dot sits at one journal distance.
     */
    /** Map-plane centre of wide-binary stellar barycentre (mean of barycentric stars), or origin when unknown. */
    private static double[] wideBinarySystemBarycentreMapPlaneXY(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> positions, int p0, int p1) {
        if (bodies == null || positions == null) {
            return new double[] { 0.0, 0.0 };
        }
        double sumX = 0.0;
        double sumY = 0.0;
        int count = 0;
        int needLen = Math.max(p0, p1) + 1;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !isMapStellarBody(e.getValue())) {
                continue;
            }
            int id = e.getKey().intValue();
            if (!orbitsWideBinarySystemBarycentre(e.getValue(), bodies, id)) {
                continue;
            }
            double[] pos = positions.get(e.getKey());
            if (pos == null || pos.length < needLen) {
                continue;
            }
            sumX += worldAxisMetres(pos, p0);
            sumY += worldAxisMetres(pos, p1);
            count++;
        }
        if (count == 0) {
            return new double[] { 0.0, 0.0 };
        }
        return new double[] { sumX / count, sumY / count };
    }

    /**
     * Post-process a model-authoritative Kepler ring for 2D map display. FSS often lists barycentric / high-e
     * elements that draw spirograph strokes through the parent star; replace with a journal-radius guide circle
     * (see {@code eol-prou-rl-z-c15-127.json} / {@code eol-prou-wb-z-c15-363.json} fixtures).
     */
    public static OrbitPolylineWorldXY displayOrbitPolylineFromModel(
            OrbitPolylineWorldXY keplerPoly,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> positions,
            int parentId,
            int proj0,
            int proj1,
            int viewTiltDeg) {
        if (keplerPoly == null || keplerPoly.wx == null || keplerPoly.wy == null || keplerPoly.wx.length < 3
                || bodies == null || positions == null) {
            return keplerPoly;
        }
        if (parentId < 0 && !isPlanetBinaryBarycentreMapKey(parentId)) {
            return keplerPoly;
        }
        int bodyId = keplerPoly.bodyId;
        BodyInfo body = bodies.get(Integer.valueOf(bodyId));
        if (body == null || body.isScanBarycentreRow() || isMapStellarBody(body)) {
            return keplerPoly;
        }
        double[] parentPos = mapDisplayOrbitParentPositionMetres(parentId, bodyId, bodies, positions);
        if (parentPos == null) {
            return keplerPoly;
        }
        boolean useGuideCircle = shouldUseJournalGuideCircle(body, bodies);
        if (!useGuideCircle && !isTrueScaleBranchStarPlanetStroke(body, parentId, bodies)
                && !keplerStrokePlausibleInMapView(body, parentId, bodies, bodyId, parentPos, keplerPoly.wx,
                        keplerPoly.wy, positions, proj0, proj1, viewTiltDeg)) {
            useGuideCircle = true;
        }
        if (!useGuideCircle) {
            return keplerPoly;
        }
        OrbitPolylineWorldXY circle = journalRadiusGuideCirclePolyline(bodyId, body, parentId, bodies, positions,
                parentPos, proj0, proj1, viewTiltDeg, keplerPoly.wx.length);
        return circle != null ? circle : keplerPoly;
    }

    /** Orbit stroke centre: model bary hub when present, else journal immediate parent (e.g. star for {@code Null:0}). */
    private static double[] mapDisplayOrbitParentPositionMetres(
            int parentMapId, int bodyMapId, Map<Integer, BodyInfo> bodies, Map<Integer, double[]> positions) {
        if (positions != null) {
            double[] direct = positions.get(Integer.valueOf(parentMapId));
            if (direct != null) {
                return direct;
            }
        }
        if (bodies == null || bodyMapId < 0) {
            return null;
        }
        BodyInfo child = bodies.get(Integer.valueOf(bodyMapId));
        if (child != null && child.getImmediateParentBodyId() >= 0 && positions != null) {
            double[] journalParent = positions.get(Integer.valueOf(child.getImmediateParentBodyId()));
            if (journalParent != null) {
                return journalParent;
            }
        }
        if (isPlanetBinaryBarycentreMapKey(parentMapId) && positions != null) {
            int starKey = centralStarMapKey(bodies);
            if (starKey >= 0) {
                return positions.get(Integer.valueOf(starKey));
            }
        }
        return parentMapId >= 0 && positions != null ? positions.get(Integer.valueOf(parentMapId)) : null;
    }

    private static OrbitPolylineWorldXY journalRadiusGuideCirclePolyline(
            int bodyId,
            BodyInfo body,
            int parentId,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> positions,
            double[] parentPos,
            int proj0,
            int proj1,
            int viewTiltDeg,
            int segments) {
        double[] bodyPos = positions.get(Integer.valueOf(bodyId));
        if (body == null || parentPos == null) {
            return null;
        }
        double rad = Double.NaN;
        if (shouldUseJournalGuideCircle(body, bodies)) {
            double hintLs = journalOrbitRadiusLsFromParent(body, parentId, bodies, bodyId);
            if (Double.isFinite(hintLs) && hintLs > 2.0) {
                rad = hintLs * LIGHT_SECOND_METRES;
            }
        }
        if (!Double.isFinite(rad)) {
            rad = mapViewGuideCircleRadiusMetres(body, parentId, bodies, bodyId, bodyPos, parentPos, proj0, proj1,
                    viewTiltDeg);
        }
        if (!Double.isFinite(rad) || rad < MIN_FALLBACK_ORBIT_RADIUS_METRES) {
            return null;
        }
        int n = Math.max(48, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, segments));
        double[] wx = new double[n];
        double[] wy = new double[n];
        fillMapPlaneCircleVertices(wx, wy, parentPos, rad, proj0, proj1, viewTiltDeg);
        return new OrbitPolylineWorldXY(bodyId, wx, wy, true);
    }

    /** Guide-circle radius in map view: separation of body and parent after projection, else journal parent-relative Ls. */
    private static double mapViewGuideCircleRadiusMetres(
            BodyInfo body,
            int parentId,
            Map<Integer, BodyInfo> bodies,
            int bodyId,
            double[] bodyPos,
            double[] parentPos,
            int proj0,
            int proj1,
            int viewTiltDeg) {
        if (bodyPos != null && parentPos != null) {
            double[] bodyView = MapViewProjection.projectFromPositionMetres(bodyPos, proj0, proj1, viewTiltDeg);
            double[] parentView = MapViewProjection.projectFromPositionMetres(parentPos, proj0, proj1, viewTiltDeg);
            if (Double.isFinite(bodyView[0]) && Double.isFinite(bodyView[1]) && Double.isFinite(parentView[0])
                    && Double.isFinite(parentView[1])) {
                double projM = Math.hypot(bodyView[0] - parentView[0], bodyView[1] - parentView[1]);
                if (projM >= MIN_FALLBACK_ORBIT_RADIUS_METRES) {
                    return projM;
                }
            }
        }
        return journalOrbitRadiusMetres(body, parentId, bodies, bodyId,
                bodyPos != null ? bodyPos : parentPos, parentPos, proj0, proj1);
    }

    /** Lone-star majors with very high FSS eccentricity: draw journal-radius circles, not raw Kepler spirographs. */
    private static boolean shouldUseJournalGuideCircle(BodyInfo child, Map<Integer, BodyInfo> bodies) {
        if (child == null || bodies == null || isMapStellarBody(child) || countMapStellarBodies(bodies) > 1) {
            return false;
        }
        if (child.getEccentricity() == null || Double.isNaN(child.getEccentricity().doubleValue())) {
            return false;
        }
        return child.getEccentricity().doubleValue() > 0.75;
    }

    /**
     * Same rejection rules as {@link #trueScalePlanetKeplerStrokePlausible}, but parent and stroke share
     * {@link MapViewProjection} coordinates (required when {@code viewTiltDeg} is non-zero).
     */
    private static boolean keplerStrokePlausibleInMapView(
            BodyInfo child,
            int parentMapId,
            Map<Integer, BodyInfo> bodies,
            int mapBodyId,
            double[] parentPos,
            double[] wx,
            double[] wy,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int viewTiltDeg) {
        if (child == null || parentPos == null || wx == null || wy == null || wx.length < 3) {
            return true;
        }
        double[] parentView = MapViewProjection.projectFromPositionMetres(parentPos, p0, p1, viewTiltDeg);
        if (!Double.isFinite(parentView[0]) || !Double.isFinite(parentView[1])) {
            return trueScalePlanetKeplerStrokePlausible(child, parentMapId, bodies, mapBodyId, parentPos, wx, wy,
                    bodyWorldPositions, p0, p1);
        }
        double[] viewParent = new double[] { parentView[0], parentView[1], 0.0 };
        return trueScalePlanetKeplerStrokePlausible(child, parentMapId, bodies, mapBodyId, viewParent, wx, wy,
                bodyWorldPositions, p0, p1);
    }

    /**
     * Lone-star systems: very high eccentricity FSS elements draw through the star; use journal-radius circles.
     */
    private static boolean loneStarHighEccentricityUseSchematicCircle(BodyInfo child, Map<Integer, BodyInfo> bodies) {
        return shouldUseJournalGuideCircle(child, bodies);
    }

    /**
     * Kepler sample for an orbit-stroke vertex: parent-relative scaling for star-hosted planets at true scale,
     * barycentre reconciliation for free-floating stellar offsets, else raw journal elements.
     */
    private static double[] mapStrokeKeplerDisplacementMetres(BodyInfo child, int parentMapId,
            Map<Integer, BodyInfo> bodies, int mapBodyId, double meanAnomalyRad, Instant strokeNow, int p0, int p1,
            double[] parentPos, Map<Integer, double[]> bodyWorldPositions, int viewTiltDeg, boolean trueScale) {
        if (child == null) {
            return null;
        }
        if (trueScale && !isMapStellarBody(child) && parentMapId >= 0 && bodies != null) {
            BodyInfo parent = bodies.get(Integer.valueOf(parentMapId));
            if (parent != null && isMapStellarBody(parent)
                    && (isTrueScaleBranchStarPlanetStroke(child, parentMapId, bodies)
                            || shouldApplySingleStarLayout(bodies))) {
                return trueScaleBranchPlanetKeplerDisplacementMetres(child, parentMapId, bodies, mapBodyId,
                        meanAnomalyRad, strokeNow, p0, p1, parentPos, bodyWorldPositions, viewTiltDeg);
            }
        }
        double[] rel = keplerDisplacementMetres(child, meanAnomalyRad);
        if (parentMapId < 0) {
            rel = reconcileOrbitalDisplacementWithJournalHint(child, parentMapId, bodies, mapBodyId, rel,
                    strokeNow);
        }
        return rel;
    }

    /**
     * True-scale majors orbiting a wide-binary branch star directly (A, B, …) — use parent-relative Kepler, not
     * display journal-radius circles.
     */
    private static boolean isTrueScaleBranchStarPlanetStroke(BodyInfo child, int parentMapId,
            Map<Integer, BodyInfo> bodies) {
        if (child == null || bodies == null || parentMapId < 0 || isMapStellarBody(child)
                || isPlanetBinaryBarycentreMapKey(parentMapId) || isMoonSatelliteBody(child, bodies)) {
            return false;
        }
        return branchStarOrbitHubId(bodies, parentMapId) >= 0;
    }

    /**
     * Parent-relative Kepler for true-scale primary-branch planets: reconcile journal distance, then if the 2D
     * projection is edge-on (high inclination / barycentric elements), redraw in the parent stellar frame (i=0).
     */
    private static double[] trueScaleBranchPlanetKeplerDisplacementMetres(BodyInfo child, int parentMapId,
            Map<Integer, BodyInfo> bodies, int mapBodyId, double M, Instant now, int p0, int p1,
            double[] parentPos, Map<Integer, double[]> bodyWorldPositions, int viewTiltDeg) {
        Double aObj = child.getSemiMajorAxisM();
        if (aObj == null || aObj.doubleValue() <= 0 || Double.isNaN(aObj.doubleValue())) {
            return null;
        }
        double hintLs = journalOrbitRadiusLsFromParent(child, parentMapId, bodies, mapBodyId);
        double hintM = Double.isFinite(hintLs) && hintLs > 2.0 ? hintLs * LIGHT_SECOND_METRES : Double.NaN;
        /* Full journal inclination; {@link #assignMapViewVertex} / view tilt project the 3D ellipse onto the map. */
        double[] rel = keplerDisplacementMetres(child, M);
        if (rel == null) {
            return null;
        }
        if (Double.isFinite(hintM)) {
            double a = aObj.doubleValue();
            double e = (child.getEccentricity() != null && !Double.isNaN(child.getEccentricity()))
                    ? clamp(child.getEccentricity().doubleValue(), 0, 0.999999)
                    : 0.0;
            /*
             * Uniform semi-major scaling to journal parent-relative distance. Orbit strokes are anchored on the
             * branch star ({@code parentPos + rel}); barycentric parent-relative subtraction would inject the
             * wide-binary separation (~10⁴ Ls) into every vertex.
             */
            double apo = a * (1.0 + e);
            double peri = a * Math.max(1e-12, 1.0 - e);
            if (Math.abs(a - hintM) > hintM * 0.08
                    || apo > hintM * KEPLER_MAX_OVER_HINT_RATIO
                    || peri < hintM * 0.12) {
                double scale = hintM / a;
                rel = new double[] { rel[0] * scale, rel[1] * scale, rel[2] * scale };
            }
        }
        return rel;
    }

    /**
     * Journal Kepler offsets are usually barycentric; subtract the parent star's offset from the wide-binary
     * barycentre so {@code parentPos + rel} places the parent at the orbit focus.
     */
    private static double[] parentRelativeKeplerDisplacementMetres(double[] relBarycentric, double[] parentPos,
            Map<Integer, BodyInfo> bodies, Map<Integer, double[]> bodyWorldPositions, int p0, int p1) {
        if (relBarycentric == null || parentPos == null) {
            return relBarycentric;
        }
        int needLen = Math.max(3, Math.max(p0, p1) + 1);
        double[] out = relBarycentric.length >= needLen ? relBarycentric.clone() : new double[needLen];
        if (relBarycentric.length < needLen) {
            System.arraycopy(relBarycentric, 0, out, 0, relBarycentric.length);
        }
        double[] bary = wideBinarySystemBarycentreMapPlaneXY(bodies, bodyWorldPositions, p0, p1);
        out[p0] = worldAxisMetres(relBarycentric, p0) - (worldAxisMetres(parentPos, p0) - bary[0]);
        out[p1] = worldAxisMetres(relBarycentric, p1) - (worldAxisMetres(parentPos, p1) - bary[1]);
        int dropped = 3 - p0 - p1;
        if (needLen > 2 && relBarycentric.length > dropped && parentPos.length > dropped) {
            out[dropped] = worldAxisMetres(relBarycentric, dropped) - worldAxisMetres(parentPos, dropped);
        }
        return out;
    }

    /**
     * True-scale branch planets must orbit the resolved star on the map, not the system barycentre from barycentric
     * journal elements.
     */
    private static boolean trueScalePlanetKeplerStrokePlausible(BodyInfo child, int parentMapId,
            Map<Integer, BodyInfo> bodies, int mapBodyId, double[] parentPos, double[] wx, double[] wy,
            Map<Integer, double[]> bodyWorldPositions, int p0, int p1) {
        if (child == null || parentPos == null || wx == null || wy == null || wx.length < 3
                || bodies == null || parentMapId < 0 || isPlanetBinaryBarycentreMapKey(parentMapId)) {
            return true;
        }
        BodyInfo parent = bodies.get(Integer.valueOf(parentMapId));
        if (parent == null || !isMapStellarBody(parent)) {
            return true;
        }
        double hintLs = journalOrbitRadiusLsFromParent(child, parentMapId, bodies, mapBodyId);
        if (!Double.isFinite(hintLs) || hintLs <= 2.0) {
            return true;
        }
        double hintM = hintLs * LIGHT_SECOND_METRES;
        double pcx = worldAxisMetres(parentPos, p0);
        double pcy = worldAxisMetres(parentPos, p1);
        double minR = Double.POSITIVE_INFINITY;
        double maxR = 0.0;
        for (int i = 0; i < wx.length; i++) {
            double r = Math.hypot(wx[i] - pcx, wy[i] - pcy);
            if (!Double.isFinite(r)) {
                continue;
            }
            minR = Math.min(minR, r);
            maxR = Math.max(maxR, r);
        }
        if (!Double.isFinite(minR) || minR >= Double.POSITIVE_INFINITY) {
            return true;
        }
        if (shouldApplySingleStarLayout(bodies) && minR < hintM * 0.35) {
            return false;
        }
        if (maxR > hintM * KEPLER_MAX_OVER_HINT_RATIO) {
            return false;
        }
        double spreadFloor = Math.max(1.0, hintM * 0.02);
        double spreadRatio = maxR / Math.max(minR, spreadFloor);
        /*
         * Reject only when the stroke dives near the parent and swings back out (star polygon / spirograph).
         * High-inclination ellipses can project with a small map-plane periapsis but modest apo/peri ratio.
         */
        if (minR < hintM * 0.12 && spreadRatio > KEPLER_STROKE_MAX_PROJ_SPREAD_RATIO) {
            return false;
        }
        double sumCx = 0.0;
        double sumCy = 0.0;
        for (int i = 0; i < wx.length; i++) {
            sumCx += wx[i];
            sumCy += wy[i];
        }
        double cx = sumCx / wx.length;
        double cy = sumCy / wx.length;
        double offParent = Math.hypot(cx - pcx, cy - pcy);
        if (offParent > hintM * TRUE_SCALE_ORBIT_STROKE_MAX_PARENT_CENTRE_FRAC) {
            return false;
        }
        if (!(offParent > LIGHT_SECOND_METRES * 2.0)) {
            return true;
        }
        double[] bary = wideBinarySystemBarycentreMapPlaneXY(bodies, bodyWorldPositions, p0, p1);
        double offBary = Math.hypot(cx - bary[0], cy - bary[1]);
        return offBary >= offParent * TRUE_SCALE_ORBIT_STROKE_BARY_CENTRE_MAX_FRAC_OF_PARENT;
    }

    /**
     * Synthetic branch-star concentric rings ({@code SINGLE_STAR_RING_ID_BASE}) must never appear on
     * true-scale maps — they duplicate per-body Kepler/fallback strokes as a frozen journal-radius circle.
     */
    private static List<OrbitPolylineWorldXY> removeSyntheticConcentricBranchRings(
            List<OrbitPolylineWorldXY> merged) {
        if (merged == null || merged.isEmpty()) {
            return merged;
        }
        List<OrbitPolylineWorldXY> kept = new ArrayList<>(merged.size());
        for (OrbitPolylineWorldXY poly : merged) {
            if (poly == null) {
                continue;
            }
            if (poly.bodyId == HIERARCHICAL_INNER_STELLAR_PAIR_POLYLINE_ID
                    || poly.bodyId == HIERARCHICAL_TRIPLE_STAR_TRUNK_POLYLINE_ID) {
                kept.add(poly);
                continue;
            }
            if (poly.bodyId <= -4_000 && poly.bodyId > -50_000) {
                continue;
            }
            kept.add(poly);
        }
        return kept;
    }

    /**
     * Drops per-body planet strokes anchored on the system barycentre while the model parents them to a branch star.
     */
    private static List<OrbitPolylineWorldXY> removeTrueScaleBarycentricGhostPlanetStrokes(
            List<OrbitPolylineWorldXY> merged,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            Map<Integer, Integer> resolvedParentsByBodyId,
            boolean useModelParents,
            int p0,
            int p1) {
        if (merged == null || merged.isEmpty() || bodies == null || bodyWorldPositions == null) {
            return merged;
        }
        double[] bary = wideBinarySystemBarycentreMapPlaneXY(bodies, bodyWorldPositions, p0, p1);
        List<OrbitPolylineWorldXY> kept = new ArrayList<>(merged.size());
        for (OrbitPolylineWorldXY poly : merged) {
            if (poly == null || poly.wx == null || poly.wy == null || poly.wx.length < 3
                    || poly.bodyId <= 0) {
                if (poly != null) {
                    kept.add(poly);
                }
                continue;
            }
            BodyInfo b = bodies.get(Integer.valueOf(poly.bodyId));
            if (b == null || b.isScanBarycentreRow() || isMapStellarBody(b)) {
                kept.add(poly);
                continue;
            }
            /* Eccentric Kepler strokes are parent-focused; polyline centroid ≠ star position. */
            if (!poly.estimated) {
                kept.add(poly);
                continue;
            }
            int pId;
            if (useModelParents && resolvedParentsByBodyId != null) {
                Integer rp = resolvedParentsByBodyId.get(Integer.valueOf(poly.bodyId));
                pId = rp != null ? rp.intValue() : resolveOrbitParentBodyId(b, bodies, poly.bodyId);
            } else {
                pId = resolveOrbitParentBodyId(b, bodies, poly.bodyId);
            }
            if (pId < 0 || isPlanetBinaryBarycentreMapKey(pId)) {
                kept.add(poly);
                continue;
            }
            BodyInfo parent = bodies.get(Integer.valueOf(pId));
            if (parent == null || !isMapStellarBody(parent)) {
                kept.add(poly);
                continue;
            }
            double[] parentPos = bodyWorldPositions.get(Integer.valueOf(pId));
            if (parentPos == null) {
                kept.add(poly);
                continue;
            }
            double pcx = worldAxisMetres(parentPos, p0);
            double pcy = worldAxisMetres(parentPos, p1);
            double sumCx = 0.0;
            double sumCy = 0.0;
            for (int i = 0; i < poly.wx.length; i++) {
                sumCx += poly.wx[i];
                sumCy += poly.wy[i];
            }
            double cx = sumCx / poly.wx.length;
            double cy = sumCy / poly.wy.length;
            double offParent = Math.hypot(cx - pcx, cy - pcy);
            double offBary = Math.hypot(cx - bary[0], cy - bary[1]);
            if (offParent > LIGHT_SECOND_METRES * 2.0
                    && offBary < offParent * TRUE_SCALE_ORBIT_STROKE_BARY_CENTRE_MAX_FRAC_OF_PARENT) {
                continue;
            }
            kept.add(poly);
        }
        return kept;
    }

    private static boolean keplerProjectedOrbitSpanMatchesHint(BodyInfo child, double[] parentPos, int p0, int p1,
            double hintM) {
        double cx = worldAxisMetres(parentPos, p0);
        double cy = worldAxisMetres(parentPos, p1);
        double maxR = 0.0;
        double minR = Double.POSITIVE_INFINITY;
        final int samples = 12;
        for (int i = 0; i < samples; i++) {
            double M = (Math.PI * 2.0 * i) / samples;
            double[] rel = keplerDisplacementMetres(child, M);
            if (rel == null) {
                return true;
            }
            double px = cx + worldAxisMetres(rel, p0);
            double py = cy + worldAxisMetres(rel, p1);
            double r = Math.hypot(px - cx, py - cy);
            if (!Double.isFinite(r)) {
                continue;
            }
            maxR = Math.max(maxR, r);
            minR = Math.min(minR, r);
        }
        if (!Double.isFinite(minR) || minR >= Double.POSITIVE_INFINITY) {
            return true;
        }
        if (maxR > hintM * KEPLER_MAX_OVER_HINT_RATIO) {
            return false;
        }
        if (minR < hintM * 0.40) {
            return false;
        }
        if (minR > 1.0 && maxR / minR > KEPLER_STROKE_MAX_PROJ_SPREAD_RATIO) {
            return false;
        }
        return true;
    }

    /**
     * Align Kepler offset with journal {@link BodyInfo#getDistanceLs()} relative to the orbit parent. Widens tiny
     * stellar/companion offsets; for non-stellar bodies replaces Kepler when it is far larger than arrival distance
     * (journal SMA often describes barycentric or stale elements — e.g. A 6 drawn near 3300 Ls instead of ~258 Ls).
     */
    private static double[] reconcileOrbitalDisplacementWithJournalHint(BodyInfo child, int parentMapId,
            Map<Integer, BodyInfo> bodies, int mapBodyId, double[] relKepler, Instant now) {
        if (child == null || bodies == null || relKepler == null || !isFiniteXYZ(relKepler)) {
            return relKepler;
        }
        double hintLs = journalOrbitRadiusLsFromParent(child, parentMapId, bodies, mapBodyId);
        if (!Double.isFinite(hintLs)) {
            return relKepler;
        }
        double minHintLs = (parentMapId < 0 && isStellarBody(child)) ? 500.0 : 2.0;
        if (hintLs <= minHintLs) {
            return relKepler;
        }
        double hintM = hintLs * LIGHT_SECOND_METRES;
        double mag = Math.sqrt(relKepler[0] * relKepler[0] + relKepler[1] * relKepler[1] + relKepler[2] * relKepler[2]);
        if (!isStellarBody(child) && mag > hintM * KEPLER_MAX_OVER_HINT_RATIO) {
            /* Scale current Kepler direction (varies with mean anomaly) — do not replace with circular
             * inc/node=0 placement, which stacks every body on one ray (horizontal line on the map). */
            double s = hintM / mag;
            return new double[] {
                    relKepler[0] * s,
                    relKepler[1] * s,
                    relKepler[2] * s
            };
        }
        if (mag >= hintM * 0.35) {
            return relKepler;
        }
        if (mag < LIGHT_SECOND_METRES * 2.0) {
            double[] spread = pseudoOffsetMetresAtTime(child, mapBodyId, bodies, parentMapId, now);
            double sm = Math.sqrt(spread[0] * spread[0] + spread[1] * spread[1] + spread[2] * spread[2]);
            if (sm > 1e3) {
                return spread;
            }
            return relKepler;
        }
        double scale = hintM / mag;
        return new double[] {
                relKepler[0] * scale,
                relKepler[1] * scale,
                relKepler[2] * scale
        };
    }

    /**
     * Journal-radius orbit with per-body azimuth from {@link #pseudoOffsetMetres}, advanced by mean anomaly at
     * {@code now}. Avoids stacking all bodies on one axis when inclination/node are missing in cache.
     */
    private static double[] pseudoOffsetMetresAtTime(BodyInfo b, int mapBodyId, Map<Integer, BodyInfo> bodies,
            int parentMapId, Instant now) {
        return pseudoOffsetMetresAtTime(b, mapBodyId, bodies, parentMapId, now, false);
    }

    private static double[] pseudoOffsetMetresAtTime(BodyInfo b, int mapBodyId, Map<Integer, BodyInfo> bodies,
            int parentMapId, Instant now, boolean freezeBarycentreStars) {
        double[] rest = pseudoOffsetMetres(b, mapBodyId, bodies, parentMapId);
        double pm = Math.sqrt(rest[0] * rest[0] + rest[1] * rest[1] + rest[2] * rest[2]);
        if (!(pm > 1.0) || !Double.isFinite(pm)) {
            return rest;
        }
        double ux = rest[0] / pm;
        double uy = rest[1] / pm;
        double uz = rest[2] / pm;
        double ls = journalOrbitRadiusLsFromParent(b, parentMapId, bodies, mapBodyId);
        if (Double.isNaN(ls) || ls <= 0.0) {
            ls = pm / LIGHT_SECOND_METRES;
        }
        double r = ls * LIGHT_SECOND_METRES;
        Instant t = now != null ? now : Instant.now();
        double M = freezeBarycentreStars && isBarycentreOrbitingStar(b, bodies, mapBodyId)
                ? wrapToTwoPi(angleRad(b.getMeanAnomaly()))
                : evolvedMeanAnomalyRadians(b, t);
        double cosM = Math.cos(M);
        double sinM = Math.sin(M);
        double px = ux * cosM - uy * sinM;
        double py = ux * sinM + uy * cosM;
        return new double[] { px * r, py * r, uz * r };
    }

    private static double[] widenBinaryStarKeplerIfJournalSeparationHint(BodyInfo child, int parentMapId,
            Map<Integer, BodyInfo> bodies, int mapBodyId, double[] relKepler) {
        return reconcileOrbitalDisplacementWithJournalHint(child, parentMapId, bodies, mapBodyId, relKepler,
                Instant.now());
    }

    /**
     * Parent map key from elite-style suffix {@code … A 1}, {@code … B 3 a}: moons attach to the major body;
     * majors attach to the branch star when self-match.
     */
    private static int inferParentFromBinarySystemDesignation(BodyInfo child, Map<Integer, BodyInfo> bodies,
            int mapBodyId) {
        String s = firstNonBlank(child.getShortName(), child.getBodyName());
        if (s == null) {
            return -1;
        }
        TrailingStarBodyMatch m = parseTrailingStarBodyDesignation(s);
        if (m == null) {
            String innerBranch = innerPairPrimaryBranchLetter(child, bodies);
            if (innerBranch != null && !hasEliteMoonDesignationSuffix(child)) {
                int star = findBodyIdByDesignationTailMatch(bodies, innerBranch, true);
                if (star >= 0 && star != mapBodyId) {
                    return star;
                }
            }
            return -1;
        }
        String letter = m.branchLetter.toUpperCase(Locale.ROOT);
        String num = m.majorIndex;
        String moon = m.moonSuffix;
        String hostDes = letter + " " + num;
        int host = findBodyIdByDesignationTailMatch(bodies, hostDes, true);
        if (moon != null && !moon.isEmpty()) {
            if (host >= 0 && host != mapBodyId) {
                return host;
            }
            return -1;
        }
        if (host >= 0 && host != mapBodyId) {
            return host;
        }
        int star = findBodyIdByDesignationTailMatch(bodies, letter, true);
        if (star >= 0 && star != mapBodyId) {
            return star;
        }
        return -1;
    }

    /**
     * World position of parent body {@code pId}, or {@code null} if missing from the position map.
     */
    private static double[] resolveParentWorldMetres(int pId,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions) {
        if (isPlanetBinaryBarycentreMapKey(pId)) {
            return bodyWorldPositions != null ? bodyWorldPositions.get(Integer.valueOf(pId)) : null;
        }
        if (pId < 0 || !bodies.containsKey(Integer.valueOf(pId))) {
            return null;
        }
        double[] pp = bodyWorldPositions.get(Integer.valueOf(pId));
        if (pp == null || pp.length < 3) {
            return null;
        }
        return pp;
    }

    /** Closed orbit in world metres (X/Y), same frame as {@link #bodyPositionsMetres(Map, Instant)}. */
    public static final class OrbitPolylineWorldXY {
        /** Orbiting body (never {@code 0}); used by the map to LOD-hide inner-major paths. */
        public final int bodyId;
        public final double[] wx;
        public final double[] wy;
        /** Dashed stroke when position/orbit radius was invented (missing journal elements). */
        public final boolean estimated;
        /**
         * Vertex indices shaded bright ("now") on synthetic guide rings whose body id has no journal phase data
         * (barycentre / mutual rings: the member bodies' current positions). {@code null} = no fade shading.
         */
        public final int[] fadeAnchorVertexIndices;

        public OrbitPolylineWorldXY(int bodyId, double[] wx, double[] wy) {
            this(bodyId, wx, wy, false, null);
        }

        public OrbitPolylineWorldXY(int bodyId, double[] wx, double[] wy, boolean estimated) {
            this(bodyId, wx, wy, estimated, null);
        }

        public OrbitPolylineWorldXY(int bodyId, double[] wx, double[] wy, boolean estimated,
                int[] fadeAnchorVertexIndices) {
            this.bodyId = bodyId;
            this.wx = wx;
            this.wy = wy;
            this.estimated = estimated;
            this.fadeAnchorVertexIndices = fadeAnchorVertexIndices;
        }
    }

    /**
     * Ship position in metres: nearest body's centre plus optional surface offset from Status lat/lon/alt.
     */
    public static double[] shipPositionMetres(Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> positions,
            int nearBodyId,
            Double latitudeDeg,
            Double longitudeDeg,
            Double altitudeM,
            Double planetRadiusM) {

        if (positions == null || nearBodyId < 0) {
            return null;
        }
        double[] base = positions.get(Integer.valueOf(nearBodyId));
        if (base == null) {
            return null;
        }
        BodyInfo nb = bodies.get(Integer.valueOf(nearBodyId));
        if (latitudeDeg != null && longitudeDeg != null
                && altitudeM != null && planetRadiusM != null
                && planetRadiusM.doubleValue() > 1.0
                && nb != null) {
            double[] surf = surfaceOffsetMetres(
                    latitudeDeg.doubleValue(),
                    longitudeDeg.doubleValue(),
                    altitudeM.doubleValue(),
                    planetRadiusM.doubleValue());
            return new double[] {
                    base[0] + surf[0],
                    base[1] + surf[1],
                    base[2] + surf[2]
            };
        }
        return new double[] { base[0], base[1], base[2] };
    }

    static double[] surfaceOffsetMetres(double latitudeDeg, double longitudeDeg, double altitudeM, double planetRadiusM) {
        double phi = Math.toRadians(latitudeDeg);
        double lam = Math.toRadians(longitudeDeg);
        double r = planetRadiusM + altitudeM;
        double x = r * Math.cos(phi) * Math.cos(lam);
        double y = r * Math.cos(phi) * Math.sin(lam);
        double z = r * Math.sin(phi);
        return new double[] { x, y, z };
    }

    private static boolean isWideBinaryCompanionStar(BodyInfo child, Map<Integer, BodyInfo> bodies, int mapBodyId) {
        if (!isMapStellarBody(child)) {
            return false;
        }
        if (isHierarchicalWideBinary(bodies)) {
            return false;
        }
        int ip = child.getImmediateParentBodyId();
        if (ip > 0 && isPlanetBinaryNullParentRef(ip, bodies)) {
            return false;
        }
        if (ip >= 0) {
            BodyInfo par = bodies.get(Integer.valueOf(ip));
            if (par != null && par.isScanBarycentreRow()) {
                return false;
            }
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0 || mapBodyId == primaryId) {
            return false;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        if (primary == null || !isMapStellarBody(primary)) {
            return false;
        }
        /*
         * Two-star systems always use barycentric map layout; journal/cache may parent the companion to the arrival
         * star even when separation is still below the wide-binary flatten threshold. Exception: arrival {@code *} with
         * a numbered companion ({@code 1}, {@code 2}) parented to the host — host-centred single-star layout.
         */
        if (countMapStellarBodies(bodies) == 2) {
            return !isPrimaryHostedNumberedStellarCompanionMap(bodies);
        }
        double dC = child.getDistanceLs();
        double dP = primary.getDistanceLs();
        return Double.isFinite(dC) && Double.isFinite(dP)
                && Math.abs(dC - dP) >= WIDE_BINARY_MIN_JOURNAL_SEP_LS;
    }

    private static boolean isBarycentreOrbitingStar(BodyInfo b, Map<Integer, BodyInfo> bodies, int mapBodyId) {
        return isMapStellarBody(b) && orbitsWideBinarySystemBarycentre(b, bodies, mapBodyId);
    }

    /**
     * World position for a synthetic planet-binary hub ({@code Null:N} map key). Wide-binary true scale and
     * lone-star map both orbit the branch star at journal distance — not the system origin at (0,0,0).
     */
    private static double[] planetBinaryBarycentreWorldMetres(int pbMapKey,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> memo,
            Set<Integer> visiting,
            Instant now,
            boolean freezeBarycentreStars,
            boolean singleStarLayout,
            int depth,
            int maxDepth) {
        if (!isPlanetBinaryBarycentreMapKey(pbMapKey) || bodies == null) {
            return null;
        }
        int nullId = journalNullIdFromPlanetBinaryBarycentreMapKey(pbMapKey);
        int hierarchyStar = planetBinaryBarycentreHierarchyParentMapKey(pbMapKey, bodies);
        if (hierarchyStar < 0 && singleStarLayout) {
            hierarchyStar = centralStarMapKey(bodies);
        }
        if (hierarchyStar < 0) {
            return null;
        }
        double distLs = planetBinaryBarycentreDistanceLsFromStar(nullId, bodies);
        BodyInfo outer = planetBinaryOuterOrbitalSource(nullId, bodies);
        BodyInfo ref = firstPlanetBinarySibling(nullId, bodies);
        if (ref == null || !Double.isFinite(distLs) || distLs <= 0.0) {
            return null;
        }
        double[] starPos = memo.get(Integer.valueOf(hierarchyStar));
        if (starPos == null) {
            starPos = positionRecursive(hierarchyStar, bodies, memo, visiting, now, freezeBarycentreStars,
                    singleStarLayout, depth + 1, maxDepth);
        }
        if (!isFiniteXYZ(starPos)) {
            return null;
        }
        double[] rel = mapPlaneOffsetMetresAtHintLs(outer != null ? outer : ref, distLs, now, 0, 1,
                freezeBarycentreStars);
        return new double[] {
                starPos[0] + rel[0],
                starPos[1] + rel[1],
                starPos[2] + rel[2]
        };
    }

    private static double[] positionRecursive(int bodyId,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> memo,
            Set<Integer> visiting,
            Instant now,
            boolean freezeBarycentreStars,
            boolean singleStarLayout,
            int depth,
            int maxDepth) {

        Integer key = Integer.valueOf(bodyId);
        if (memo.containsKey(key)) {
            return memo.get(key);
        }
        if (depth > maxDepth) {
            double[] z = new double[] { 0, 0, 0 };
            memo.put(key, z);
            return z;
        }
        if (visiting.contains(key)) {
            double[] z = new double[] { 0, 0, 0 };
            memo.put(key, z);
            return z;
        }

        BodyInfo b = bodies.get(key);
        if (b != null && b.isScanBarycentreRow()) {
            /*
             * Sentinel rows live at journal Null id (e.g. 49). Never pass a negative barycentre map key into
             * planetBinaryBarycentreMapKey — that function encodes null ids, so mapKey(-50049) == 49 and
             * scanRow(-50049) ↔ mapKey(-50049) recurses until stack overflow.
             */
            int journalNullId = isPlanetBinaryBarycentreMapKey(bodyId)
                    ? journalNullIdFromPlanetBinaryBarycentreMapKey(bodyId)
                    : bodyId;
            int mapKey = planetBinaryBarycentreMapKey(journalNullId);
            if (mapKey != bodyId) {
                if (memo.containsKey(Integer.valueOf(mapKey))) {
                    double[] aliased = memo.get(Integer.valueOf(mapKey));
                    memo.put(key, aliased);
                    return aliased;
                }
                visiting.add(key);
                try {
                    double[] pos = positionRecursive(mapKey, bodies, memo, visiting, now, freezeBarycentreStars,
                            singleStarLayout, depth + 1, maxDepth);
                    memo.put(key, pos);
                    return pos;
                } finally {
                    visiting.remove(key);
                }
            }
            /* bodyId is already the virtual barycentre map key — fall through to normal placement below. */
            b = null;
        }
        if (b == null) {
            if (isPlanetBinaryBarycentreMapKey(bodyId)) {
                if (memo.containsKey(key)) {
                    return memo.get(key);
                }
                double[] hubPos = planetBinaryBarycentreWorldMetres(bodyId, bodies, memo, visiting, now,
                        freezeBarycentreStars, singleStarLayout, depth, maxDepth);
                if (hubPos != null) {
                    memo.put(key, hubPos);
                    return hubPos;
                }
            }
            double[] z = new double[] { 0, 0, 0 };
            memo.put(key, z);
            return z;
        }

        if (singleStarLayout && bodyId == centralStarMapKey(bodies)) {
            double[] origin = new double[] { 0.0, 0.0, 0.0 };
            memo.put(key, origin);
            return origin;
        }

        visiting.add(key);
        try {
            int pId = resolveOrbitParentBodyId(b, bodies, bodyId);
            if (singleStarLayout && !isMapStellarBody(b)) {
                int central = centralStarMapKey(bodies);
                if (central >= 0 && !isPlanetBinaryBarycentreMapKey(pId)
                        && (pId < 0 || !bodies.containsKey(Integer.valueOf(pId)))) {
                    pId = central;
                }
            }
            if (pId == bodyId) {
                pId = -1;
            }
            double[] parentPos;
            if (isPlanetBinaryBarycentreMapKey(pId)) {
                parentPos = positionRecursive(pId, bodies, memo, visiting, now, freezeBarycentreStars,
                        singleStarLayout, depth + 1, maxDepth);
            } else if (pId < 0 || !bodies.containsKey(Integer.valueOf(pId))) {
                parentPos = new double[] { 0, 0, 0 };
            } else {
                parentPos = positionRecursive(pId, bodies, memo, visiting, now, freezeBarycentreStars,
                        singleStarLayout, depth + 1, maxDepth);
            }
            if (!isFiniteXYZ(parentPos)) {
                parentPos = new double[] { 0.0, 0.0, 0.0 };
            }

            double[] rel;
            if (!isHierarchicalWideBinary(bodies) && isPlanetBinaryBarycentreMapKey(pId)
                    && !isMapStellarBody(b)) {
                int nullId = journalNullIdFromPlanetBinaryBarycentreMapKey(pId);
                int starId = planetBinaryBarycentreHierarchyParentMapKey(pId, bodies);
                double[] starPosWorld = starId >= 0 ? memo.get(Integer.valueOf(starId)) : null;
                if (starPosWorld == null && starId >= 0) {
                    starPosWorld = positionRecursive(starId, bodies, memo, visiting, now, freezeBarycentreStars,
                            singleStarLayout, depth + 1, maxDepth);
                }
                rel = planetBinaryOffsetFromBarycentreMetres(b, bodyId, bodies, nullId, now, 0, 1,
                        freezeBarycentreStars, starPosWorld, parentPos);
            } else {
                rel = orbitalDisplacementMetres(b, bodyId, now, bodies, freezeBarycentreStars);
            }
            if (!isFiniteXYZ(rel)) {
                rel = pseudoOffsetMetresAtTime(b, bodyId, bodies, pId, now, freezeBarycentreStars);
            } else if (isMapStellarBody(b)) {
                rel = reconcileOrbitalDisplacementWithJournalHint(b, pId, bodies, bodyId, rel, now);
            } else if (!singleStarLayout && branchStarOrbitHubId(bodies, pId) >= 0
                    && b.getSemiMajorAxisM() != null && b.getSemiMajorAxisM().doubleValue() > 0) {
                double M = evolvedMeanAnomalyRadians(b, now);
                double[] branchRel = trueScaleBranchPlanetKeplerDisplacementMetres(b, pId, bodies, bodyId, M, now, 0, 1,
                        parentPos, null, 0);
                if (branchRel != null && isFiniteXYZ(branchRel)) {
                    rel = branchRel;
                }
            }
            double[] out = new double[] {
                    parentPos[0] + rel[0],
                    parentPos[1] + rel[1],
                    parentPos[2] + rel[2]
            };
            if (!isFiniteXYZ(out)) {
                rel = pseudoOffsetMetres(b, bodyId, bodies, pId);
                out = new double[] {
                        parentPos[0] + rel[0],
                        parentPos[1] + rel[1],
                        parentPos[2] + rel[2]
                };
            }
            memo.put(key, out);
            return out;
        } finally {
            visiting.remove(key);
        }
    }

    static double[] orbitalDisplacementMetres(BodyInfo b, int mapBodyId, Instant now,
            Map<Integer, BodyInfo> bodies) {
        return orbitalDisplacementMetres(b, mapBodyId, now, bodies, false);
    }

    static double[] orbitalDisplacementMetres(BodyInfo b, int mapBodyId, Instant now,
            Map<Integer, BodyInfo> bodies, boolean freezeBarycentreStars) {
        int pId = bodies != null ? resolveOrbitParentBodyId(b, bodies, mapBodyId) : -1;
        Double aObj = b.getSemiMajorAxisM();
        if (aObj != null && aObj.doubleValue() > 0 && !Double.isNaN(aObj.doubleValue())) {
            double M = freezeBarycentreStars && isBarycentreOrbitingStar(b, bodies, mapBodyId)
                    ? wrapToTwoPi(angleRad(b.getMeanAnomaly()))
                    : evolvedMeanAnomalyRadians(b, now);
            double[] k = keplerDisplacementMetres(b, M);
            if (k != null && isFiniteXYZ(k)) {
                return k;
            }
        }

        return pseudoOffsetMetres(b, mapBodyId, bodies, pId);
    }

    /**
     * Parent-relative displacement from Keplerian elements at mean anomaly {@code M} (radians).
     * @return {@code null} if semi-major axis is missing or invalid
     */
    static double[] keplerDisplacementMetres(BodyInfo b, double M) {
        return keplerDisplacementMetres(b, M, Double.NaN);
    }

    /**
     * Parent-relative Kepler displacement; {@code inclinationOverrideRad} replaces journal inclination when finite
     * (true-scale map strokes around a branch star use i=0 when the 3D orbit is edge-on in the map plane).
     */
    static double[] keplerDisplacementMetres(BodyInfo b, double M, double inclinationOverrideRad) {
        Double aObj = b.getSemiMajorAxisM();
        if (aObj == null || aObj.doubleValue() <= 0 || Double.isNaN(aObj.doubleValue())) {
            return null;
        }
        double a = aObj.doubleValue();
        double e = (b.getEccentricity() != null && !Double.isNaN(b.getEccentricity()))
                ? clamp(b.getEccentricity().doubleValue(), 0, 0.999999)
                : 0;

        double inc = Double.isFinite(inclinationOverrideRad)
                ? inclinationOverrideRad
                : angleRad(b.getOrbitalInclination());
        double om = angleRad(b.getAscendingNode());
        double wp = angleRad(b.getPeriapsis());
        double Mw = wrapToTwoPi(M);

        double E = solveKepler(Mw, e);
        double cosE = Math.cos(E);
        double sinE = Math.sin(E);
        double sqrtTerm = Math.sqrt(Math.max(0, (1 + e) / Math.max(1e-12, (1 - e))));
        double nu = 2 * Math.atan2(sqrtTerm * sinE, cosE - e);

        double r = a * (1 - e * cosE);

        double u = wp + nu;
        double cosOm = Math.cos(om);
        double sinOm = Math.sin(om);
        double cosI = Math.cos(inc);
        double sinI = Math.sin(inc);
        double cosU = Math.cos(u);
        double sinU = Math.sin(u);

        double x = r * (cosU * cosOm - sinU * sinOm * cosI);
        double y = r * (cosU * sinOm + sinU * cosOm * cosI);
        double z = r * (sinU * sinI);
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return null;
        }
        return new double[] { x, y, z };
    }

    /**
     * Mean anomaly at {@code now}: {@code M = M0 + n Δt} with {@code n = 2π/P}. Advance only when the cache has an
     * explicit orbital period; deriving one from radius/SMA makes sparse bodies race around the plan map.
     */
    static double evolvedMeanAnomalyRadians(BodyInfo b, Instant now) {
        double M0 = angleRad(b.getMeanAnomaly());
        Instant t = now != null ? now : Instant.now();
        double pSec = orbitalPeriodSecondsForEvolution(b);
        if (!(pSec > 1e-6) || !Double.isFinite(pSec)) {
            return wrapToTwoPi(M0);
        }
        long epochMs = orbitalEpochMillisForEvolution(b);
        double dtSec = (t.toEpochMilli() - epochMs) / 1000.0;
        double n = (Math.PI * 2.0) / pSec;
        return wrapToTwoPi(M0 + n * dtSec);
    }

    private static double orbitalPeriodSecondsForEvolution(BodyInfo b) {
        Double p = b.getOrbitalPeriod();
        if (p != null && Double.isFinite(p.doubleValue()) && p.doubleValue() > 1e-6) {
            return p.doubleValue();
        }
        return Double.NaN;
    }

    private static long orbitalEpochMillisForEvolution(BodyInfo b) {
        Long e = b.getOrbitalEpochMillis();
        if (e != null && e.longValue() > 0L) {
            return e.longValue();
        }
        return DEFAULT_ORBIT_EPOCH_MILLIS;
    }

    static double wrapToTwoPi(double rad) {
        if (!Double.isFinite(rad)) {
            return 0.0;
        }
        double twoPi = Math.PI * 2.0;
        double x = rad % twoPi;
        if (x < 0) {
            x += twoPi;
        }
        return x;
    }

    /**
     * Whether map orbit strokes can shade by temporal distance from the body's current phase (needs journal period +
     * mean anomaly).
     */
    public static boolean orbitStrokeSupportsTimeColoring(BodyInfo body) {
        if (body == null) {
            return false;
        }
        Double p = body.getOrbitalPeriod();
        return p != null && Double.isFinite(p.doubleValue()) && p.doubleValue() > 1e-6
                && body.getMeanAnomaly() != null && Double.isFinite(body.getMeanAnomaly().doubleValue());
    }

    /**
     * Mean anomaly (rad) for closed-orbit polyline vertex {@code vertexIndex} of {@code vertexCount} samples.
     */
    public static double orbitPolylineVertexMeanAnomalyRad(int vertexIndex, int vertexCount) {
        if (vertexCount <= 0) {
            return 0.0;
        }
        return wrapToTwoPi((Math.PI * 2.0 * vertexIndex) / vertexCount);
    }

    /**
     * Temporal separation along the orbit for map stroke shading: {@code 0} at the body's current phase,
     * {@code 1} half an orbital period away (short arc in mean anomaly).
     *
     * @deprecated Prefer {@link #orbitStrokePolylinePhaseSeparationFraction(int, int, int, int)} with a polyline
     *             anchor from the body's map position — model rings place the current phase at vertex {@code 0}.
     */
@Deprecated
    public static double orbitStrokeTimeSeparationFraction(BodyInfo body, double vertexMeanAnomalyRad, Instant epoch) {
        if (!orbitStrokeSupportsTimeColoring(body)) {
            return 0.0;
        }
        double mNow = evolvedMeanAnomalyRadians(body, epoch);
        double mVert = wrapToTwoPi(vertexMeanAnomalyRad);
        double dM = Math.abs(mVert - mNow);
        if (dM > Math.PI) {
            dM = (Math.PI * 2.0) - dM;
        }
        return clamp(dM / Math.PI, 0.0, 1.0);
    }

    /**
     * Vertex index on a closed map orbit polyline nearest the body's projected map position (metres).
     */
    public static int orbitPolylineNearestVertexIndex(double[] wx, double[] wy, double bodyWx, double bodyWy) {
        if (wx == null || wy == null || wx.length < 2 || wy.length != wx.length
                || !Double.isFinite(bodyWx) || !Double.isFinite(bodyWy)) {
            return 0;
        }
        int best = 0;
        double bestD = Double.POSITIVE_INFINITY;
        for (int i = 0; i < wx.length; i++) {
            if (!Double.isFinite(wx[i]) || !Double.isFinite(wy[i])) {
                continue;
            }
            double d = Math.hypot(wx[i] - bodyWx, wy[i] - bodyWy);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    /**
     * Shorter arc length along a closed polyline vertex ring, in vertex-index units.
     */
    public static double orbitPolylineCircularVertexDistance(int indexA, int indexB, int vertexCount) {
        if (vertexCount <= 0) {
            return 0.0;
        }
        int d = Math.abs(indexA - indexB) % vertexCount;
        if (d > vertexCount / 2) {
            d = vertexCount - d;
        }
        return d;
    }

    /**
     * Phase separation for one stroked segment: {@code 0} at {@code anchorVertexIndex} (body position),
     * {@code 1} half a ring away. Matches {@link org.dce.systemmodel.position.KeplerOrbitRing} sampling where
     * vertex {@code 0} is the evolved mean anomaly at {@code t}.
     */
    public static double orbitStrokePolylinePhaseSeparationFraction(
            int segmentStartVertex, int segmentEndVertex, int anchorVertexIndex, int vertexCount) {
        if (vertexCount <= 1) {
            return 0.0;
        }
        double d0 = orbitPolylineCircularVertexDistance(segmentStartVertex, anchorVertexIndex, vertexCount);
        double d1 = orbitPolylineCircularVertexDistance(segmentEndVertex, anchorVertexIndex, vertexCount);
        double halfRing = vertexCount / 2.0;
        return clamp(Math.min(d0, d1) / halfRing, 0.0, 1.0);
    }

    /**
     * Phase separation with multiple bright anchors (mutual / barycentre guide rings shade bright at every member
     * body): {@code 0} at the nearest anchor, {@code 1} at the point farthest from all of them (assumes roughly
     * even anchor spacing, e.g. opposite members of a mutual ring).
     */
    public static double orbitStrokePolylineMultiAnchorPhaseSeparationFraction(
            int segmentStartVertex, int segmentEndVertex, int[] anchorVertexIndices, int vertexCount) {
        if (vertexCount <= 1 || anchorVertexIndices == null || anchorVertexIndices.length == 0) {
            return 0.0;
        }
        double best = Double.POSITIVE_INFINITY;
        for (int anchor : anchorVertexIndices) {
            double d0 = orbitPolylineCircularVertexDistance(segmentStartVertex, anchor, vertexCount);
            double d1 = orbitPolylineCircularVertexDistance(segmentEndVertex, anchor, vertexCount);
            best = Math.min(best, Math.min(d0, d1));
        }
        double dimRange = vertexCount / (2.0 * anchorVertexIndices.length);
        return clamp(best / dimRange, 0.0, 1.0);
    }

    /**
     * Vertex index at map-plane angle {@code thetaRad} for guide rings sampled {@code theta_i = 2*pi*i/n}
     * ({@link #fillMapPlaneCircleVertices}). View tilt projects all vertices alike, so index mapping survives it.
     */
    private static int ringVertexIndexAtMapPlaneAngle(double thetaRad, int n) {
        if (n <= 0 || !Double.isFinite(thetaRad)) {
            return 0;
        }
        return Math.floorMod((int) Math.round(thetaRad * n / (Math.PI * 2.0)), n);
    }

    /**
     * Rough distance from the map primary (Ls): sum of this body's and ancestors' {@code SemiMajorAxis}
     * (journal metres) along {@link #resolveOrbitParentBodyId(BodyInfo, Map, int)} until the primary anchor is
     * reached. Used when journal arrival distance is missing so map positions are not all degenerate at the
     * primary.
     */
    public static double cumulativeSemiMajorAxisChainLs(Map<Integer, BodyInfo> bodies, int mapBodyId) {
        if (bodies == null || bodies.isEmpty() || mapBodyId < 0) {
            return Double.NaN;
        }
        int primary = primaryAnchorBodyMapKey(bodies);
        if (mapBodyId == primary) {
            return 0.0;
        }
        double sumLs = 0.0;
        int cur = mapBodyId;
        for (int hop = 0; hop < 64 && cur >= 0; hop++) {
            if (cur == primary) {
                break;
            }
            BodyInfo bi = bodies.get(Integer.valueOf(cur));
            if (bi == null) {
                break;
            }
            Double aObj = bi.getSemiMajorAxisM();
            if (aObj != null) {
                double a = aObj.doubleValue();
                if (a > 0.0 && Double.isFinite(a)) {
                    sumLs += a / LIGHT_SECOND_METRES;
                }
            }
            int p = resolveOrbitParentBodyId(bi, bodies, cur);
            if (p < 0 || p == cur) {
                break;
            }
            cur = p;
        }
        return sumLs > 0.0 ? sumLs : Double.NaN;
    }

    /**
     * Fallback when Keplerian offset is unavailable: stable pseudo-vector. Prefers parent-relative journal radius
     * ({@link #journalOrbitRadiusLsFromParent}), else semi-major axis, else {@link #cumulativeSemiMajorAxisChainLs}.
     */
    static double[] pseudoOffsetMetres(BodyInfo b, int mapBodyId, Map<Integer, BodyInfo> bodies) {
        int pId = bodies != null ? resolveOrbitParentBodyId(b, bodies, mapBodyId) : -1;
        return pseudoOffsetMetres(b, mapBodyId, bodies, pId);
    }

    static double[] pseudoOffsetMetres(BodyInfo b, int mapBodyId, Map<Integer, BodyInfo> bodies, int parentMapId) {
        double ls = journalOrbitRadiusLsFromParent(b, parentMapId, bodies, mapBodyId);
        if (Double.isNaN(ls) || ls <= 0.0) {
            ls = b.getDistanceLs();
        }
        if (Double.isNaN(ls) || ls <= 0.0) {
            Double aObj = b.getSemiMajorAxisM();
            if (aObj != null) {
                double a = aObj.doubleValue();
                if (a > 0.0 && Double.isFinite(a)) {
                    ls = a / LIGHT_SECOND_METRES;
                }
            }
            if ((Double.isNaN(ls) || ls <= 0.0) && bodies != null && !bodies.isEmpty()) {
                double cum = cumulativeSemiMajorAxisChainLs(bodies, mapBodyId);
                if (Double.isFinite(cum) && cum > 0.0) {
                    ls = cum;
                }
            }
        }
        if (Double.isNaN(ls) || ls < 0.0) {
            ls = 0.0;
        }
        if (ls <= 0.0 && bodies != null && !bodies.isEmpty()) {
            int primary = primaryAnchorBodyMapKey(bodies);
            if (mapBodyId != primary) {
                // FSS / EDSM-only rows often lack DistanceFromArrivalLS and SemiMajorAxis; Kepler offset can still be
                // degenerate. A deterministic display radius keeps inner bodies separable for map + ship-centric Ls.
                int h = mapBodyId;
                String nm = firstNonBlank(b != null ? b.getShortName() : null, b != null ? b.getBodyName() : null);
                if (nm != null && !nm.isBlank()) {
                    String s = nm.trim();
                    for (int i = 0; i < s.length(); i++) {
                        h = h * 31 + s.charAt(i);
                    }
                }
                int hh = h == Integer.MIN_VALUE ? 1 : Math.abs(h);
                double u = (hh % 10001) / 10001.0;
                ls = 2.0 + 4200.0 * Math.pow(u, 2.15);
            }
        }
        double r = ls * LIGHT_SECOND_METRES;
        int id = mapBodyId >= 0 ? mapBodyId : 0;
        double u = id * 2.39996322972865332;
        double v = id * 1.337053072;
        double sinU = Math.sin(u);
        double x = r * sinU * Math.cos(v);
        double y = r * sinU * Math.sin(v);
        double z = r * Math.cos(u);
        return new double[] { x, y, z };
    }

    /**
     * Journal angles: values with magnitude above ~2π are treated as degrees (works for periapsis ~300°); smaller
     * values are treated as radians (typical inclinations).
     */
    static double angleRad(Double raw) {
        if (raw == null || Double.isNaN(raw.doubleValue())) {
            return 0;
        }
        double v = raw.doubleValue();
        if (!Double.isFinite(v)) {
            return 0;
        }
        if (Math.abs(v) > Math.PI * 2 + 0.02) {
            double deg = Math.toRadians(v);
            return Double.isFinite(deg) ? deg : 0;
        }
        return v;
    }

    static double solveKepler(double M, double e) {
        if (e < 1e-12) {
            return normAngle(M);
        }
        double E = normAngle(M);
        for (int i = 0; i < 30; i++) {
            double f = E - e * Math.sin(E) - M;
            double fp = 1 - e * Math.cos(E);
            if (Math.abs(fp) < 1e-12) {
                break;
            }
            double step = f / fp;
            E -= step;
            if (Math.abs(step) < 1e-10) {
                break;
            }
        }
        return E;
    }

    private static boolean isFiniteXYZ(double[] v) {
        return v != null && v.length >= 3
                && Double.isFinite(v[0]) && Double.isFinite(v[1]) && Double.isFinite(v[2]);
    }

    static double normAngle(double rad) {
        if (!Double.isFinite(rad)) {
            return 0.0;
        }
        double twoPi = Math.PI * 2;
        double x = rad % twoPi;
        if (x < -Math.PI) {
            x += twoPi;
        } else if (x > Math.PI) {
            x -= twoPi;
        }
        return x;
    }

    static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** World metres along axis {@code axis} (0=x, 1=y, 2=z); missing coordinate → {@code 0}. */
    public static double worldAxisMetres(double[] v, int axis) {
        if (v == null) {
            return 0.0;
        }
        int a = clampWorldAxisIndex(axis);
        if (a >= v.length) {
            return 0.0;
        }
        double t = v[a];
        return Double.isFinite(t) ? t : 0.0;
    }

    public static int clampWorldAxisIndex(int axis) {
        if (axis <= 0) {
            return 0;
        }
        if (axis >= 2) {
            return 2;
        }
        return axis;
    }

    /** Adds a map-plane relative offset ({@code rel} only non-zero on {@code p0}/{@code p1}) to {@code parentPos}. */
    private static double[] combineParentAndRelativeOffset(double[] parentPos, double[] rel, int p0, int p1) {
        if (parentPos == null || rel == null) {
            return rel != null ? rel : parentPos;
        }
        int maxAxis = Math.max(2, Math.max(p0, p1));
        int need = Math.max(3, Math.max(parentPos.length, rel.length));
        need = Math.max(need, maxAxis + 1);
        double[] out = new double[need];
        for (int i = 0; i < parentPos.length && i < out.length; i++) {
            out[i] = worldAxisMetres(parentPos, i);
        }
        out[p0] = worldAxisMetres(parentPos, p0) + worldAxisMetres(rel, p0);
        out[p1] = worldAxisMetres(parentPos, p1) + worldAxisMetres(rel, p1);
        return out;
    }

    /** Wide binaries: journal A–B separation often lies mostly on the axis dropped by the 2D map projection. */
    private static final double WIDE_BINARY_MIN_JOURNAL_SEP_LS = 500.0;
    private static final double WIDE_BINARY_PROJ_SEP_MIN_FRAC_OF_JOURNAL = 0.95;
    /**
     * Four-star hierarchies (A vs BCD cluster): heliocentric companion distance is ~50k Ls but the plan map uses a
     * second trunk near the primary like a normal wide binary (~3–8k Ls), with B/C/D grouped on the companion side.
     */
    private static final double HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS = 7500.0;

    /**
     * Stellar members at {@code Null:N} without calling {@link #isHierarchicalWideBinary} (classification must not
     * recurse through {@link #isStellarDirectNullMember}).
     */
    private static int countStellarMembersAtNullForClassification(int journalNullId, Map<Integer, BodyInfo> bodies) {
        int n = 0;
        if (bodies == null || journalNullId <= 0) {
            return 0;
        }
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow() || b.getImmediateParentBodyId() != journalNullId) {
                continue;
            }
            String bodyName = b.getBodyName();
            if (bodyName != null && hasEliteMoonDesignationInName(bodyName.trim())) {
                continue;
            }
            if (isMapStellarBody(b) || isStellarBody(b)) {
                n++;
                continue;
            }
            String sn = b.getShortName();
            if (sn == null || sn.isBlank()) {
                sn = b.getBodyName();
            }
            if (sn == null) {
                continue;
            }
            sn = sn.trim();
            if (sn.length() == 1) {
                char c = Character.toUpperCase(sn.charAt(0));
                if (c >= 'B' && c <= 'Z') {
                    n++;
                }
            }
        }
        return n;
    }

    /**
     * Planet-binary / binary-moon {@code ScanBaryCentre} rows must not count toward hierarchical wide-binary detection
     * (e.g. Eol Prou SV-A c15-56: simple A+B with Null:25 and Null:38 moon hubs only). Must not call
     * {@link #isHierarchicalWideBinary} — that would recurse.
     */
    private static boolean isStellarHierarchyScanBarycentreRow(int nullId, Map<Integer, BodyInfo> bodies) {
        if (nullId <= 0 || bodies == null) {
            return false;
        }
        BodyInfo row = bodies.get(Integer.valueOf(nullId));
        if (row == null || !row.isScanBarycentreRow()) {
            return false;
        }
        if (countBinaryMoonPartnersAtJournalNull(nullId, bodies) >= 2) {
            return false;
        }
        int stellarMembers = countStellarMembersAtNullForClassification(nullId, bodies);
        if (stellarMembers >= 2) {
            return true;
        }
        if (countCoOrbitMajorBodiesAtNull(nullId, bodies) >= 2 && stellarMembers == 0) {
            return false;
        }
        /*
         * Inner/outer stellar trunk row (e.g. Null:2 in a triple) when two or more companion branch stars exist.
         * Moon-binary and planet-co-orbit hubs are excluded above.
         */
        return countNonPrimaryHierarchicalBranchStars(bodies) >= 2;
    }

    /**
     * True when only the arrival star orbits the system barycentre and other stars sit under {@code ScanBaryCentre} rows
     * (e.g. Eor Aowsy: A vs B+C at Null:3 under Null:2).
     */
    public static boolean isHierarchicalWideBinary(Map<Integer, BodyInfo> bodies) {
        if (bodies == null) {
            return false;
        }
        return remembered(bodies, new Question("isHierarchicalWideBinary", null, 0),
                () -> Boolean.valueOf(computeHierarchicalWideBinary(bodies))).booleanValue();
    }

    private static boolean computeHierarchicalWideBinary(Map<Integer, BodyInfo> bodies) {
        /*
         * Journal-only: count companion-cluster stars parented to ScanBaryCentre / Null rows (B+C at Null:3, D at
         * Null:2). Must not call {@link #resolveOrbitParentBodyId} — that path consults this method and would recurse.
         */
        int innerClusterStars = 0;
        int scanBaryRows = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            BodyInfo b = e.getValue();
            if (b == null) {
                continue;
            }
            if (b.isScanBarycentreRow()) {
                int nullId = e.getKey() != null ? e.getKey().intValue() : -1;
                if (isStellarHierarchyScanBarycentreRow(nullId, bodies)) {
                    scanBaryRows++;
                }
                continue;
            }
            if (!isMapStellarBody(b)) {
                continue;
            }
            int ip = b.getImmediateParentBodyId();
            if (ip > 0 && isPlanetBinaryNullParentRef(ip, bodies)) {
                innerClusterStars++;
                continue;
            }
            if (ip >= 0) {
                BodyInfo par = bodies.get(Integer.valueOf(ip));
                if (par != null && par.isScanBarycentreRow()) {
                    innerClusterStars++;
                }
            }
        }
        if (innerClusterStars >= 2) {
            return true;
        }
        /* Four-star A+BCD: ScanBaryCentre rows remain even when cache parents B/C/D to the arrival star. */
        if (countMapStellarBodies(bodies) >= 4 && scanBaryRows >= 2) {
            return true;
        }
        /*
         * Live cache/EDSM may attach planet class to B/C/D so only A counts as a map star; still a hierarchical
         * companion cluster when ScanBaryCentre rows and branch stars sit at ~50k Ls heliocentric distance.
         */
        if (scanBaryRows >= 2 && hasHierarchicalCompanionBranchMarkers(bodies)) {
            return true;
        }
        /* Triple (A vs B+C): one inner ScanBaryCentre row and two distant companion branch stars. */
        if (scanBaryRows >= 1 && countNonPrimaryHierarchicalBranchStars(bodies) == 2
                && hasHierarchicalCompanionBranchMarkers(bodies)) {
            return true;
        }
        /*
         * Four-star A+BCD when cache drops ScanBaryCentre rows but B/C/D branch stars remain at ~50k Ls — must still
         * use hierarchical trunk layout, not a heliocentric wide-binary ring around A only.
         */
        if (countNonPrimaryHierarchicalBranchStars(bodies) >= 3
                && hasHierarchicalCompanionBranchMarkers(bodies)) {
            if (isFlatCohesiveCompanionStarCluster(bodies)) {
                return false;
            }
            return true;
        }
        return false;
    }

    /**
     * A hosts a planet branch while B/C/D/… sit at similar heliocentric distance on a flat Null:0 trunk (Eol Prou
     * WK-N d7-539) — not nested B+C under Null:2 (Eor Aowsy) or AB under Null:2 (Eol Prou WK-N d7-440).
     */
    private static boolean isFlatCohesiveCompanionStarCluster(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || !primaryHasDirectMajorPlanetBranch(bodies)
                || hasCompanionTrunkDesignationBodies(bodies)) {
            return false;
        }
        if (countNonPrimaryHierarchicalBranchStars(bodies) < 3
                || !hasHierarchicalCompanionBranchMarkers(bodies)
                || !hierarchicalCompanionBranchStarsCohesive(bodies)) {
            return false;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int nullId = e.getKey().intValue();
            if (isHierarchicalOuterStellarNullPair(nullId, bodies)
                    || countStellarDirectNullMembers(nullId, bodies) >= 2
                    || !nestedStellarInnerNullIds(nullId, bodies).isEmpty()) {
                return false;
            }
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue().isScanBarycentreRow()) {
                continue;
            }
            BodyInfo b = e.getValue();
            String letter = stellarBranchLetter(b);
            if (letter == null || "A".equalsIgnoreCase(letter)) {
                if (!isMapStellarBody(b) && !isStellarBody(b)) {
                    continue;
                }
                if ("A".equalsIgnoreCase(letter)) {
                    continue;
                }
            }
            if (!isMapStellarBody(b) && !isStellarBody(b)) {
                continue;
            }
            int ip = b.getImmediateParentBodyId();
            if (ip > 0) {
                BodyInfo par = bodies.get(Integer.valueOf(ip));
                if (par != null && par.isScanBarycentreRow()) {
                    return false;
                }
            }
        }
        return true;
    }

    /** True when star A (primary anchor) hosts direct non-moon majors on the A designation branch (A 1, A 2, …). */
    private static boolean primaryHasDirectMajorPlanetBranch(Map<Integer, BodyInfo> bodies) {
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0 || bodies == null) {
            return false;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (b.isScanBarycentreRow() || isMapStellarBody(b) || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            if (b.getImmediateParentBodyId() != primaryId) {
                continue;
            }
            String branch = designationBranchLetter(b);
            if (branch != null && branch.equalsIgnoreCase("A")) {
                return true;
            }
        }
        return false;
    }

    /** {@code BCD n} / {@code ABC n} companion-trunk bodies (Eor Aowsy cache-only hierarchical marker). */
    private static boolean hasCompanionTrunkDesignationBodies(Map<Integer, BodyInfo> bodies) {
        if (bodies == null) {
            return false;
        }
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow() || isMapStellarBody(b) || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            String prefix = multiTokenDesignationPrefix(b);
            if (prefix != null && prefix.length() > 1) {
                return true;
            }
        }
        return false;
    }

    /**
     * Three map stars with one {@code ScanBaryCentre} stellar pair (e.g. Eol Prou OR-V d2-399: A vs B+C at Null:2) —
     * not the four-star A vs BCD hierarchy that uses {@link #appendHierarchicalSystemBarycentreRing}.
     */
    public static boolean isHierarchicalTripleStarMap(Map<Integer, BodyInfo> bodies) {
        if (bodies == null || !isHierarchicalWideBinary(bodies)) {
            return false;
        }
        int tripleNull = hierarchicalTripleStellarNullId(bodies);
        if (tripleNull < 0 || countTripleInnerStellarPairMembers(tripleNull, bodies) < 2) {
            return false;
        }
        if (primaryAnchorBodyMapKey(bodies) < 0) {
            return false;
        }
        if (countNonPrimaryHierarchicalBranchStars(bodies) != 2) {
            return false;
        }
        /*
         * Four-star A+BCD only: extra ScanBaryCentre rows (e.g. Null:49) must not demote a triple-star journal that
         * happens to list multiple barycentre rows while still having only B+C branch stars.
         */
        if (countNonPrimaryHierarchicalBranchStars(bodies) >= 3) {
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                    continue;
                }
                int nullId = e.getKey().intValue();
                if (nullId != tripleNull && isHierarchicalOuterStellarNullPair(nullId, bodies)) {
                    return false;
                }
            }
        }
        return hierarchicalCompanionBranchStarsCohesive(bodies);
    }

    /**
     * True when non-A branch stars sit at similar heliocentric distance (B+C at Null:N). False when one companion is
     * clearly outer (e.g. EOL PROU LH-U D3-2700: B ~1k Ls, C ~11k Ls) — those maps are hierarchical, not triple.
     */
    /**
     * True when a companion star orbits a nested {@code ScanBaryCentre} row that is not the primary star's parent
     * (e.g. UP-N d7-288 B at barycentre 2 while A is separate) — skip inner/outer reseat that inverts B vs C.
     */
    /**
     * Arrival star and inner companion both parent to the same {@code ScanBaryCentre} row (e.g. TV-A c15-43 A+B at
     * Null:1). Distinct from UP-N d7-288 where only the inner companion uses a nested barycentre.
     */
    public static int innerArrivalStellarPairBarycentreBodyId(Map<Integer, BodyInfo> bodies) {
        if (bodies == null) {
            return -1;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return -1;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        if (primary == null) {
            return -1;
        }
        int parentId = primary.getImmediateParentBodyId();
        if (parentId <= 0) {
            return -1;
        }
        BodyInfo parent = bodies.get(Integer.valueOf(parentId));
        if (parent == null || !parent.isScanBarycentreRow()) {
            return -1;
        }
        int stellarAtBary = 0;
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow()) {
                continue;
            }
            if (!isMapStellarBody(b) && !isStellarBody(b)) {
                continue;
            }
            if (b.getImmediateParentBodyId() == parentId) {
                stellarAtBary++;
            }
        }
        return stellarAtBary >= 2 ? parentId : -1;
    }

    public static boolean hasNestedInnerStellarStarAtScanBarycentre(Map<Integer, BodyInfo> bodies) {
        if (bodies == null) {
            return false;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        BodyInfo primary = primaryId >= 0 ? bodies.get(Integer.valueOf(primaryId)) : null;
        int primaryParent = primary != null ? primary.getImmediateParentBodyId() : -1;
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow()) {
                continue;
            }
            if (!isMapStellarBody(b) && !isStellarBody(b)) {
                continue;
            }
            String letter = stellarBranchLetter(b);
            if (letter == null || "A".equalsIgnoreCase(letter)) {
                continue;
            }
            int ip = b.getImmediateParentBodyId();
            if (ip <= 0 || ip == primaryParent) {
                continue;
            }
            BodyInfo par = bodies.get(Integer.valueOf(ip));
            if (par != null && par.isScanBarycentreRow()) {
                return true;
            }
        }
        return false;
    }

    public static boolean hierarchicalCompanionBranchStarsCohesive(Map<Integer, BodyInfo> bodies) {
        if (bodies == null) {
            return false;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return false;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        List<Double> helioLs = new ArrayList<>();
        Integer sharedNullParent = null;
        boolean mixedNullParents = false;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue().isScanBarycentreRow()) {
                continue;
            }
            BodyInfo b = e.getValue();
            String letter = stellarBranchLetter(b);
            if (letter == null || "A".equals(letter)) {
                if (!isMapStellarBody(b) && !isStellarBody(b)) {
                    String sn = b.getShortName();
                    if (sn == null || sn.isBlank()) {
                        sn = b.getBodyName();
                    }
                    if (sn == null) {
                        continue;
                    }
                    sn = sn.trim();
                    if (sn.length() != 1) {
                        continue;
                    }
                    char c = Character.toUpperCase(sn.charAt(0));
                    if (c < 'B' || c > 'Z') {
                        continue;
                    }
                } else {
                    continue;
                }
            }
            if (!isMapStellarBody(b) && !isStellarBody(b)) {
                continue;
            }
            double d = b.getDistanceLs();
            if (Double.isFinite(d)) {
                helioLs.add(Double.valueOf(Math.abs(d - dP)));
            }
            int ip = b.getImmediateParentBodyId();
            if (ip > 0) {
                BodyInfo par = bodies.get(Integer.valueOf(ip));
                if (par != null && par.isScanBarycentreRow()) {
                    if (sharedNullParent == null) {
                        sharedNullParent = Integer.valueOf(ip);
                    } else if (sharedNullParent.intValue() != ip) {
                        mixedNullParents = true;
                    }
                }
            }
        }
        if (helioLs.size() < 2) {
            return true;
        }
        helioLs.sort(Double::compareTo);
        double near = helioLs.get(0).doubleValue();
        double far = helioLs.get(helioLs.size() - 1).doubleValue();
        /*
         * Inner+outer hierarchies (e.g. Eol Prou VK-N d7-2464: B ~6 Ls, C ~1.8k Ls) must not be treated as a tight
         * B+C cluster just because the outer companion is below 5k Ls.
         */
        if (near < far * 0.25) {
            return false;
        }
        if (far < 5_000.0) {
            return true;
        }
        if (near >= far * 0.4) {
            return true;
        }
        return !mixedNullParents && sharedNullParent != null
                && countStellarDirectNullMembers(sharedNullParent.intValue(), bodies) >= 2;
    }

    /** B+C at the inner {@code ScanBaryCentre} and its synthetic map key — not the whole non-A subtree. */
    private static boolean isHierarchicalTripleCompanionShiftBody(int bodyId, int tripleNullId,
            Map<Integer, BodyInfo> bodies) {
        if (bodies == null || tripleNullId < 0 || bodyId < 0) {
            return false;
        }
        if (bodyId == planetBinaryBarycentreMapKey(tripleNullId)) {
            return true;
        }
        BodyInfo b = bodies.get(Integer.valueOf(bodyId));
        if (b == null) {
            return false;
        }
        if (b.getImmediateParentBodyId() == tripleNullId && isStellarDirectNullMember(b, bodies)) {
            return true;
        }
        /*
         * Live cache may parent B/C to the arrival star while journal has Null:2 — still move the inner pair with the
         * display hub (same as {@link #isStellarDirectNullMember} fallback used for Eor Aowsy B+C).
         */
        if (!isStellarDirectNullMember(b, bodies)) {
            return false;
        }
        String letter = stellarBranchLetter(b);
        if (letter == null || "A".equals(letter)) {
            return false;
        }
        return bodyId != primaryAnchorBodyMapKey(bodies);
    }

    /**
     * B+C mutual-orbit radius on the plan map — journal heliocentric spread is ~1.3k Ls but the map uses a
     * tight circle beside the A trunk (~{@link #HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS} scale).
     */
    private static double hierarchicalTripleStellarPairOrbitRadiusLs(int journalNullParentId,
            Map<Integer, BodyInfo> bodies) {
        double minD = Double.POSITIVE_INFINITY;
        double maxD = Double.NEGATIVE_INFINITY;
        for (BodyInfo b : bodies.values()) {
            if (b == null || !isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            if (b.getImmediateParentBodyId() != journalNullParentId) {
                String letter = stellarBranchLetter(b);
                if (letter == null || "A".equals(letter)) {
                    continue;
                }
            }
            double d = b.getDistanceLs();
            if (!Double.isFinite(d)) {
                continue;
            }
            minD = Math.min(minD, d);
            maxD = Math.max(maxD, d);
        }
        double spreadLs = Double.isFinite(minD) && Double.isFinite(maxD) ? (maxD - minD) * 0.5 : Double.NaN;
        double capLs = HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS * 0.5;
        if (!Double.isFinite(spreadLs)) {
            return Math.max(STELLAR_SHARED_NULL_MUTUAL_ORBIT_MIN_LS, capLs);
        }
        return Math.max(STELLAR_SHARED_NULL_MUTUAL_ORBIT_MIN_LS, Math.min(spreadLs, capLs));
    }

    /** Non-A single-letter branch stars (B+C in a triple, B+C+D in four-star). */
    private static int countNonPrimaryHierarchicalBranchStars(Map<Integer, BodyInfo> bodies) {
        int n = 0;
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow()) {
                continue;
            }
            if (isMapStellarBody(b) || isStellarBody(b)) {
                String letter = stellarBranchLetter(b);
                if (letter != null && !"A".equals(letter)) {
                    n++;
                }
                continue;
            }
            String sn = b.getShortName();
            if (sn == null || sn.isBlank()) {
                sn = b.getBodyName();
            }
            if (sn == null) {
                continue;
            }
            sn = sn.trim();
            if (sn.length() == 1) {
                char c = Character.toUpperCase(sn.charAt(0));
                if (c >= 'B' && c <= 'Z') {
                    n++;
                }
            }
        }
        return n;
    }

    /** Stellar inner pair at a {@code ScanBaryCentre} — journal-parented or cache-parented to the arrival star. */
    private static int countTripleInnerStellarPairMembers(int tripleNullId, Map<Integer, BodyInfo> bodies) {
        if (tripleNullId <= 0 || bodies == null) {
            return 0;
        }
        int atNull = countStellarDirectNullMembers(tripleNullId, bodies);
        if (atNull >= 2) {
            return atNull;
        }
        if (!isTripleInnerStellarScanNull(tripleNullId, bodies)) {
            return atNull;
        }
        if (!hierarchicalCompanionBranchStarsCohesive(bodies)) {
            return atNull;
        }
        return countNonPrimaryHierarchicalBranchStars(bodies);
    }

    private static boolean isTripleInnerStellarScanNull(int nullId, Map<Integer, BodyInfo> bodies) {
        if (countNonPrimaryHierarchicalBranchStars(bodies) != 2) {
            return false;
        }
        if (!hierarchicalCompanionBranchStarsCohesive(bodies)) {
            return false;
        }
        BodyInfo scanRow = bodies != null ? bodies.get(Integer.valueOf(nullId)) : null;
        if (scanRow == null || !scanRow.isScanBarycentreRow()) {
            return false;
        }
        /*
         * Triple-star journals often include extra planet-binary ScanBaryCentre rows; only four-star A+BCD uses the
         * outer-stellar-pair exclusion on the B+C null.
         */
        if (countNonPrimaryHierarchicalBranchStars(bodies) >= 3
                && isHierarchicalOuterStellarNullPair(nullId, bodies)) {
            return false;
        }
        if (countStellarDirectNullMembers(nullId, bodies) >= 2) {
            return true;
        }
        int planetsAtNull = 0;
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow() || b.getImmediateParentBodyId() != nullId) {
                continue;
            }
            if (isStellarDirectNullMember(b, bodies)) {
                continue;
            }
            planetsAtNull++;
        }
        return planetsAtNull == 0;
    }

    /** Journal Null id hosting the inner stellar pair (B+C) in a triple-star map. */
    public static int hierarchicalTripleStellarNullId(Map<Integer, BodyInfo> bodies) {
        if (bodies == null) {
            return -1;
        }
        int fallback = -1;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int nullId = e.getKey().intValue();
            if (!isTripleInnerStellarScanNull(nullId, bodies)) {
                continue;
            }
            if (countStellarDirectNullMembers(nullId, bodies) >= 2) {
                return nullId;
            }
            if (fallback < 0) {
                fallback = nullId;
            }
        }
        return fallback;
    }

    /**
     * Companion-side branch stars (B/C/D) far from the arrival star — used when {@link #isMapStellarBody} under-counts
     * due to synced planet class/atmosphere on true stars.
     */
    private static boolean hasHierarchicalCompanionBranchMarkers(Map<Integer, BodyInfo> bodies) {
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return false;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        int markers = 0;
        for (BodyInfo b : bodies.values()) {
            if (b == null || b.isScanBarycentreRow()) {
                continue;
            }
            String letter = stellarBranchLetter(b);
            if (letter == null || "A".equals(letter)) {
                continue;
            }
            if (!isStellarBody(b) && !isMapStellarBody(b)) {
                String sn = b.getShortName();
                if (sn == null || sn.isBlank()) {
                    sn = b.getBodyName();
                }
                if (sn == null) {
                    continue;
                }
                sn = sn.trim();
                if (sn.length() != 1) {
                    continue;
                }
                char c = Character.toUpperCase(sn.charAt(0));
                if (c < 'B' || c > 'Z') {
                    continue;
                }
            }
            double d = b.getDistanceLs();
            if (Double.isFinite(d) && Double.isFinite(dP) && Math.abs(d - dP) > 5_000.0) {
                markers++;
            }
        }
        return markers >= 1;
    }

    /**
     * When a hierarchical companion star is wrongly parented to the arrival star, map it back to the inner
     * {@code ScanBaryCentre} null id (e.g. B+C at Null:3) using siblings or scan rows still in the cache.
     */
    private static int inferInnerClusterNullForHierarchicalStar(BodyInfo child, Map<Integer, BodyInfo> bodies,
            int mapBodyId) {
        if (child == null || bodies == null || !isStellarDirectNullMember(child, bodies)) {
            return -1;
        }
        int ip = child.getImmediateParentBodyId();
        if (ip > 0 && isPlanetBinaryNullParentRef(ip, bodies)) {
            return ip;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int nullId = e.getKey().intValue();
            if (!isSharedNullBarycentreId(nullId, bodies)) {
                continue;
            }
            int stellarAtNull = 0;
            for (BodyInfo other : bodies.values()) {
                if (other == null || !isMapStellarBody(other) || other.getImmediateParentBodyId() != nullId) {
                    continue;
                }
                stellarAtNull++;
            }
            if (stellarAtNull < 2) {
                continue;
            }
            for (BodyInfo other : bodies.values()) {
                if (other == null || other == child || !isMapStellarBody(other)) {
                    continue;
                }
                if (other.getImmediateParentBodyId() == nullId) {
                    return nullId;
                }
            }
        }
        String letter = stellarBranchLetter(child);
        if (letter == null) {
            return -1;
        }
        List<Integer> scanNulls = new ArrayList<>();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && e.getValue().isScanBarycentreRow()) {
                scanNulls.add(e.getKey());
            }
        }
        Collections.sort(scanNulls);
        if (scanNulls.isEmpty()) {
            return -1;
        }
        for (int nullId : scanNulls) {
            for (BodyInfo other : bodies.values()) {
                if (other == null || !isMapStellarBody(other) || other.getImmediateParentBodyId() != nullId) {
                    continue;
                }
                String otherLetter = stellarBranchLetter(other);
                if (letter.equals(otherLetter)) {
                    return nullId;
                }
            }
        }
        if ("B".equals(letter) || "C".equals(letter)) {
            int best = -1;
            for (int nullId : scanNulls) {
                if (nullId >= 49) {
                    continue;
                }
                best = nullId;
            }
            if (best > 0) {
                return best;
            }
        }
        if ("D".equals(letter)) {
            return scanNulls.get(0).intValue();
        }
        return -1;
    }

    /** Single-letter branch star designation ({@code A}, {@code B}, …) from short or full name. */
    private static String stellarBranchLetter(BodyInfo star) {
        String s = firstNonBlank(star.getShortName(), star.getBodyName());
        if (s == null) {
            return null;
        }
        s = s.trim();
        if (s.length() == 1 && Character.isLetter(s.charAt(0))) {
            return s.toUpperCase(Locale.ROOT);
        }
        TrailingStarBodyMatch m = parseTrailingStarBodyDesignation(s);
        if (m == null || m.majorIndex == null || !m.majorIndex.isEmpty()) {
            return null;
        }
        return m.branchLetter.toUpperCase(Locale.ROOT);
    }

    /** Map-plane chord length for {@link #flattenWideBinaryIntoMapPlane} (metres). */
    private static double wideBinaryFlattenTargetSepMetres(BodyInfo primary, BodyInfo companion,
            Map<Integer, BodyInfo> bodies) {
        return wideBinaryFlattenTargetSepMetres(primary, companion, bodies, false);
    }

    /**
     * @param journalTrueScaleChord when true, use full journal {@code |Δ DistanceFromArrivalLS|} (no display cap).
     */
    private static double wideBinaryFlattenTargetSepMetres(BodyInfo primary, BodyInfo companion,
            Map<Integer, BodyInfo> bodies, boolean journalTrueScaleChord) {
        if (primary == null || companion == null || bodies == null) {
            return Double.NaN;
        }
        double dP = primary.getDistanceLs();
        double dC = companion.getDistanceLs();
        if (!Double.isFinite(dP) || !Double.isFinite(dC)) {
            return Double.NaN;
        }
        double helioLs = Math.abs(dC - dP);
        double targetLs = helioLs;
        if (!journalTrueScaleChord) {
            if (isHierarchicalTripleStarMap(bodies)) {
                targetLs = HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS;
            } else if (isHierarchicalWideBinary(bodies)) {
                targetLs = Math.min(helioLs, HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS);
            }
        }
        return targetLs * LIGHT_SECOND_METRES;
    }

    /**
     * After {@code mapProjA0}/{@code mapProjA1} are chosen, move the companion barycentre star (and its subtree) so
     * projected A–B separation matches journal {@code |Δ DistanceFromArrivalLS|}. Keeps on-screen cluster scale ratios
     * aligned with journal (e.g. A 6 at ~258 Ls vs A–B ~3305 Ls).
     */
    public static void flattenWideBinaryIntoMapPlane(Map<Integer, double[]> positions, Map<Integer, BodyInfo> bodies,
            int mapProjA0, int mapProjA1) {
        flattenWideBinaryIntoMapPlane(positions, bodies, mapProjA0, mapProjA1, false);
    }

    /**
     * @param journalTrueScaleChord when true, align A–B chord to full journal heliocentric separation (true-scale map).
     */
    public static void flattenWideBinaryIntoMapPlane(Map<Integer, double[]> positions, Map<Integer, BodyInfo> bodies,
            int mapProjA0, int mapProjA1, boolean journalTrueScaleChord) {
        if (positions == null || positions.isEmpty() || bodies == null || bodies.isEmpty()) {
            return;
        }
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return;
        }
        if (innerArrivalStellarPairBarycentreBodyId(bodies) >= 0 && isHierarchicalWideBinary(bodies)) {
            anchorInnerArrivalSubTreeOnMapPlane(positions, bodies, Instant.now(), a0, a1, false);
            return;
        }
        int dropped = 3 - a0 - a1;

        int primaryId = primaryAnchorBodyMapKey(bodies);
        int companionId = wideBinaryCompanionAnchorStarId(bodies, positions, primaryId);
        if (companionId < 0) {
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                int id = e.getKey().intValue();
                if (id == primaryId) {
                    continue;
                }
                boolean companionStar = isMapStellarBody(e.getValue())
                        || (isHierarchicalWideBinary(bodies) && isStellarBody(e.getValue()));
                if (!companionStar) {
                    continue;
                }
                if (!orbitsWideBinarySystemBarycentre(e.getValue(), bodies, id)
                        && !isHierarchicalWideBinary(bodies)) {
                    continue;
                }
                companionId = id;
                break;
            }
        }
        if (primaryId < 0 || companionId < 0) {
            return;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        BodyInfo companion = bodies.get(Integer.valueOf(companionId));
        double[] pA = positions.get(Integer.valueOf(primaryId));
        double[] pB = positions.get(Integer.valueOf(companionId));
        if (primary == null || companion == null || pA == null || pB == null || pA.length < 3 || pB.length < 3) {
            return;
        }
        boolean hierarchical = isHierarchicalWideBinary(bodies);
        double targetSepM = wideBinaryFlattenTargetSepMetres(primary, companion, bodies, journalTrueScaleChord);
        if (!Double.isFinite(targetSepM) || targetSepM < WIDE_BINARY_MIN_JOURNAL_SEP_LS * LIGHT_SECOND_METRES) {
            return;
        }
        double refBx = worldAxisMetres(pB, a0);
        double refBy = worldAxisMetres(pB, a1);
        if (hierarchical) {
            double[] companionCentroid = hierarchicalCompanionClusterCentroidMapPlane(positions, bodies, primaryId,
                    a0, a1);
            if (companionCentroid != null) {
                refBx = companionCentroid[0];
                refBy = companionCentroid[1];
            }
        }
        double dPlane0 = refBx - worldAxisMetres(pA, a0);
        double dPlane1 = refBy - worldAxisMetres(pA, a1);
        double projSepM = Math.hypot(dPlane0, dPlane1);
        if (!Double.isFinite(projSepM)) {
            return;
        }
        double ux;
        double uy;
        if (projSepM > LIGHT_SECOND_METRES) {
            ux = dPlane0 / projSepM;
            uy = dPlane1 / projSepM;
        } else {
            ux = 1.0;
            uy = 0.0;
        }
        if (!hierarchical && projSepM >= targetSepM * WIDE_BINARY_PROJ_SEP_MIN_FRAC_OF_JOURNAL) {
            offsetFlatWideBinaryCompanionsByJournalHelioSpread(positions, bodies, primaryId, a0, a1, ux, uy);
            return;
        }
        if (hierarchical && !journalTrueScaleChord
                && Math.abs(projSepM - targetSepM) < 50.0 * LIGHT_SECOND_METRES) {
            placeHierarchicalWideBinaryOnSystemBarycentre(positions, bodies, mapProjA0, mapProjA1);
            return;
        }
        double refBxNew = worldAxisMetres(pA, a0) + ux * targetSepM;
        double refByNew = worldAxisMetres(pA, a1) + uy * targetSepM;
        double dPlane0Shift = refBxNew - refBx;
        double dPlane1Shift = refByNew - refBy;
        int tripleNullId = isHierarchicalTripleStarMap(bodies) ? hierarchicalTripleStellarNullId(bodies) : -1;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (tripleNullId >= 0) {
                if (!isHierarchicalTripleCompanionShiftBody(id, tripleNullId, bodies)) {
                    continue;
                }
            } else if (id == primaryId || isWideBinaryPrimaryBranchBody(id, primaryId, bodies)) {
                continue;
            } else if (innerArrivalStellarPairBarycentreBodyId(bodies) >= 0
                    && isInnerArrivalOuterTrunkBranchBody(id, e.getValue(), primaryId, bodies)) {
                continue;
            } else if (e.getValue().isScanBarycentreRow() && isPlanetBinaryNullParentId(id, bodies)
                    && planetBinaryBarycentreHierarchyParentMapKey(planetBinaryBarycentreMapKey(id), bodies)
                            == primaryId) {
                /*
                 * Coeus Null:14 etc.: scan row parent resolves to synthetic hub key, not star A, so
                 * isWideBinaryPrimaryBranchBody is false — do not companion-shift primary-branch planet binaries.
                 */
                continue;
            }
            double[] p = positions.get(e.getKey());
            if (p == null || p.length < 3) {
                continue;
            }
            double[] shifted = Arrays.copyOf(p, Math.max(3, p.length));
            shifted[a0] = worldAxisMetres(p, a0) + dPlane0Shift;
            shifted[a1] = worldAxisMetres(p, a1) + dPlane1Shift;
            positions.put(e.getKey(), shifted);
        }
        if (journalTrueScaleChord) {
            return;
        }
        if (hierarchical) {
            placeHierarchicalWideBinaryOnSystemBarycentre(positions, bodies, mapProjA0, mapProjA1);
        } else {
            recenterBinaryBarycentreInMapPlane(positions, bodies, mapProjA0, mapProjA1);
            offsetFlatWideBinaryCompanionsByJournalHelioSpread(positions, bodies, primaryId, a0, a1, ux, uy);
        }
    }

    /**
     * Flat wide binary with several companion stars at similar heliocentric distance (e.g. Eol Prou WK-N d7-539 B/C/D/E):
     * Kepler samples often collapse them to one map dot — nudge each star by its journal distance from the companion
     * mean along the axis perpendicular to the A–cluster chord.
     */
    private static void offsetFlatWideBinaryCompanionsByJournalHelioSpread(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int a0,
            int a1,
            double chordUx,
            double chordUy) {
        if (positions == null || bodies == null || primaryId < 0 || isHierarchicalWideBinary(bodies)) {
            return;
        }
        double perpX = -chordUy;
        double perpY = chordUx;
        if (!Double.isFinite(perpX) || !Double.isFinite(perpY)
                || (Math.abs(perpX) < 1e-12 && Math.abs(perpY) < 1e-12)) {
            perpX = 0.0;
            perpY = 1.0;
        }
        List<Integer> companions = new ArrayList<>();
        double sumD = 0.0;
        int nD = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (id == primaryId || isWideBinaryPrimaryBranchBody(id, primaryId, bodies)) {
                continue;
            }
            if (!isMapStellarBody(e.getValue())
                    || !orbitsWideBinarySystemBarycentre(e.getValue(), bodies, id)) {
                continue;
            }
            companions.add(Integer.valueOf(id));
            double d = e.getValue().getDistanceLs();
            if (Double.isFinite(d)) {
                sumD += d;
                nD++;
            }
        }
        if (companions.size() < 2 || nD == 0) {
            return;
        }
        double meanD = sumD / nD;
        for (Integer cid : companions) {
            BodyInfo b = bodies.get(cid);
            double[] p = positions.get(cid);
            if (b == null || p == null || p.length <= Math.max(a0, a1)) {
                continue;
            }
            double d = b.getDistanceLs();
            if (!Double.isFinite(d)) {
                continue;
            }
            double offM = (d - meanD) * LIGHT_SECOND_METRES;
            if (Math.abs(offM) < LIGHT_SECOND_METRES * 0.5) {
                continue;
            }
            double[] shifted = Arrays.copyOf(p, Math.max(3, p.length));
            shifted[a0] = worldAxisMetres(p, a0) + perpX * offM;
            shifted[a1] = worldAxisMetres(p, a1) + perpY * offM;
            positions.put(cid, shifted);
        }
    }

    /**
     * Centroid for placing the BCD companion trunk: branch stars and Null hubs only — not every planet at ~51k Ls,
     * which skews the direction away from star A's guide ring.
     */
    private static double[] hierarchicalCompanionClusterCentroidMapPlane(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int a0,
            int a1) {
        if (positions == null || bodies == null || primaryId < 0) {
            return null;
        }
        int tripleNullId = isHierarchicalTripleStarMap(bodies) ? hierarchicalTripleStellarNullId(bodies) : -1;
        double sumX = 0.0;
        double sumY = 0.0;
        int n = 0;
        if (tripleNullId >= 0) {
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                int id = e.getKey().intValue();
                if (!isHierarchicalTripleCompanionShiftBody(id, tripleNullId, bodies)) {
                    continue;
                }
                double[] p = positions.get(e.getKey());
                if (p == null || p.length <= Math.max(a0, a1)) {
                    continue;
                }
                double x = worldAxisMetres(p, a0);
                double y = worldAxisMetres(p, a1);
                if (!Double.isFinite(x) || !Double.isFinite(y)) {
                    continue;
                }
                sumX += x;
                sumY += y;
                n++;
            }
        } else {
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                int id = e.getKey().intValue();
                if (!contributesToHierarchicalCompanionCentroid(id, e.getValue(), primaryId, bodies)) {
                    continue;
                }
                double[] p = positions.get(e.getKey());
                if (p == null || p.length <= Math.max(a0, a1)) {
                    continue;
                }
                double x = worldAxisMetres(p, a0);
                double y = worldAxisMetres(p, a1);
                if (!Double.isFinite(x) || !Double.isFinite(y)) {
                    continue;
                }
                sumX += x;
                sumY += y;
                n++;
            }
            for (Map.Entry<Integer, double[]> e : positions.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                int id = e.getKey().intValue();
                if (!isPlanetBinaryBarycentreMapKey(id)) {
                    continue;
                }
                double[] p = e.getValue();
                if (p.length <= Math.max(a0, a1)) {
                    continue;
                }
                double x = worldAxisMetres(p, a0);
                double y = worldAxisMetres(p, a1);
                if (!Double.isFinite(x) || !Double.isFinite(y)) {
                    continue;
                }
                sumX += x;
                sumY += y;
                n++;
            }
        }
        if (n <= 0) {
            return null;
        }
        return new double[] { sumX / n, sumY / n };
    }

    private static boolean contributesToHierarchicalCompanionCentroid(int id, BodyInfo b, int primaryId,
            Map<Integer, BodyInfo> bodies) {
        if (b == null || bodies == null || id == primaryId) {
            return false;
        }
        if (b.isScanBarycentreRow()) {
            return true;
        }
        if (isWideBinaryPrimaryBranchBody(id, primaryId, bodies)) {
            return false;
        }
        if (isMapStellarBody(b) || isStellarBody(b) || isStellarDirectNullMember(b, bodies)) {
            String letter = stellarBranchLetter(b);
            if (letter == null || "A".equalsIgnoreCase(letter)) {
                return false;
            }
            BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
            double dP = primary != null ? primary.getDistanceLs() : 0.0;
            double d = b.getDistanceLs();
            if (Double.isFinite(d) && Double.isFinite(dP) && Math.abs(d - dP) < 2_000.0) {
                return false;
            }
            return true;
        }
        return false;
    }

    /**
     * {@code +} markers use scan-row map keys; copy map positions from synthetic Null hub keys after layout.
     */
    /**
     * After A-branch / mutual-orbit alignment, nudge the companion trunk so its cluster centroid sits on the
     * A↔BCD guide ring rim (matches {@link #appendHierarchicalSystemBarycentreRing}).
     */
    /** Map-plane centroid of the BCD companion trunk (stars + Null hubs), for tests and debug logs. */
    public static double[] companionClusterCentroidMapPlane(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int a0,
            int a1) {
        return hierarchicalCompanionClusterCentroidMapPlane(positions, bodies, primaryId, a0, a1);
    }

    /** Map-plane distance from primary A to the companion-cluster centroid (metres). */
    public static double hierarchicalCompanionCentroidChordMetres(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int mapProjA0,
            int mapProjA1) {
        if (positions == null || bodies == null) {
            return Double.NaN;
        }
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return Double.NaN;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return Double.NaN;
        }
        double[] aPos = positions.get(Integer.valueOf(primaryId));
        double[] cc = hierarchicalCompanionClusterCentroidMapPlane(positions, bodies, primaryId, a0, a1);
        if (aPos == null || cc == null || aPos.length <= Math.max(a0, a1)) {
            return Double.NaN;
        }
        return Math.hypot(cc[0] - worldAxisMetres(aPos, a0), cc[1] - worldAxisMetres(aPos, a1));
    }

    /**
     * True when companion stars sit at similar heliocentric distance from A (shared outer trunk, e.g. Eor Aowsy B/C/D
     * ~50k Ls). Skip outer-chord restore for inner+outer pairs (EOL PROU B ~225 Ls vs C ~11k Ls).
     */
    private static boolean hierarchicalCompanionStarsShareOuterTrunkHeliocentricScale(Map<Integer, BodyInfo> bodies,
            int primaryId) {
        if (bodies == null || primaryId < 0) {
            return false;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        double minLs = Double.POSITIVE_INFINITY;
        double maxLs = 0.0;
        int n = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getKey().intValue() == primaryId) {
                continue;
            }
            if (!contributesToHierarchicalCompanionCentroid(e.getKey().intValue(), e.getValue(), primaryId, bodies)
                    || e.getValue().isScanBarycentreRow()) {
                continue;
            }
            double d = e.getValue().getDistanceLs();
            if (!Double.isFinite(d)) {
                continue;
            }
            double helio = Math.abs(d - dP);
            if (helio < 100.0) {
                continue;
            }
            minLs = Math.min(minLs, helio);
            maxLs = Math.max(maxLs, helio);
            n++;
        }
        /* Single outer companion (AB inner pair + C) still needs trunk chord restore. */
        if (n < 2) {
            return true;
        }
        if (maxLs < 5_000.0 || !Double.isFinite(minLs) || minLs < 100.0) {
            return false;
        }
        return maxLs / minLs < 3.0;
    }

    /**
     * After {@link #alignPlanetBinaryGroupsOnMapPlane} reshapes inner mutual orbits, rigidly translate the companion
     * trunk so the map-plane outermost star matches journal {@code |Δ DistanceFromArrivalLS|} from A (not centroid —
     * skewed B/D/C phase collapses centroid scale).
     */
    public static void restoreTrueScaleHierarchicalOuterCompanionChord(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int mapProjA0,
            int mapProjA1) {
        if (positions == null || bodies == null || !isHierarchicalWideBinary(bodies)
                || isHierarchicalTripleStarMap(bodies)) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0 || !hierarchicalCompanionStarsShareOuterTrunkHeliocentricScale(bodies, primaryId)) {
            return;
        }
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return;
        }
        double targetSepM = hierarchicalCompanionJournalHelioSepMetres(bodies, primaryId);
        if (!Double.isFinite(targetSepM) || targetSepM < LIGHT_SECOND_METRES) {
            int companionId = wideBinaryCompanionAnchorStarId(bodies, positions, primaryId);
            if (companionId < 0) {
                return;
            }
            BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
            BodyInfo companion = bodies.get(Integer.valueOf(companionId));
            targetSepM = wideBinaryFlattenTargetSepMetres(primary, companion, bodies, true);
            if (!Double.isFinite(targetSepM) || targetSepM < LIGHT_SECOND_METRES) {
                return;
            }
        }
        double[] aPos = positions.get(Integer.valueOf(primaryId));
        if (aPos == null || aPos.length <= Math.max(a0, a1)) {
            return;
        }
        double ax = worldAxisMetres(aPos, a0);
        double ay = worldAxisMetres(aPos, a1);
        if (hasHierarchicalCompanionMisParentedToPrimary(bodies, primaryId)) {
            double refDist = misParentedCompanionBranchMinChordMetres(positions, bodies, primaryId, a0, a1);
            if (!Double.isFinite(refDist) || refDist <= LIGHT_SECOND_METRES) {
                double[] centroid = hierarchicalCompanionClusterCentroidMapPlane(positions, bodies, primaryId, a0, a1);
                refDist = centroid != null ? Math.hypot(centroid[0] - ax, centroid[1] - ay) : Double.NaN;
            }
            if (Double.isFinite(refDist) && refDist > LIGHT_SECOND_METRES && targetSepM > refDist * 1.02) {
                scaleCompanionBranchRadiallyFromPrimary(positions, bodies, primaryId, targetSepM / refDist, a0, a1);
            }
            return;
        }
        double[] outer = hierarchicalOutermostCompanionMapPlane(positions, bodies, primaryId, a0, a1);
        if (outer == null) {
            return;
        }
        double dx = outer[0] - ax;
        double dy = outer[1] - ay;
        double dist = Math.hypot(dx, dy);
        double ux = dist > LIGHT_SECOND_METRES ? dx / dist : 1.0;
        double uy = dist > LIGHT_SECOND_METRES ? dy / dist : 0.0;
        double targetOx = ax + ux * targetSepM;
        double targetOy = ay + uy * targetSepM;
        shiftMapPlaneBranch(positions, bodies, primaryId, -1, targetOx - outer[0], targetOy - outer[1], a0, a1);
    }

    private static boolean hasHierarchicalCompanionMisParentedToPrimary(Map<Integer, BodyInfo> bodies, int primaryId) {
        if (bodies == null || primaryId < 0) {
            return false;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getValue() != null
                    && isHierarchicalCompanionBranchStarMisParentedToPrimary(e.getValue(), primaryId, bodies)) {
                return true;
            }
        }
        return false;
    }

    /** Shortest map-plane chord from A to a cache-mis-parented B/C/D branch star (RockHound-style layout restore). */
    private static double misParentedCompanionBranchMinChordMetres(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int a0,
            int a1) {
        if (positions == null || bodies == null || primaryId < 0) {
            return Double.NaN;
        }
        double[] aPos = positions.get(Integer.valueOf(primaryId));
        if (aPos == null || aPos.length <= Math.max(a0, a1)) {
            return Double.NaN;
        }
        double ax = worldAxisMetres(aPos, a0);
        double ay = worldAxisMetres(aPos, a1);
        double best = Double.POSITIVE_INFINITY;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null
                    || !isHierarchicalCompanionBranchStarMisParentedToPrimary(e.getValue(), primaryId, bodies)) {
                continue;
            }
            double[] p = positions.get(e.getKey());
            if (p == null || p.length <= Math.max(a0, a1)) {
                continue;
            }
            double d = Math.hypot(worldAxisMetres(p, a0) - ax, worldAxisMetres(p, a1) - ay);
            if (Double.isFinite(d)) {
                best = Math.min(best, d);
            }
        }
        return best < Double.POSITIVE_INFINITY ? best : Double.NaN;
    }

    /** Max journal heliocentric Ls from primary to companion-trunk stars (B/C/D), for true-scale chord restore. */
    private static double hierarchicalCompanionJournalHelioSepMetres(Map<Integer, BodyInfo> bodies, int primaryId) {
        if (bodies == null || primaryId < 0) {
            return Double.NaN;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        double bestLs = Double.NaN;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue().isScanBarycentreRow()) {
                continue;
            }
            if (!contributesToHierarchicalCompanionCentroid(e.getKey().intValue(), e.getValue(), primaryId, bodies)) {
                continue;
            }
            double d = e.getValue().getDistanceLs();
            if (!Double.isFinite(d) || !Double.isFinite(dP)) {
                continue;
            }
            double helio = Math.abs(d - dP);
            if (helio < 5_000.0) {
                continue;
            }
            if (!Double.isFinite(bestLs) || helio > bestLs) {
                bestLs = helio;
            }
        }
        return Double.isFinite(bestLs) ? bestLs * LIGHT_SECOND_METRES : Double.NaN;
    }

    /** Expand or contract companion-trunk map positions radially from star A (cache-mis-parented B/C/D clusters). */
    private static void scaleCompanionBranchRadiallyFromPrimary(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            double radialScale,
            int a0,
            int a1) {
        if (positions == null || bodies == null || primaryId < 0 || !Double.isFinite(radialScale)
                || Math.abs(radialScale - 1.0) < 1.0e-6) {
            return;
        }
        double[] aPos = positions.get(Integer.valueOf(primaryId));
        if (aPos == null || aPos.length <= Math.max(a0, a1)) {
            return;
        }
        double ax = worldAxisMetres(aPos, a0);
        double ay = worldAxisMetres(aPos, a1);
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (isWideBinaryPrimaryBranchBody(id, primaryId, bodies)) {
                continue;
            }
            double[] p = positions.get(e.getKey());
            if (p == null || p.length <= Math.max(a0, a1)) {
                continue;
            }
            double px = worldAxisMetres(p, a0);
            double py = worldAxisMetres(p, a1);
            double[] scaled = Arrays.copyOf(p, Math.max(3, p.length));
            scaled[a0] = ax + (px - ax) * radialScale;
            scaled[a1] = ay + (py - ay) * radialScale;
            positions.put(e.getKey(), scaled);
        }
        for (Map.Entry<Integer, double[]> e : positions.entrySet()) {
            if (e.getKey() == null || e.getKey().intValue() >= 0) {
                continue;
            }
            double[] p = e.getValue();
            if (p == null || p.length <= Math.max(a0, a1)) {
                continue;
            }
            double px = worldAxisMetres(p, a0);
            double py = worldAxisMetres(p, a1);
            double[] scaled = Arrays.copyOf(p, Math.max(3, p.length));
            scaled[a0] = ax + (px - ax) * radialScale;
            scaled[a1] = ay + (py - ay) * radialScale;
            positions.put(e.getKey(), scaled);
        }
    }

    public static void snapCompanionClusterOntoTrunkRing(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            Instant now,
            int a0,
            int a1,
            boolean freezeBarycentreStars) {
        if (positions == null || bodies == null || !isHierarchicalWideBinary(bodies)
                || innerArrivalStellarPairBarycentreBodyId(bodies) >= 0) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return;
        }
        double[] aPos = positions.get(Integer.valueOf(primaryId));
        int needLen = Math.max(a0, a1) + 1;
        if (aPos == null || aPos.length < needLen) {
            return;
        }
        double ax = worldAxisMetres(aPos, a0);
        double ay = worldAxisMetres(aPos, a1);
        double[] cc = hierarchicalCompanionClusterCentroidMapPlane(positions, bodies, primaryId, a0, a1);
        if (cc == null) {
            return;
        }
        double cx = cc[0];
        double cy = cc[1];
        double mx = (ax + cx) * 0.5;
        double my = (ay + cy) * 0.5;
        double chord = Math.hypot(cx - ax, cy - ay);
        if (!(chord > LIGHT_SECOND_METRES)) {
            return;
        }
        double halfR = chord * 0.5;
        double dx = cx - mx;
        double dy = cy - my;
        double d = Math.hypot(dx, dy);
        if (!(d > 1.0)) {
            return;
        }
        double rimX = mx + dx / d * halfR;
        double rimY = my + dy / d * halfR;
        double shift0 = rimX - cx;
        double shift1 = rimY - cy;
        if (Math.abs(shift0) < 1.0 && Math.abs(shift1) < 1.0) {
            return;
        }
        shiftMapPlaneBranch(positions, bodies, primaryId, -1, shift0, shift1, a0, a1);
        alignPlanetBinaryGroupsOnMapPlane(positions, bodies, now, a0, a1, freezeBarycentreStars);
    }

    /**
     * True-scale hierarchical maps: place inner {@code ScanBaryCentre} hubs from journal heliocentric distance along
     * the A→outer-companion axis (wide-binary flatten can leave hubs at companion-cluster scale).
     */
    public static void placeTrueScaleHierarchicalScanHubs(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int mapProjA0,
            int mapProjA1) {
        if (positions == null || bodies == null || !isHierarchicalWideBinary(bodies)
                || isHierarchicalTripleStarMap(bodies)
                || innerArrivalStellarPairBarycentreBodyId(bodies) >= 0) {
            return;
        }
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        double outerHelioLs = 0.0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue().isScanBarycentreRow()) {
                continue;
            }
            if (!contributesToHierarchicalCompanionCentroid(e.getKey().intValue(), e.getValue(), primaryId, bodies)) {
                continue;
            }
            double d = e.getValue().getDistanceLs();
            if (Double.isFinite(d)) {
                outerHelioLs = Math.max(outerHelioLs, Math.abs(d - dP));
            }
        }
        if (outerHelioLs < 500.0) {
            return;
        }
        double[] aPos = positions.get(Integer.valueOf(primaryId));
        double[] outer = hierarchicalOutermostCompanionMapPlane(positions, bodies, primaryId, a0, a1);
        if (aPos == null || outer == null) {
            return;
        }
        int needLen = Math.max(a0, a1) + 1;
        if (aPos.length < needLen) {
            return;
        }
        double ax = worldAxisMetres(aPos, a0);
        double ay = worldAxisMetres(aPos, a1);
        double mapOuter = Math.hypot(outer[0] - ax, outer[1] - ay);
        if (!(mapOuter > MIN_FALLBACK_ORBIT_RADIUS_METRES)) {
            return;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int nullId = e.getKey().intValue();
            if (isHierarchicalOuterStellarNullPair(nullId, bodies)) {
                continue;
            }
            double d = e.getValue().getDistanceLs();
            if (!Double.isFinite(d)) {
                continue;
            }
            double helio = Math.abs(d - dP);
            if (helio >= outerHelioLs * 0.45 || helio > 5_000.0) {
                continue;
            }
            double mapInner = mapOuter * (helio / outerHelioLs);
            double bx = ax + (outer[0] - ax) * (mapInner / mapOuter);
            double by = ay + (outer[1] - ay) * (mapInner / mapOuter);
            int hubKey = planetBinaryBarycentreMapKey(nullId);
            double[] template = positions.get(Integer.valueOf(hubKey));
            if (template == null) {
                template = positions.get(Integer.valueOf(primaryId));
            }
            int len = Math.max(needLen, template != null ? template.length : 3);
            double[] hub = template != null ? Arrays.copyOf(template, len) : new double[len];
            hub[a0] = bx;
            hub[a1] = by;
            positions.put(Integer.valueOf(hubKey), hub);
            positions.put(Integer.valueOf(nullId), Arrays.copyOf(hub, len));
        }
    }

    public static void syncScanBarycentreRowPositionsToSyntheticHubs(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies) {
        if (positions == null || bodies == null) {
            return;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int nullId = e.getKey().intValue();
            double[] hub = positions.get(Integer.valueOf(planetBinaryBarycentreMapKey(nullId)));
            if (hub == null || hub.length < 2) {
                continue;
            }
            positions.put(e.getKey(), Arrays.copyOf(hub, Math.max(3, hub.length)));
        }
    }

    /**
     * Four-star hierarchies: A and the BCD cluster sit on opposite sides of the system barycentre (map origin), not
     * with A at the centre of the large mutual-orbit ring.
     */
    public static void placeHierarchicalWideBinaryOnSystemBarycentre(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int mapProjA0,
            int mapProjA1) {
        if (positions == null || bodies == null || !isHierarchicalWideBinary(bodies)) {
            return;
        }
        if (isHierarchicalTripleStarMap(bodies)) {
            placeHierarchicalTripleStarCluster(positions, bodies, mapProjA0, mapProjA1);
            return;
        }
        if (!hierarchicalCompanionBranchStarsCohesive(bodies)
                && countNonPrimaryHierarchicalBranchStars(bodies) == 2) {
            placeHierarchicalWideBinaryInnerOuterPair(positions, bodies, mapProjA0, mapProjA1);
            return;
        }
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return;
        }
        double[] pA = positions.get(Integer.valueOf(primaryId));
        if (pA == null || pA.length < 3) {
            return;
        }
        double ax = worldAxisMetres(pA, a0);
        double ay = worldAxisMetres(pA, a1);
        double refBx = ax;
        double refBy = ay;
        double[] companionCentroid = hierarchicalCompanionClusterCentroidMapPlane(positions, bodies, primaryId, a0,
                a1);
        if (companionCentroid != null) {
            refBx = companionCentroid[0];
            refBy = companionCentroid[1];
        }
        double halfSepM = HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS * LIGHT_SECOND_METRES * 0.5;
        double dx = refBx - ax;
        double dy = refBy - ay;
        double sep = Math.hypot(dx, dy);
        double ux = sep > LIGHT_SECOND_METRES ? dx / sep : 1.0;
        double uy = sep > LIGHT_SECOND_METRES ? dy / sep : 0.0;
        double targetAx = -ux * halfSepM;
        double targetAy = -uy * halfSepM;
        double targetBx = ux * halfSepM;
        double targetBy = uy * halfSepM;
        shiftMapPlaneBranch(positions, bodies, primaryId, primaryId, targetAx - ax, targetAy - ay, a0, a1);
        shiftMapPlaneBranch(positions, bodies, primaryId, -1, targetBx - refBx, targetBy - refBy, a0, a1);
        syncScanBarycentreRowPositionsToSyntheticHubs(positions, bodies);
    }

    /**
     * Three stars when B is near A and C is far (e.g. Eol Prou UP-N d7-288): do not shift B and C as one centroid —
     * inner B (+ inner Null hub) on a short A–bary trunk, outer C on the wide companion chord.
     */
    private static void placeHierarchicalWideBinaryInnerOuterPair(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int mapProjA0,
            int mapProjA1) {
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        int outerId = hierarchicalOuterBranchStarIdByHelio(bodies, primaryId);
        int innerId = hierarchicalInnerBranchStarIdByHelio(bodies, primaryId, outerId);
        if (primaryId < 0 || outerId < 0 || innerId < 0) {
            return;
        }
        double[] pA = positions.get(Integer.valueOf(primaryId));
        double[] pOuter = positions.get(Integer.valueOf(outerId));
        if (pA == null || pOuter == null || pA.length < 3 || pOuter.length < 3) {
            return;
        }
        double ax = worldAxisMetres(pA, a0);
        double ay = worldAxisMetres(pA, a1);
        double ox = worldAxisMetres(pOuter, a0);
        double oy = worldAxisMetres(pOuter, a1);
        double dx = ox - ax;
        double dy = oy - ay;
        double journalSep = Math.hypot(dx, dy);
        double ux = journalSep > LIGHT_SECOND_METRES ? dx / journalSep : 1.0;
        double uy = journalSep > LIGHT_SECOND_METRES ? dy / journalSep : 0.0;
        double[] innerCentroid = hierarchicalInnerCompanionCentroidExcludingOuter(
                positions, bodies, primaryId, outerId, a0, a1);
        double refBx = innerCentroid != null ? innerCentroid[0] : ox;
        double refBy = innerCentroid != null ? innerCentroid[1] : oy;
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        BodyInfo innerStar = bodies.get(Integer.valueOf(innerId));
        BodyInfo outerStar = bodies.get(Integer.valueOf(outerId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        double innerHelioLs = innerStar != null && Double.isFinite(innerStar.getDistanceLs())
                ? Math.abs(innerStar.getDistanceLs() - dP)
                : HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS;
        double outerHelioLs = outerStar != null && Double.isFinite(outerStar.getDistanceLs())
                ? Math.abs(outerStar.getDistanceLs() - dP)
                : HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS;
        boolean innerArrival = innerArrivalStellarPairBarycentreBodyId(bodies) >= 0;
        double innerTargetM = Math.max(
                HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS * LIGHT_SECOND_METRES * 0.5,
                Math.min(innerHelioLs * LIGHT_SECOND_METRES,
                        HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS * LIGHT_SECOND_METRES * 0.35));
        double outerTargetM = innerArrival
                ? Math.max(innerTargetM * 4.0,
                        Math.min(outerHelioLs * LIGHT_SECOND_METRES,
                                HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS * LIGHT_SECOND_METRES))
                : Math.max(innerTargetM * 4.0,
                        Math.min(outerHelioLs * LIGHT_SECOND_METRES,
                                HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS * LIGHT_SECOND_METRES));
        double targetAx = -ux * innerTargetM * 0.15;
        double targetAy = -uy * innerTargetM * 0.15;
        double targetInnerBx = ax + ux * innerTargetM;
        double targetInnerBy = ay + uy * innerTargetM;
        double targetOuterBx = ax + ux * outerTargetM;
        double targetOuterBy = ay + uy * outerTargetM;
        shiftMapPlaneBranch(positions, bodies, primaryId, primaryId, targetAx - ax, targetAy - ay, a0, a1);
        shiftHierarchicalInnerCompanionBranch(positions, bodies, primaryId, outerId, innerId,
                targetInnerBx - refBx, targetInnerBy - refBy, a0, a1);
        if (innerArrivalStellarPairBarycentreBodyId(bodies) >= 0) {
            shiftHierarchicalOuterCompanionBranch(positions, bodies, primaryId, outerId,
                    targetOuterBx - ox, targetOuterBy - oy, a0, a1);
        } else {
            shiftSingleBodyOnMapPlane(positions, outerId, targetOuterBx - ox, targetOuterBy - oy, a0, a1);
        }
        syncScanBarycentreRowPositionsToSyntheticHubs(positions, bodies);
    }

    /**
     * {@code Null:1} subtree for inner-arrival wide binaries: A, B, A/B/AB majors and moons — not the outer C trunk.
     */
    private static boolean isInnerArrivalInnerSubTreeBody(int id, BodyInfo b, Map<Integer, BodyInfo> bodies) {
        if (b == null || bodies == null) {
            return false;
        }
        int innerBary = innerArrivalStellarPairBarycentreBodyId(bodies);
        if (innerBary < 0) {
            return false;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId >= 0 && isInnerArrivalOuterTrunkBranchBody(id, b, primaryId, bodies)) {
            return false;
        }
        int hubKey = planetBinaryBarycentreMapKey(innerBary);
        if (id == innerBary || id == hubKey) {
            return true;
        }
        if (b.getImmediateParentBodyId() == innerBary || referencesJournalNull(b, innerBary)) {
            return true;
        }
        int cur = resolveOrbitParentBodyId(b, bodies, id);
        for (int hop = 0; hop < 32 && cur >= 0; hop++) {
            if (cur == hubKey || cur == innerBary || cur == primaryId) {
                return true;
            }
            if (primaryId >= 0 && isInnerArrivalOuterTrunkBranchBody(cur,
                    bodies.get(Integer.valueOf(cur)), primaryId, bodies)) {
                return false;
            }
            BodyInfo par = bodies.get(Integer.valueOf(cur));
            if (par == null) {
                if (isPlanetBinaryBarycentreMapKey(cur)) {
                    int nullId = journalNullIdFromPlanetBinaryBarycentreMapKey(cur);
                    if (nullId == innerBary) {
                        return true;
                    }
                }
                break;
            }
            cur = resolveOrbitParentBodyId(par, bodies, cur);
        }
        BodyInfo primary = primaryId >= 0 ? bodies.get(Integer.valueOf(primaryId)) : null;
        double dArrival = primary != null ? primary.getDistanceLs() : 0.0;
        double d = b.getDistanceLs();
        if (!Double.isFinite(d) || Math.abs(d - dArrival) > 12_000.0) {
            return false;
        }
        String prefix = multiTokenDesignationPrefix(b);
        if (prefix == null) {
            String branch = designationBranchLetter(b);
            return branch != null && !"C".equalsIgnoreCase(branch);
        }
        return prefix.toUpperCase(Locale.ROOT).startsWith("A")
                || prefix.toUpperCase(Locale.ROOT).startsWith("B");
    }

    /**
     * Place inner {@code Null:N} hub and all A/B/AB bodies from journal heliocentric hints; C branch on outer chord.
     */
    private static void anchorInnerArrivalSubTreeOnMapPlane(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            Instant now,
            int p0,
            int p1,
            boolean freezeBarycentreStars) {
        if (positions == null || bodies == null) {
            return;
        }
        int innerBary = innerArrivalStellarPairBarycentreBodyId(bodies);
        if (innerBary < 0) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        int outerId = hierarchicalOuterBranchStarIdByHelio(bodies, primaryId);
        if (primaryId < 0 || outerId < 0) {
            return;
        }
        double[] pA = positions.get(Integer.valueOf(primaryId));
        double[] pC = positions.get(Integer.valueOf(outerId));
        double ux = 1.0;
        double uy = 0.0;
        if (pA != null && pC != null && pA.length > Math.max(p0, p1) && pC.length > Math.max(p0, p1)) {
            double dx = worldAxisMetres(pC, p0) - worldAxisMetres(pA, p0);
            double dy = worldAxisMetres(pC, p1) - worldAxisMetres(pA, p1);
            double sep = Math.hypot(dx, dy);
            if (sep > LIGHT_SECOND_METRES) {
                ux = dx / sep;
                uy = dy / sep;
            }
        }
        double outerHalfM = HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS * LIGHT_SECOND_METRES * 0.5;
        double innerAnchorM = outerHalfM * 0.12;
        int needLen = Math.max(3, Math.max(p0, p1) + 1);
        double[] hubPos = new double[needLen];
        hubPos[p0] = -ux * innerAnchorM;
        hubPos[p1] = -uy * innerAnchorM;
        int hubKey = planetBinaryBarycentreMapKey(innerBary);
        positions.put(Integer.valueOf(hubKey), Arrays.copyOf(hubPos, needLen));
        positions.put(Integer.valueOf(innerBary), Arrays.copyOf(hubPos, needLen));

        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        BodyInfo outerStar = bodies.get(Integer.valueOf(outerId));
        double dArrival = primary != null ? primary.getDistanceLs() : 0.0;
        double dOuterStar = outerStar != null ? outerStar.getDistanceLs() : dArrival;
        Instant t = now != null ? now : Instant.now();

        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            BodyInfo b = e.getValue();
            if (id == outerId || isInnerArrivalOuterTrunkBranchBody(id, b, primaryId, bodies)) {
                continue;
            }
            if (!isInnerArrivalInnerSubTreeBody(id, b, bodies)) {
                continue;
            }
            if (b.isScanBarycentreRow() || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            double helioLs = Math.max(0.0, Math.abs(b.getDistanceLs() - dArrival));
            if (isMapStellarBody(b) || isStellarBody(b)) {
                helioLs = Math.max(HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS * 0.05,
                        Math.min(helioLs, HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS * 0.35));
            }
            double[] rel = mapPlaneOffsetMetresAtHintLs(b, helioLs, t, p0, p1, freezeBarycentreStars);
            positions.put(e.getKey(), combineParentAndRelativeOffset(hubPos, rel, p0, p1));
        }

        double[] outerPos = new double[needLen];
        outerPos[p0] = ux * outerHalfM;
        outerPos[p1] = uy * outerHalfM;
        positions.put(Integer.valueOf(outerId), outerPos);
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (id == outerId) {
                continue;
            }
            BodyInfo b = e.getValue();
            if (!isInnerArrivalOuterTrunkBranchBody(id, b, primaryId, bodies)) {
                continue;
            }
            if (b.isScanBarycentreRow() || isMoonSatelliteBody(b, bodies)) {
                continue;
            }
            double helioLs = Math.max(1.0, Math.abs(b.getDistanceLs() - dOuterStar));
            double[] rel = mapPlaneOffsetMetresAtHintLs(b, helioLs, t, p0, p1, freezeBarycentreStars);
            positions.put(e.getKey(), combineParentAndRelativeOffset(outerPos, rel, p0, p1));
        }
    }

    /**
     * Inner-arrival wide binary (TV-A / AE-R c5-465): model {@link org.dce.systemmodel.model.OrbitRing}s for
     * individual stars and the inner {@code Null:N} hub duplicate the trunk strokes from
     * {@link #appendInnerArrivalWideBinaryOrbitPolylines}.
     */
    public static boolean shouldSkipModelOrbitRingForInnerArrivalDisplay(
            int bodyId, int parentId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null) {
            return false;
        }
        int innerBary = innerArrivalStellarPairBarycentreBodyId(bodies);
        if (innerBary < 0) {
            return false;
        }
        if (isPlanetBinaryBarycentreMapKey(bodyId)
                && journalNullIdFromPlanetBinaryBarycentreMapKey(bodyId) == innerBary) {
            return true;
        }
        BodyInfo b = bodies.get(Integer.valueOf(bodyId));
        if (b == null) {
            return false;
        }
        return shouldSkipOwnOrbitStrokeForInnerArrivalWideBinary(bodyId, b, bodies, parentId);
    }

    /**
     * Inner-arrival wide binary (TV-A / AE-R c5-465): per-star Kepler strokes duplicate the A–B mutual ring and
     * inner-hub→C trunk drawn by {@link #appendInnerArrivalWideBinaryOrbitRings}.
     */
    private static boolean shouldSkipOwnOrbitStrokeForInnerArrivalWideBinary(
            int bodyId, BodyInfo b, Map<Integer, BodyInfo> bodies, int pId) {
        if (bodies == null || b == null || !isMapStellarBody(b)) {
            return false;
        }
        int innerBary = innerArrivalStellarPairBarycentreBodyId(bodies);
        if (innerBary < 0) {
            return false;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId >= 0 && isInnerArrivalOuterTrunkBranchBody(bodyId, b, primaryId, bodies)) {
            return true;
        }
        int hubKey = planetBinaryBarycentreMapKey(innerBary);
        return bodyId == primaryId || b.getImmediateParentBodyId() == innerBary || pId == hubKey || pId == innerBary;
    }

    private static boolean isInnerArrivalOuterTrunkBranchBody(
            int id, BodyInfo b, int primaryId, Map<Integer, BodyInfo> bodies) {
        if (b == null || bodies == null || primaryId < 0) {
            return false;
        }
        int outerId = hierarchicalOuterBranchStarIdByHelio(bodies, primaryId);
        if (outerId < 0) {
            return false;
        }
        if (id == outerId) {
            return true;
        }
        BodyInfo outer = bodies.get(Integer.valueOf(outerId));
        String outerBranch = stellarBranchLetter(outer);
        if (outerBranch == null) {
            outerBranch = resolvedDesignationBranchLetter(outer, bodies);
        }
        if (outerBranch == null) {
            return false;
        }
        if (b.isScanBarycentreRow()) {
            return isHierarchicalOuterStellarNullPair(id, bodies);
        }
        String branch = resolvedDesignationBranchLetter(b, bodies);
        return outerBranch.equalsIgnoreCase(branch);
    }

    private static void shiftHierarchicalOuterCompanionBranch(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int outerId,
            double dPlane0,
            double dPlane1,
            int a0,
            int a1) {
        if (positions == null || bodies == null) {
            return;
        }
        if (!Double.isFinite(dPlane0) || !Double.isFinite(dPlane1)) {
            return;
        }
        if (Math.abs(dPlane0) < 1.0 && Math.abs(dPlane1) < 1.0) {
            return;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (!isInnerArrivalOuterTrunkBranchBody(id, e.getValue(), primaryId, bodies)) {
                continue;
            }
            shiftSingleBodyOnMapPlane(positions, id, dPlane0, dPlane1, a0, a1);
        }
        for (Map.Entry<Integer, double[]> e : positions.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !isPlanetBinaryBarycentreMapKey(e.getKey().intValue())) {
                continue;
            }
            int nullId = journalNullIdFromPlanetBinaryBarycentreMapKey(e.getKey().intValue());
            if (!isHierarchicalOuterStellarNullPair(nullId, bodies)) {
                BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
                if (scanRow != null) {
                    int hostStar = planetBinaryBarycentreHierarchyParentMapKey(e.getKey().intValue(), bodies);
                    BodyInfo host = hostStar >= 0 ? bodies.get(Integer.valueOf(hostStar)) : null;
                    String hostBranch = host != null ? resolvedDesignationBranchLetter(host, bodies) : null;
                    BodyInfo outer = bodies.get(Integer.valueOf(outerId));
                    String outerBranch = outer != null ? resolvedDesignationBranchLetter(outer, bodies) : null;
                    if (hostBranch == null || outerBranch == null || !outerBranch.equalsIgnoreCase(hostBranch)) {
                        continue;
                    }
                } else {
                    continue;
                }
            }
            shiftSingleBodyOnMapPlane(positions, e.getKey().intValue(), dPlane0, dPlane1, a0, a1);
            BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
            if (scanRow != null) {
                shiftSingleBodyOnMapPlane(positions, nullId, dPlane0, dPlane1, a0, a1);
            }
        }
    }

    private static int hierarchicalOuterBranchStarIdByHelio(Map<Integer, BodyInfo> bodies, int primaryId) {
        if (bodies == null || primaryId < 0) {
            return -1;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        int bestId = -1;
        double bestHelio = -1.0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int id = e.getKey().intValue();
            if (id == primaryId) {
                continue;
            }
            String letter = stellarBranchLetter(e.getValue());
            if (letter == null || "A".equals(letter)) {
                continue;
            }
            if (!isMapStellarBody(e.getValue()) && !isStellarBody(e.getValue())) {
                continue;
            }
            double helio = Math.abs(e.getValue().getDistanceLs() - dP);
            if (helio > bestHelio) {
                bestHelio = helio;
                bestId = id;
            }
        }
        return bestId;
    }

    private static int hierarchicalInnerBranchStarIdByHelio(
            Map<Integer, BodyInfo> bodies, int primaryId, int outerId) {
        if (bodies == null || primaryId < 0) {
            return -1;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        int bestId = -1;
        double bestHelio = Double.POSITIVE_INFINITY;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int id = e.getKey().intValue();
            if (id == primaryId || id == outerId) {
                continue;
            }
            String letter = stellarBranchLetter(e.getValue());
            if (letter == null || "A".equals(letter)) {
                continue;
            }
            if (!isMapStellarBody(e.getValue()) && !isStellarBody(e.getValue())) {
                continue;
            }
            double helio = Math.abs(e.getValue().getDistanceLs() - dP);
            if (helio < bestHelio) {
                bestHelio = helio;
                bestId = id;
            }
        }
        return bestId;
    }

    private static double[] hierarchicalInnerCompanionCentroidExcludingOuter(
            Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int outerId,
            int a0,
            int a1) {
        if (positions == null || bodies == null || primaryId < 0) {
            return null;
        }
        double sumX = 0.0;
        double sumY = 0.0;
        int n = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (id == outerId || id == primaryId) {
                continue;
            }
            if (!isHierarchicalInnerPlacementMember(id, e.getValue(), primaryId, outerId, bodies)) {
                continue;
            }
            double[] p = positions.get(e.getKey());
            if (p == null || p.length <= Math.max(a0, a1)) {
                continue;
            }
            sumX += worldAxisMetres(p, a0);
            sumY += worldAxisMetres(p, a1);
            n++;
        }
        for (Map.Entry<Integer, double[]> e : positions.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !isPlanetBinaryBarycentreMapKey(e.getKey().intValue())) {
                continue;
            }
            int nullId = journalNullIdFromPlanetBinaryBarycentreMapKey(e.getKey().intValue());
            if (isHierarchicalOuterStellarNullPair(nullId, bodies)) {
                continue;
            }
            BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
            if (scanRow != null && scanRow.isScanBarycentreRow()) {
                double d = scanRow.getDistanceLs();
                BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
                BodyInfo outer = bodies.get(Integer.valueOf(outerId));
                double dP = primary != null ? primary.getDistanceLs() : 0.0;
                double dO = outer != null ? outer.getDistanceLs() : dP;
                if (Double.isFinite(d) && Double.isFinite(dO) && Math.abs(d - dP) >= Math.abs(dO - dP) * 0.55) {
                    continue;
                }
            }
            double[] p = e.getValue();
            if (p.length <= Math.max(a0, a1)) {
                continue;
            }
            sumX += worldAxisMetres(p, a0);
            sumY += worldAxisMetres(p, a1);
            n++;
        }
        return n > 0 ? new double[] { sumX / n, sumY / n } : null;
    }

    private static boolean isHierarchicalInnerPlacementMember(
            int id, BodyInfo b, int primaryId, int outerId, Map<Integer, BodyInfo> bodies) {
        if (b == null || bodies == null || id == primaryId || id == outerId) {
            return false;
        }
        if (b.isScanBarycentreRow()) {
            return !isHierarchicalOuterStellarNullPair(id, bodies);
        }
        if (!isMapStellarBody(b) && !isStellarBody(b)) {
            return false;
        }
        String letter = stellarBranchLetter(b);
        if (letter == null || "A".equals(letter)) {
            return false;
        }
        int ip = b.getImmediateParentBodyId();
        if (ip == primaryId) {
            return true;
        }
        if (ip > 0) {
            BodyInfo par = bodies.get(Integer.valueOf(ip));
            if (par != null && par.isScanBarycentreRow() && !isHierarchicalOuterStellarNullPair(ip, bodies)) {
                return true;
            }
        }
        return id != outerId;
    }

    private static void shiftHierarchicalInnerCompanionBranch(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int outerId,
            int innerId,
            double dPlane0,
            double dPlane1,
            int a0,
            int a1) {
        if (positions == null || bodies == null) {
            return;
        }
        if (!Double.isFinite(dPlane0) || !Double.isFinite(dPlane1)) {
            return;
        }
        if (Math.abs(dPlane0) < 1.0 && Math.abs(dPlane1) < 1.0) {
            return;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (!isHierarchicalInnerPlacementMember(id, e.getValue(), primaryId, outerId, bodies)) {
                continue;
            }
            shiftSingleBodyOnMapPlane(positions, id, dPlane0, dPlane1, a0, a1);
        }
        for (Map.Entry<Integer, double[]> e : positions.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !isPlanetBinaryBarycentreMapKey(e.getKey().intValue())) {
                continue;
            }
            int nullId = journalNullIdFromPlanetBinaryBarycentreMapKey(e.getKey().intValue());
            if (isHierarchicalOuterStellarNullPair(nullId, bodies)) {
                continue;
            }
            shiftSingleBodyOnMapPlane(positions, e.getKey().intValue(), dPlane0, dPlane1, a0, a1);
            BodyInfo scanRow = bodies.get(Integer.valueOf(nullId));
            if (scanRow != null) {
                shiftSingleBodyOnMapPlane(positions, nullId, dPlane0, dPlane1, a0, a1);
            }
        }
    }

    private static void shiftSingleBodyOnMapPlane(Map<Integer, double[]> positions,
            int bodyId,
            double dPlane0,
            double dPlane1,
            int a0,
            int a1) {
        if (positions == null || bodyId == Integer.MIN_VALUE) {
            return;
        }
        double[] p = positions.get(Integer.valueOf(bodyId));
        if (p == null || p.length < 3) {
            return;
        }
        double[] shifted = Arrays.copyOf(p, Math.max(3, p.length));
        shifted[a0] = worldAxisMetres(p, a0) + dPlane0;
        shifted[a1] = worldAxisMetres(p, a1) + dPlane1;
        positions.put(Integer.valueOf(bodyId), shifted);
    }

    /**
     * Triple star (A vs B+C): keep A on the arrival branch and place the inner pair on a display trunk (~7.5k Ls),
     * not the four-star system-barycentre ring at map origin.
     */
    private static void placeHierarchicalTripleStarCluster(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int mapProjA0,
            int mapProjA1) {
        int nullId = hierarchicalTripleStellarNullId(bodies);
        if (nullId < 0) {
            return;
        }
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return;
        }
        double[] pA = positions.get(Integer.valueOf(primaryId));
        if (pA == null || pA.length < 3) {
            return;
        }
        double ax = worldAxisMetres(pA, a0);
        double ay = worldAxisMetres(pA, a1);
        double refBx = ax;
        double refBy = ay;
        double sumX = 0.0;
        double sumY = 0.0;
        int n = 0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            BodyInfo star = e.getValue();
            if (id == primaryId || !isStellarDirectNullMember(star, bodies)) {
                continue;
            }
            if (star.getImmediateParentBodyId() != nullId) {
                String letter = stellarBranchLetter(star);
                if (letter == null || "A".equals(letter)) {
                    continue;
                }
            }
            double[] p = positions.get(e.getKey());
            if (p == null || p.length <= Math.max(a0, a1)) {
                continue;
            }
            double x = worldAxisMetres(p, a0);
            double y = worldAxisMetres(p, a1);
            if (!Double.isFinite(x) || !Double.isFinite(y)) {
                continue;
            }
            sumX += x;
            sumY += y;
            n++;
        }
        if (n > 0) {
            refBx = sumX / n;
            refBy = sumY / n;
        }
        double sepM = HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS * LIGHT_SECOND_METRES;
        double dx = refBx - ax;
        double dy = refBy - ay;
        double journalSep = Math.hypot(dx, dy);
        double ux = journalSep > LIGHT_SECOND_METRES ? dx / journalSep : 1.0;
        double uy = journalSep > LIGHT_SECOND_METRES ? dy / journalSep : 0.0;
        double targetCx = ax + ux * sepM;
        double targetCy = ay + uy * sepM;
        double dPlane0 = targetCx - refBx;
        double dPlane1 = targetCy - refBy;
        if (Math.abs(dPlane0) >= 1.0 || Math.abs(dPlane1) >= 1.0) {
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                int id = e.getKey().intValue();
                if (!isHierarchicalTripleCompanionShiftBody(id, nullId, bodies)) {
                    continue;
                }
                double[] p = positions.get(e.getKey());
                if (p == null || p.length < 3) {
                    continue;
                }
                double[] shifted = Arrays.copyOf(p, Math.max(3, p.length));
                shifted[a0] = worldAxisMetres(p, a0) + dPlane0;
                shifted[a1] = worldAxisMetres(p, a1) + dPlane1;
                positions.put(e.getKey(), shifted);
            }
        }
        int bKey = planetBinaryBarycentreMapKey(nullId);
        double[] hub = positions.get(Integer.valueOf(bKey));
        if (hub == null || hub.length < Math.max(a0, a1) + 1) {
            hub = new double[Math.max(3, Math.max(a0, a1) + 1)];
        } else {
            hub = Arrays.copyOf(hub, Math.max(3, hub.length));
        }
        hub[a0] = targetCx;
        hub[a1] = targetCy;
        positions.put(Integer.valueOf(bKey), hub);
    }

    private static void shiftMapPlaneBranch(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int branchRootId,
            double dPlane0,
            double dPlane1,
            int a0,
            int a1) {
        if (positions == null || bodies == null) {
            return;
        }
        if (!Double.isFinite(dPlane0) || !Double.isFinite(dPlane1)) {
            return;
        }
        if (Math.abs(dPlane0) < 1.0 && Math.abs(dPlane1) < 1.0) {
            return;
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            boolean inBranch = branchRootId >= 0
                    ? isWideBinaryPrimaryBranchBody(id, branchRootId, bodies)
                    : !isWideBinaryPrimaryBranchBody(id, primaryId, bodies);
            if (!inBranch) {
                continue;
            }
            double[] p = positions.get(e.getKey());
            if (p == null || p.length < 3) {
                continue;
            }
            double[] shifted = Arrays.copyOf(p, Math.max(3, p.length));
            shifted[a0] = worldAxisMetres(p, a0) + dPlane0;
            shifted[a1] = worldAxisMetres(p, a1) + dPlane1;
            positions.put(e.getKey(), shifted);
        }
        if (branchRootId < 0) {
            shiftSyntheticBarycentrePositions(positions, dPlane0, dPlane1, a0, a1);
        }
    }

    /** {@link #planetBinaryBarycentreMapKey} rows live only in {@code positions}, not {@code bodies}. */
    private static void shiftSyntheticBarycentrePositions(Map<Integer, double[]> positions,
            double dPlane0,
            double dPlane1,
            int a0,
            int a1) {
        if (positions == null) {
            return;
        }
        for (Map.Entry<Integer, double[]> e : positions.entrySet()) {
            if (e.getKey() == null || e.getKey().intValue() >= 0) {
                continue;
            }
            double[] p = e.getValue();
            if (p == null || p.length < 3) {
                continue;
            }
            double[] shifted = Arrays.copyOf(p, Math.max(3, p.length));
            shifted[a0] = worldAxisMetres(p, a0) + dPlane0;
            shifted[a1] = worldAxisMetres(p, a1) + dPlane1;
            positions.put(e.getKey(), shifted);
        }
    }

    /**
     * Display trunk ring through two anchor points (primary A and companion hub) — matches
     * {@link #placeHierarchicalWideBinaryOnSystemBarycentre} after layout, not a fixed circle at map origin.
     */
    private static void appendMapPlaneTrunkRingBetweenAnchors(List<OrbitPolylineWorldXY> out,
            double ax,
            double ay,
            double bx,
            double by,
            int strokeBodyId,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg,
            int p0,
            int p1) {
        if (out == null || !Double.isFinite(ax) || !Double.isFinite(ay) || !Double.isFinite(bx)
                || !Double.isFinite(by)) {
            return;
        }
        double trunkLen = Math.hypot(bx - ax, by - ay);
        double halfSepM = trunkLen * 0.5;
        if (!Double.isFinite(halfSepM) || halfSepM < MIN_FALLBACK_ORBIT_RADIUS_METRES) {
            halfSepM = HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS * LIGHT_SECOND_METRES * 0.5;
        }
        double cx = (ax + bx) * 0.5;
        double cy = (ay + by) * 0.5;
        int n = legacyN;
        if (useScreenChord && Double.isFinite(scalePixelsPerMetre) && scalePixelsPerMetre > 0.0) {
            n = segmentCountForScreenChord(scalePixelsPerMetre, Math.PI * 2.0 * halfSepM, legacyN);
        }
        n = Math.max(12, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, n));
        double[] wx = new double[n];
        double[] wy = new double[n];
        double[] centerWorld = mapPlaneCentreToWorldMetres(cx, cy, p0, p1);
        fillMapPlaneCircleVertices(wx, wy, centerWorld, halfSepM, p0, p1, viewTiltDeg);
        int anchorA = ringVertexIndexAtMapPlaneAngle(Math.atan2(ay - cy, ax - cx), n);
        out.add(new OrbitPolylineWorldXY(strokeBodyId, wx, wy, false,
                new int[] { anchorA, (anchorA + n / 2) % n }));
    }

    /** Map-plane centre {@code (u,v)} on axes {@code p0}/{@code p1} as a 3D world position for view-tilted rings. */
    private static double[] mapPlaneCentreToWorldMetres(double u, double v, int p0, int p1) {
        int a0 = clampWorldAxisIndex(p0);
        int a1 = clampWorldAxisIndex(p1);
        double[] w = new double[3];
        w[a0] = u;
        w[a1] = v;
        return w;
    }

    /**
     * Four-star A vs BCD: trunk ring through star A and the companion-cluster centroid (same anchors as placement).
     */
    private static void appendHierarchicalSystemBarycentreRing(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg) {
        if (out == null || bodies == null || bodyWorldPositions == null || !isHierarchicalWideBinary(bodies)
                || isHierarchicalTripleStarMap(bodies)) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return;
        }
        double[] aPos = bodyWorldPositions.get(Integer.valueOf(primaryId));
        int needLen = Math.max(p0, p1) + 1;
        if (aPos == null || aPos.length < needLen) {
            return;
        }
        double ax = worldAxisMetres(aPos, p0);
        double ay = worldAxisMetres(aPos, p1);
        double bx;
        double by;
        double[] outermost = hierarchicalOutermostCompanionMapPlane(bodyWorldPositions, bodies, primaryId, p0, p1);
        if (!hierarchicalCompanionBranchStarsCohesive(bodies) && outermost != null) {
            bx = outermost[0];
            by = outermost[1];
        } else {
            double[] companion = hierarchicalCompanionClusterCentroidMapPlane(bodyWorldPositions, bodies, primaryId,
                    p0, p1);
            if (companion != null && Double.isFinite(companion[0]) && Double.isFinite(companion[1])) {
                bx = companion[0];
                by = companion[1];
            } else {
                bx = ax + HIERARCHICAL_WIDE_BINARY_LAYOUT_SEP_LS * LIGHT_SECOND_METRES;
                by = ay;
            }
        }
        appendMapPlaneTrunkRingBetweenAnchors(out, ax, ay, bx, by, BINARY_BARYCENTRE_ORBIT_RING_BODY_ID, legacyN,
                useScreenChord, scalePixelsPerMetre, viewTiltDeg, p0, p1);
    }

    /** Farthest non-A branch star on the map plane — outer trunk anchor when companions are not a tight pair. */
    private static double[] hierarchicalOutermostCompanionMapPlane(Map<Integer, double[]> bodyWorldPositions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int p0,
            int p1) {
        if (bodyWorldPositions == null || bodies == null || primaryId < 0) {
            return null;
        }
        double[] aPos = bodyWorldPositions.get(Integer.valueOf(primaryId));
        int needLen = Math.max(p0, p1) + 1;
        if (aPos == null || aPos.length < needLen) {
            return null;
        }
        double ax = worldAxisMetres(aPos, p0);
        double ay = worldAxisMetres(aPos, p1);
        double bestSep = -1.0;
        double[] best = null;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (!contributesToHierarchicalCompanionCentroid(id, e.getValue(), primaryId, bodies)) {
                continue;
            }
            double[] pos = bodyWorldPositions.get(Integer.valueOf(id));
            if (pos == null || pos.length < needLen) {
                continue;
            }
            double bx = worldAxisMetres(pos, p0);
            double by = worldAxisMetres(pos, p1);
            if (!Double.isFinite(bx) || !Double.isFinite(by)) {
                continue;
            }
            double sep = Math.hypot(bx - ax, by - ay);
            if (sep > bestSep) {
                bestSep = sep;
                best = new double[] { bx, by };
            }
        }
        return best;
    }

    /**
     * Four-star hierarchies with a tight primary–companion pair (e.g. EOL PROU LH-U D3-2700: B at ~225 Ls, C at ~11k
     * Ls): draw a second trunk ring between A and the nearest branch star when it is clearly inner vs the rest.
     */
    private static void appendHierarchicalInnerPrimaryCompanionRing(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg) {
        if (out == null || bodies == null || bodyWorldPositions == null || !isHierarchicalWideBinary(bodies)
                || isHierarchicalTripleStarMap(bodies)) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        if (primaryId < 0) {
            return;
        }
        double[] aPos = bodyWorldPositions.get(Integer.valueOf(primaryId));
        int needLen = Math.max(p0, p1) + 1;
        if (aPos == null || aPos.length < needLen) {
            return;
        }
        double ax = worldAxisMetres(aPos, p0);
        double ay = worldAxisMetres(aPos, p1);
        if (!Double.isFinite(ax) || !Double.isFinite(ay)) {
            return;
        }
        List<double[]> companions = new ArrayList<>();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (!isHierarchicalInnerCompanionCandidate(id, e.getValue(), primaryId, bodies)) {
                continue;
            }
            double[] pos = bodyWorldPositions.get(Integer.valueOf(id));
            if (pos == null || pos.length < needLen) {
                continue;
            }
            double bx = worldAxisMetres(pos, p0);
            double by = worldAxisMetres(pos, p1);
            if (!Double.isFinite(bx) || !Double.isFinite(by)) {
                continue;
            }
            double sepM = Math.hypot(bx - ax, by - ay);
            if (!Double.isFinite(sepM) || sepM < MIN_FALLBACK_ORBIT_RADIUS_METRES) {
                continue;
            }
            companions.add(new double[] { sepM, bx, by, id });
        }
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int nullId = e.getKey().intValue();
            if (isHierarchicalOuterStellarNullPair(nullId, bodies)) {
                continue;
            }
            int hubKey = planetBinaryBarycentreMapKey(nullId);
            double[] hubPos = bodyWorldPositions.get(Integer.valueOf(hubKey));
            if (hubPos == null || hubPos.length < needLen) {
                continue;
            }
            double bx = worldAxisMetres(hubPos, p0);
            double by = worldAxisMetres(hubPos, p1);
            if (!Double.isFinite(bx) || !Double.isFinite(by)) {
                continue;
            }
            double sepM = Math.hypot(bx - ax, by - ay);
            if (!Double.isFinite(sepM) || sepM < MIN_FALLBACK_ORBIT_RADIUS_METRES) {
                continue;
            }
            companions.add(new double[] { sepM, bx, by, hubKey });
        }
        double[] innerHub = hierarchicalInnerScanHubMapPlane(bodyWorldPositions, bodies, primaryId, p0, p1);
        if (innerHub == null) {
            innerHub = hierarchicalNestedInnerStellarHubMapPlane(bodyWorldPositions, bodies, primaryId, p0, p1);
        }
        if (companions.isEmpty() && innerHub == null) {
            return;
        }
        companions.sort((a, b) -> Double.compare(a[0], b[0]));
        double closestSepLs = companions.isEmpty() ? 0.0 : companions.get(0)[0] / LIGHT_SECOND_METRES;
        double secondSepLs = companions.size() >= 2 ? companions.get(1)[0] / LIGHT_SECOND_METRES
                : Double.POSITIVE_INFINITY;
        boolean tightInnerPair = companions.size() >= 2 && closestSepLs < secondSepLs * 0.4;
        boolean loneCloseCompanion = companions.size() == 1 && closestSepLs < 4_000.0;
        if (!tightInnerPair && !loneCloseCompanion && innerHub == null) {
            return;
        }
        double anchorX;
        double anchorY;
        if (innerHub != null) {
            anchorX = innerHub[0];
            anchorY = innerHub[1];
        } else {
            anchorX = companions.get(0)[1];
            anchorY = companions.get(0)[2];
        }
        if (closestSepLs > 5_000.0 && innerHub == null) {
            return;
        }
        appendMapPlaneTrunkRingBetweenAnchors(out, ax, ay, anchorX, anchorY,
                HIERARCHICAL_INNER_STELLAR_PAIR_POLYLINE_ID, legacyN, useScreenChord, scalePixelsPerMetre,
                viewTiltDeg, p0, p1);
    }

    /**
     * Inner-arrival wide binary (TV-A c15-43): A+B mutual ring at {@code Null:1}, outer trunk from that hub to C —
     * not a single ring through A, B, and C together.
     */
    public static void appendInnerArrivalWideBinaryOrbitPolylines(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg) {
        appendInnerArrivalWideBinaryOrbitRings(out, bodies, bodyWorldPositions, p0, p1, legacyN, useScreenChord,
                scalePixelsPerMetre, viewTiltDeg);
    }

    private static void appendInnerArrivalWideBinaryOrbitRings(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg) {
        if (out == null || bodies == null || bodyWorldPositions == null) {
            return;
        }
        int innerBary = innerArrivalStellarPairBarycentreBodyId(bodies);
        if (innerBary < 0) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        int outerId = hierarchicalOuterBranchStarIdByHelio(bodies, primaryId);
        int innerId = hierarchicalInnerBranchStarIdByHelio(bodies, primaryId, outerId);
        if (primaryId < 0 || outerId < 0) {
            return;
        }
        int needLen = Math.max(p0, p1) + 1;
        int hubKey = planetBinaryBarycentreMapKey(innerBary);
        double[] hubPos = bodyWorldPositions.get(Integer.valueOf(hubKey));
        double[] cPos = bodyWorldPositions.get(Integer.valueOf(outerId));
        if (hubPos == null || cPos == null || hubPos.length < needLen || cPos.length < needLen) {
            return;
        }
        double hx = worldAxisMetres(hubPos, p0);
        double hy = worldAxisMetres(hubPos, p1);
        double cx = worldAxisMetres(cPos, p0);
        double cy = worldAxisMetres(cPos, p1);
        appendMapPlaneTrunkRingBetweenAnchors(out, hx, hy, cx, cy, BINARY_BARYCENTRE_ORBIT_RING_BODY_ID,
                legacyN, useScreenChord, scalePixelsPerMetre, viewTiltDeg, p0, p1);
        double[] aPos = bodyWorldPositions.get(Integer.valueOf(primaryId));
        double[] bPos = innerId >= 0 ? bodyWorldPositions.get(Integer.valueOf(innerId)) : null;
        if (aPos != null && bPos != null && aPos.length >= needLen && bPos.length >= needLen) {
            appendMapPlaneTrunkRingBetweenAnchors(out,
                    worldAxisMetres(aPos, p0), worldAxisMetres(aPos, p1),
                    worldAxisMetres(bPos, p0), worldAxisMetres(bPos, p1),
                    HIERARCHICAL_INNER_STELLAR_PAIR_POLYLINE_ID, legacyN, useScreenChord, scalePixelsPerMetre,
                    viewTiltDeg, p0, p1);
        } else {
            double radM = Math.max(HIERARCHICAL_INNER_STELLAR_PAIR_MIN_LS * LIGHT_SECOND_METRES * 0.5,
                    MIN_FALLBACK_ORBIT_RADIUS_METRES);
            int n = legacyN;
            if (useScreenChord && Double.isFinite(scalePixelsPerMetre) && scalePixelsPerMetre > 0.0) {
                n = segmentCountForScreenChord(scalePixelsPerMetre, Math.PI * 2.0 * radM, legacyN);
            }
            n = Math.max(12, Math.min(ORBIT_POLYLINE_SEGMENTS_HARD_MAX, n));
            double[] wx = new double[n];
            double[] wy = new double[n];
            fillMapPlaneCircleVertices(wx, wy, hubPos, radM, p0, p1, viewTiltDeg);
            out.add(new OrbitPolylineWorldXY(HIERARCHICAL_INNER_STELLAR_PAIR_POLYLINE_ID, wx, wy));
        }
    }

    /** Max journal {@code |Δ distanceLs|} for same-star co-orbit major pair mutual rings (e.g. C 7 + C 8). */
    private static final double SAME_STAR_CO_ORBIT_MAJOR_MAX_JOURNAL_DELTA_LS = 2_500.0;

    private static boolean isSameStarCoOrbitMajorPairMember(int bodyId, Map<Integer, BodyInfo> bodies) {
        return sameStarCoOrbitMajorPartnerId(bodyId, bodies) >= 0;
    }

    private static int sameStarCoOrbitMajorPartnerId(int bodyId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || bodyId < 0) {
            return -1;
        }
        BodyInfo self = bodies.get(Integer.valueOf(bodyId));
        if (self == null || self.isScanBarycentreRow() || isMapStellarBody(self)
                || isMoonSatelliteBody(self, bodies)) {
            return -1;
        }
        int parentId = resolveOrbitParentBodyId(self, bodies, bodyId);
        if (parentId < 0 || isPlanetBinaryBarycentreMapKey(parentId)) {
            return -1;
        }
        BodyInfo parent = bodies.get(Integer.valueOf(parentId));
        if (parent == null || !isMapStellarBody(parent)) {
            return -1;
        }
        double dSelf = self.getDistanceLs();
        if (!Double.isFinite(dSelf)) {
            return -1;
        }
        int bestPartner = -1;
        double bestDelta = Double.POSITIVE_INFINITY;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int otherId = e.getKey().intValue();
            if (otherId == bodyId) {
                continue;
            }
            BodyInfo other = e.getValue();
            if (other.isScanBarycentreRow() || isMapStellarBody(other)
                    || isMoonSatelliteBody(other, bodies)) {
                continue;
            }
            if (resolveOrbitParentBodyId(other, bodies, otherId) != parentId) {
                continue;
            }
            double dOther = other.getDistanceLs();
            if (!Double.isFinite(dOther)) {
                continue;
            }
            double delta = Math.abs(dSelf - dOther);
            if (delta <= SAME_STAR_CO_ORBIT_MAJOR_MAX_JOURNAL_DELTA_LS && delta < bestDelta) {
                bestDelta = delta;
                bestPartner = otherId;
            }
        }
        return bestPartner;
    }

    /** Mutual guide ring for co-orbiting majors that share a star parent without a {@code Null:N} hub row. */
    private static void appendSameStarCloseMajorPairRings(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg) {
        if (out == null || bodies == null || bodyWorldPositions == null) {
            return;
        }
        int needLen = Math.max(p0, p1) + 1;
        HashSet<Long> drawnPairs = new HashSet<>();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int idA = e.getKey().intValue();
            int idB = sameStarCoOrbitMajorPartnerId(idA, bodies);
            if (idB < 0) {
                continue;
            }
            int lo = Math.min(idA, idB);
            int hi = Math.max(idA, idB);
            long pairKey = (((long) lo) << 32) | (hi & 0xffffffffL);
            if (!drawnPairs.add(Long.valueOf(pairKey))) {
                continue;
            }
            double[] posA = bodyWorldPositions.get(Integer.valueOf(idA));
            double[] posB = bodyWorldPositions.get(Integer.valueOf(idB));
            if (posA == null || posB == null || posA.length < needLen || posB.length < needLen) {
                continue;
            }
            appendMapPlaneTrunkRingBetweenAnchors(out,
                    worldAxisMetres(posA, p0), worldAxisMetres(posA, p1),
                    worldAxisMetres(posB, p0), worldAxisMetres(posB, p1),
                    PLANET_BINARY_MUTUAL_ORBIT_RING_ID_BASE - Math.min(idA, idB), legacyN,
                    useScreenChord, scalePixelsPerMetre, viewTiltDeg, p0, p1);
        }
    }

    /**
     * B+C at Null:3 under outer Null:2 — map-plane hub after {@link #alignPlanetBinaryGroupsOnMapPlane}, for true-scale
     * inner trunk rings when all companions share ~50k Ls heliocentric scale (journal helio filter skips them).
     */
    private static double[] hierarchicalNestedInnerStellarHubMapPlane(Map<Integer, double[]> bodyWorldPositions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int p0,
            int p1) {
        if (bodyWorldPositions == null || bodies == null || primaryId < 0
                || !hierarchicalCompanionStarsShareOuterTrunkHeliocentricScale(bodies, primaryId)) {
            return null;
        }
        int needLen = Math.max(p0, p1) + 1;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int nullId = e.getKey().intValue();
            if (!isNestedStellarInnerNullOfOuterPair(nullId, bodies)) {
                continue;
            }
            int hubKey = planetBinaryBarycentreMapKey(nullId);
            double[] hubPos = bodyWorldPositions.get(Integer.valueOf(hubKey));
            if (hubPos == null || hubPos.length < needLen) {
                continue;
            }
            double hx = worldAxisMetres(hubPos, p0);
            double hy = worldAxisMetres(hubPos, p1);
            if (Double.isFinite(hx) && Double.isFinite(hy)) {
                return new double[] { hx, hy };
            }
        }
        return null;
    }

    /**
     * Inner {@code ScanBaryCentre} hub for the A–B trunk when journal distance is clearly inside the outer companion
     * (map-plane flatten can place the hub farther than a branch star).
     */
    private static double[] hierarchicalInnerScanHubMapPlane(Map<Integer, double[]> bodyWorldPositions,
            Map<Integer, BodyInfo> bodies,
            int primaryId,
            int p0,
            int p1) {
        if (bodyWorldPositions == null || bodies == null || primaryId < 0) {
            return null;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        double outerHelioLs = 0.0;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue().isScanBarycentreRow()) {
                continue;
            }
            if (!contributesToHierarchicalCompanionCentroid(e.getKey().intValue(), e.getValue(), primaryId, bodies)) {
                continue;
            }
            double d = e.getValue().getDistanceLs();
            if (Double.isFinite(d)) {
                outerHelioLs = Math.max(outerHelioLs, Math.abs(d - dP));
            }
        }
        if (outerHelioLs < 500.0) {
            return null;
        }
        double bestJournalLs = Double.POSITIVE_INFINITY;
        double[] bestPlane = null;
        int needLen = Math.max(p0, p1) + 1;
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || !e.getValue().isScanBarycentreRow()) {
                continue;
            }
            int nullId = e.getKey().intValue();
            if (isHierarchicalOuterStellarNullPair(nullId, bodies)) {
                continue;
            }
            double d = e.getValue().getDistanceLs();
            if (!Double.isFinite(d)) {
                continue;
            }
            double helio = Math.abs(d - dP);
            if (helio >= outerHelioLs * 0.45 || helio > 5_000.0) {
                continue;
            }
            int hubKey = planetBinaryBarycentreMapKey(nullId);
            double[] hubPos = bodyWorldPositions.get(Integer.valueOf(hubKey));
            if (hubPos == null || hubPos.length < needLen) {
                hubPos = bodyWorldPositions.get(Integer.valueOf(nullId));
            }
            double bx = Double.NaN;
            double by = Double.NaN;
            double[] aPos = bodyWorldPositions.get(Integer.valueOf(primaryId));
            double[] outer = hierarchicalOutermostCompanionMapPlane(bodyWorldPositions, bodies, primaryId, p0, p1);
            if (aPos != null && aPos.length >= needLen && outer != null && outerHelioLs > helio) {
                double ax = worldAxisMetres(aPos, p0);
                double ay = worldAxisMetres(aPos, p1);
                double mapOuter = Math.hypot(outer[0] - ax, outer[1] - ay);
                if (mapOuter > MIN_FALLBACK_ORBIT_RADIUS_METRES) {
                    double mapInner = mapOuter * (helio / outerHelioLs);
                    bx = ax + (outer[0] - ax) * (mapInner / mapOuter);
                    by = ay + (outer[1] - ay) * (mapInner / mapOuter);
                }
            }
            if (hubPos != null && hubPos.length >= needLen) {
                double hx = worldAxisMetres(hubPos, p0);
                double hy = worldAxisMetres(hubPos, p1);
                if (Double.isFinite(hx) && Double.isFinite(hy) && aPos != null && aPos.length >= needLen) {
                    double mapHubLs = Math.hypot(hx - worldAxisMetres(aPos, p0), hy - worldAxisMetres(aPos, p1))
                            / LIGHT_SECOND_METRES;
                    if (!Double.isFinite(bx) || !Double.isFinite(by) || mapHubLs <= helio * 2.5) {
                        bx = hx;
                        by = hy;
                    }
                }
            }
            if (!Double.isFinite(bx) || !Double.isFinite(by)) {
                continue;
            }
            if (helio < bestJournalLs) {
                bestJournalLs = helio;
                bestPlane = new double[] { bx, by };
            }
        }
        return bestPlane;
    }

    /** Non-primary branch stars for the inner A–B ring, including companions parented directly to A. */
    private static boolean isHierarchicalInnerCompanionCandidate(int id, BodyInfo b, int primaryId,
            Map<Integer, BodyInfo> bodies) {
        if (b == null || bodies == null || id == primaryId || b.isScanBarycentreRow()) {
            return false;
        }
        if (contributesToHierarchicalCompanionCentroid(id, b, primaryId, bodies)) {
            return true;
        }
        if (!isMapStellarBody(b) && !isStellarBody(b)) {
            return false;
        }
        String letter = stellarBranchLetter(b);
        if (letter == null || "A".equals(letter)) {
            return false;
        }
        int ip = b.getImmediateParentBodyId();
        return ip == primaryId;
    }

    /**
     * Display mutual-orbit ring between primary A and the B+C hub — same stroke style as other orbits, not a straight
     * chord (replaces the empty system-barycentre ring at map origin).
     */
    private static void appendHierarchicalTripleStarTrunk(List<OrbitPolylineWorldXY> out,
            Map<Integer, BodyInfo> bodies,
            Map<Integer, double[]> bodyWorldPositions,
            int p0,
            int p1,
            int legacyN,
            boolean useScreenChord,
            double scalePixelsPerMetre,
            int viewTiltDeg) {
        if (out == null || bodies == null || bodyWorldPositions == null || !isHierarchicalTripleStarMap(bodies)) {
            return;
        }
        int nullId = hierarchicalTripleStellarNullId(bodies);
        if (nullId < 0) {
            return;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        int bKey = planetBinaryBarycentreMapKey(nullId);
        if (primaryId < 0) {
            return;
        }
        double[] aPos = bodyWorldPositions.get(Integer.valueOf(primaryId));
        double[] bPos = bodyWorldPositions.get(Integer.valueOf(bKey));
        int needLen = Math.max(p0, p1) + 1;
        if (aPos == null || aPos.length < needLen) {
            return;
        }
        double ax = worldAxisMetres(aPos, p0);
        double ay = worldAxisMetres(aPos, p1);
        double bx;
        double by;
        if (bPos != null && bPos.length >= needLen) {
            bx = worldAxisMetres(bPos, p0);
            by = worldAxisMetres(bPos, p1);
        } else {
            double[] centroid = planetBinaryMemberCentroidWorldXY(nullId, bodies, bodyWorldPositions, p0, p1);
            if (centroid == null) {
                return;
            }
            bx = centroid[0];
            by = centroid[1];
        }
        appendMapPlaneTrunkRingBetweenAnchors(out, ax, ay, bx, by, HIERARCHICAL_TRIPLE_STAR_TRUNK_POLYLINE_ID,
                legacyN, useScreenChord, scalePixelsPerMetre, viewTiltDeg, p0, p1);
    }

    /**
     * True when {@code bodyId} is the primary anchor star or a descendant on that branch (e.g. A and A 1…A 4 moons),
     * not the wide-binary companion cluster.
     */
    public static boolean isWideBinaryPrimaryBranchBody(int bodyId, Map<Integer, BodyInfo> bodies) {
        return remembered(bodies, new Question("isWideBinaryPrimaryBranchBody", null, bodyId),
                () -> Boolean.valueOf(computeIsWideBinaryPrimaryBranchBody(bodyId, bodies))).booleanValue();
    }

    private static boolean computeIsWideBinaryPrimaryBranchBody(int bodyId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || bodyId < 0) {
            return false;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        return isWideBinaryPrimaryBranchBody(bodyId, primaryId, bodies);
    }

    private static boolean isHierarchicalCompanionBranchStarMisParentedToPrimary(BodyInfo body, int primaryId,
            Map<Integer, BodyInfo> bodies) {
        if (body == null || bodies == null || primaryId < 0 || !isHierarchicalWideBinary(bodies)) {
            return false;
        }
        if (body.getImmediateParentBodyId() != primaryId) {
            return false;
        }
        String letter = stellarBranchLetter(body);
        if (letter == null || "A".equals(letter)) {
            String sn = firstNonBlank(body.getShortName(), body.getBodyName());
            if (sn == null) {
                return false;
            }
            sn = sn.trim();
            if (sn.length() != 1) {
                return false;
            }
            char c = Character.toUpperCase(sn.charAt(0));
            if (c < 'B' || c > 'Z') {
                return false;
            }
            letter = String.valueOf(c);
        }
        if ("A".equals(letter)) {
            return false;
        }
        if (!isStellarBody(body) && !isMapStellarBody(body)) {
            String sn = firstNonBlank(body.getShortName(), body.getBodyName());
            if (sn == null || sn.trim().length() != 1) {
                return false;
            }
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        double dP = primary != null ? primary.getDistanceLs() : 0.0;
        double d = body.getDistanceLs();
        return Double.isFinite(d) && Double.isFinite(dP) && Math.abs(d - dP) > 5_000.0;
    }

    /** True when {@code bodyId} is the primary star or orbits it (A-branch), not the wide-binary companion cluster. */
    private static boolean isWideBinaryPrimaryBranchBody(int bodyId, int primaryId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || primaryId < 0 || bodyId < 0) {
            return false;
        }
        BodyInfo start = bodies.get(Integer.valueOf(bodyId));
        if (start != null && innerArrivalStellarPairBarycentreBodyId(bodies) >= 0) {
            return isInnerArrivalInnerSubTreeBody(bodyId, start, bodies);
        }
        if (start != null && isHierarchicalCompanionBranchStarMisParentedToPrimary(start, primaryId, bodies)) {
            return false;
        }
        if (start != null && isHierarchicalWideBinary(bodies)) {
            String branch = resolvedDesignationBranchLetter(start, bodies);
            BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
            String primaryBranch = branchLetterOfStellarBody(primary, bodies);
            if (primaryBranch == null && primary != null) {
                primaryBranch = designationBranchLetter(primary);
            }
            if (branch != null && primaryBranch != null && branch.equalsIgnoreCase(primaryBranch)) {
                return true;
            }
            String innerPair = innerPairPrimaryBranchLetter(start, bodies);
            if (innerPair != null && primaryBranch != null && innerPair.equalsIgnoreCase(primaryBranch)) {
                return true;
            }
        }
        int cur = bodyId;
        Set<Integer> seen = new HashSet<>();
        for (int hop = 0; hop < 64; hop++) {
            if (cur == primaryId) {
                return true;
            }
            if (!seen.add(Integer.valueOf(cur))) {
                return false;
            }
            BodyInfo b = bodies.get(Integer.valueOf(cur));
            if (b == null) {
                if (isPlanetBinaryBarycentreMapKey(cur)) {
                    int nullId = journalNullIdFromPlanetBinaryBarycentreMapKey(cur);
                    if (isPlanetBinaryNullParentId(nullId, bodies)
                            && planetBinaryBarycentreHierarchyParentMapKey(cur, bodies) == primaryId) {
                        return true;
                    }
                    int hubParent = planetBinaryBarycentreHierarchyParentMapKey(cur, bodies);
                    if (hubParent >= 0) {
                        cur = hubParent;
                        continue;
                    }
                }
                return false;
            }
            int p = resolveOrbitParentBodyId(b, bodies, cur);
            if (p < 0) {
                return false;
            }
            cur = p;
        }
        return false;
    }

    /**
     * Records the wide-binary chord after {@link #flattenWideBinaryIntoMapPlane} so orbit playback can re-apply the
     * same A→B direction each tick instead of recomputing it from moving Kepler offsets.
     */
    public static WideBinaryFlattenFrame captureWideBinaryFlattenFrame(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies, int mapProjA0, int mapProjA1) {
        if (positions == null || bodies == null || bodies.isEmpty()) {
            return null;
        }
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return null;
        }
        int primaryId = primaryAnchorBodyMapKey(bodies);
        int companionId = wideBinaryCompanionAnchorStarId(bodies, positions, primaryId);
        if (companionId < 0) {
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                int id = e.getKey().intValue();
                if (id == primaryId || !isMapStellarBody(e.getValue())) {
                    continue;
                }
                if (!orbitsWideBinarySystemBarycentre(e.getValue(), bodies, id)) {
                    continue;
                }
                companionId = id;
                break;
            }
        }
        if (primaryId < 0 || companionId < 0) {
            return null;
        }
        BodyInfo primary = bodies.get(Integer.valueOf(primaryId));
        BodyInfo companion = bodies.get(Integer.valueOf(companionId));
        double[] pA = positions.get(Integer.valueOf(primaryId));
        double[] pB = positions.get(Integer.valueOf(companionId));
        if (primary == null || companion == null || pA == null || pB == null || pA.length < 3 || pB.length < 3) {
            return null;
        }
        double targetSepM = wideBinaryFlattenTargetSepMetres(primary, companion, bodies);
        if (!Double.isFinite(targetSepM) || targetSepM < WIDE_BINARY_MIN_JOURNAL_SEP_LS * LIGHT_SECOND_METRES) {
            return null;
        }
        double dPlane0 = worldAxisMetres(pB, a0) - worldAxisMetres(pA, a0);
        double dPlane1 = worldAxisMetres(pB, a1) - worldAxisMetres(pA, a1);
        double projSepM = Math.hypot(dPlane0, dPlane1);
        if (!Double.isFinite(projSepM) || projSepM < LIGHT_SECOND_METRES) {
            return null;
        }
        return new WideBinaryFlattenFrame(primaryId, companionId, dPlane0 / projSepM, dPlane1 / projSepM, targetSepM);
    }

    /**
     * Re-applies wide-binary flatten using a chord captured at {@link #setScene} time (orbit playback ticks).
     */
    public static void reapplyWideBinaryFlattenWithFrame(Map<Integer, double[]> positions,
            Map<Integer, BodyInfo> bodies, int mapProjA0, int mapProjA1, WideBinaryFlattenFrame frame) {
        if (positions == null || bodies == null || frame == null) {
            return;
        }
        int a0 = clampWorldAxisIndex(mapProjA0);
        int a1 = clampWorldAxisIndex(mapProjA1);
        if (a0 == a1) {
            return;
        }
        int dropped = 3 - a0 - a1;
        double[] pA = positions.get(Integer.valueOf(frame.primaryId));
        double[] pB = positions.get(Integer.valueOf(frame.companionId));
        if (pA == null || pB == null || pA.length < 3 || pB.length < 3) {
            return;
        }
        double[] pBnew = new double[] {
                worldAxisMetres(pA, 0),
                worldAxisMetres(pA, 1),
                worldAxisMetres(pA, 2)
        };
        pBnew[a0] = worldAxisMetres(pA, a0) + frame.chordUx * frame.journalSepM;
        pBnew[a1] = worldAxisMetres(pA, a1) + frame.chordUy * frame.journalSepM;
        pBnew[dropped] = worldAxisMetres(pA, dropped);
        double dx = pBnew[0] - pB[0];
        double dy = pBnew[1] - pB[1];
        double dz = pBnew[2] - pB[2];
        positions.put(Integer.valueOf(frame.companionId), pBnew);
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            int id = e.getKey().intValue();
            if (id == frame.primaryId || isWideBinaryPrimaryBranchBody(id, frame.primaryId, bodies)) {
                continue;
            }
            double[] p = positions.get(e.getKey());
            if (p == null || p.length < 3) {
                continue;
            }
            positions.put(e.getKey(), new double[] { p[0] + dx, p[1] + dy, p[2] + dz });
        }
        shiftSyntheticBarycentrePositionsXYZ(positions, dx, dy, dz);
        if (!isHierarchicalWideBinary(bodies)) {
            recenterBinaryBarycentreInMapPlane(positions, bodies, mapProjA0, mapProjA1);
        }
    }

    private static void shiftSyntheticBarycentrePositionsXYZ(Map<Integer, double[]> positions,
            double dx,
            double dy,
            double dz) {
        if (positions == null) {
            return;
        }
        for (Map.Entry<Integer, double[]> e : positions.entrySet()) {
            if (e.getKey() == null || e.getKey().intValue() >= 0) {
                continue;
            }
            double[] p = e.getValue();
            if (p == null || p.length < 3) {
                continue;
            }
            positions.put(e.getKey(), new double[] { p[0] + dx, p[1] + dy, p[2] + dz });
        }
    }

    private static boolean isDescendantOf(int ancestorId, int bodyId, Map<Integer, BodyInfo> bodies) {
        if (bodies == null || ancestorId < 0 || bodyId < 0) {
            return false;
        }
        int cur = bodyId;
        for (int hop = 0; hop < 64; hop++) {
            if (cur == ancestorId) {
                return true;
            }
            BodyInfo b = bodies.get(Integer.valueOf(cur));
            if (b == null) {
                return false;
            }
            int p = resolveOrbitParentBodyId(b, bodies, cur);
            if (p < 0) {
                return false;
            }
            cur = p;
        }
        return false;
    }
}
