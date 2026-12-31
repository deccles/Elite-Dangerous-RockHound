package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.dce.ed.SystemTabPanel.Row;
import org.dce.ed.exobiology.ExobiologyData.BioCandidate;
import org.dce.ed.exobiology.ExobiologyData.SpeciesConstraint;
import org.dce.ed.state.BodyInfo;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link BioTableBuilder}: FSS-only (predictions), DSS-only (observed genus),
 * DSS reveals genus we didn't predict (genus added to list), and filter behavior.
 */
class BioTableBuilderTest {

    private static final int BODY_ID = 7;

    @Test
    void dssRevealsGenusWeDidNotPredict_genusAppearsInList() {
        // FSS gave predictions for Bacterium only; then DSS reveals Tardigrade (not predicted).
        // The genus "Tardigrade" should appear in the built rows.
        BodyInfo body = new BodyInfo();
        body.setBodyId(BODY_ID);
        body.setHasBio(true);
        body.setObservedGenusPrefixes(new HashSet<>(Set.of("tardigrade")));
        body.setPredictions(new ArrayList<>(List.of(
                makeCandidate("Bacterium Acies"))));

        List<Row> rows = BioTableBuilder.buildRows(Collections.singletonList(body), false);

        List<String> bioLabels = bioRowLabels(rows);
        assertTrue(bioLabels.stream().anyMatch("Tardigrade"::equals),
                "DSS-only genus Tardigrade should appear in list; got: " + bioLabels);
    }

    @Test
    void predictionsOnly_noDss_noSampling_showsPredictedGenera() {
        BodyInfo body = new BodyInfo();
        body.setBodyId(BODY_ID);
        body.setHasBio(true);
        body.setObservedGenusPrefixes(null);
        body.setObservedBioDisplayNames(null);
        body.setPredictions(new ArrayList<>(List.of(
                makeCandidate("Bacterium Acies"),
                makeCandidate("Tardigrade Fragilis"))));

        List<Row> rows = BioTableBuilder.buildRows(Collections.singletonList(body), false);

        List<String> bioLabels = bioRowLabels(rows);
        assertTrue(bioLabels.stream().anyMatch(s -> s.contains("Bacterium")));
        assertTrue(bioLabels.stream().anyMatch(s -> s.contains("Tardigrade")));
    }

    @Test
    void dssOnly_observedGenusNoPredictions_showsGenusHeader() {
        BodyInfo body = new BodyInfo();
        body.setBodyId(BODY_ID);
        body.setHasBio(true);
        body.setObservedGenusPrefixes(new HashSet<>(Set.of("bacterium")));
        body.setObservedBioDisplayNames(null);
        body.setPredictions(null);

        List<Row> rows = BioTableBuilder.buildRows(Collections.singletonList(body), false);

        List<String> bioLabels = bioRowLabels(rows);
        assertTrue(bioLabels.stream().anyMatch(s -> "Bacterium".equals(s) || s.startsWith("Bacterium")),
                "Observed genus (DSS) should appear; got: " + bioLabels);
    }

    @Test
    void dssAndPredictions_bodyHasFilteredPredictionsOnlyObservedGenusShown() {
        // Simulates state after SystemEventProcessor has filtered predictions by observed genus:
        // only Bacterium remains on body; table should show only Bacterium.
        BodyInfo body = new BodyInfo();
        body.setBodyId(BODY_ID);
        body.setHasBio(true);
        body.setObservedGenusPrefixes(new HashSet<>(Set.of("bacterium")));
        body.setPredictions(new ArrayList<>(List.of(makeCandidate("Bacterium Acies"))));

        List<Row> rows = BioTableBuilder.buildRows(Collections.singletonList(body), false);

        List<String> bioLabels = bioRowLabels(rows);
        assertTrue(bioLabels.stream().anyMatch(s -> s.contains("Bacterium")),
                "Bacterium should appear; got: " + bioLabels);
        assertFalse(bioLabels.stream().anyMatch(s -> s.contains("Tardigrade")),
                "Only filtered genus should appear; got: " + bioLabels);
    }

    @Test
    void observedSpeciesNotPredicted_appearsInList() {
        BodyInfo body = new BodyInfo();
        body.setBodyId(BODY_ID);
        body.setHasBio(true);
        body.setObservedGenusPrefixes(new HashSet<>(Set.of("bacterium")));
        body.setObservedBioDisplayNames(new HashSet<>(Set.of("Bacterium Acies")));
        body.setPredictions(new ArrayList<>(List.of(makeCandidate("Bacterium Acies"))));

        List<Row> rows = BioTableBuilder.buildRows(Collections.singletonList(body), false);

        List<String> bioLabels = bioRowLabels(rows);
        assertTrue(bioLabels.stream().anyMatch(s -> s.contains("Acies")),
                "Confirmed species should appear; got: " + bioLabels);
    }

    @Test
    void collapsedPredictionsOnly_genusRowUsesSignalsSuffix() {
        BodyInfo body = new BodyInfo();
        body.setBodyId(BODY_ID);
        body.setHasBio(true);
        body.setObservedGenusPrefixes(null);
        body.setObservedBioDisplayNames(null);
        body.setPredictions(new ArrayList<>(List.of(
                makeCandidate("Bacterium Acies"),
                makeCandidate("Bacterium Albus"),
                makeCandidate("Tardigrade Fragilis"))));

        List<Row> rows = BioTableBuilder.buildRows(Collections.singletonList(body), true);

        List<String> bioLabels = bioRowLabels(rows);
        assertTrue(bioLabels.stream().anyMatch("Bacterium (2 signals)"::equals),
                "Expected Bacterium (2 signals); got: " + bioLabels);
        assertTrue(bioLabels.stream().anyMatch("Tardigrade (1 signal)"::equals),
                "Expected Tardigrade (1 signal); got: " + bioLabels);
    }

    @Test
    void collapsedPredictionsOnly_partiallyClaimed_valueShowsCreditsRemainingThenClaimed() {
        BodyInfo body = new BodyInfo();
        body.setBodyId(BODY_ID);
        body.setHasBio(true);
        body.setObservedGenusPrefixes(null);
        body.setObservedBioDisplayNames(null);
        body.setPredictions(new ArrayList<>(List.of(
                makeCandidate("Bacterium Acies"),
                makeCandidate("Bacterium Albus"))));
        body.setBioSampleCounts(Collections.singletonMap("Bacterium Acies", 3));

        List<Row> rows = BioTableBuilder.buildRows(Collections.singletonList(body), true);

        List<String> bioLabels = bioRowLabels(rows);
        assertTrue(bioLabels.stream().anyMatch("Bacterium (2 signals)"::equals),
                "Expected genus + signal count; got: " + bioLabels);
        assertTrue(bioRowValues(rows).stream().anyMatch(v -> v.contains("scanned") && v.contains("M")),
                "Expected $ remaining then (Xm scanned) in value column; got: " + bioRowValues(rows));
    }

    @Test
    void bodyBioColumnText_fssOnly_usesSignalsWord() {
        BodyInfo body = new BodyInfo();
        body.setHasBio(true);
        body.setNumberOfBioSignals(4);
        body.setPredictions(null);
        body.setObservedBioDisplayNames(null);

        assertEquals("(4 signals)", BioTableBuilder.formatBodyBioColumnText(body));

        body.setNumberOfBioSignals(1);
        assertEquals("(1 signal)", BioTableBuilder.formatBodyBioColumnText(body));
    }

    @Test
    void bodyBioColumnText_singleSignalSameValueCandidates_doesNotSumAllPossibilities() {
        BodyInfo body = new BodyInfo();
        body.setHasBio(true);
        body.setNumberOfBioSignals(1);
        markUnmappedForFirstBonus(body);
        body.setPredictions(new ArrayList<>(List.of(
                makeCandidate("Stratum Prasinum", 1_600_000L),
                makeCandidate("Stratum Roseum", 1_600_000L),
                makeCandidate("Stratum Violaceum", 1_600_000L),
                makeCandidate("Stratum Viride", 1_600_000L))));

        assertEquals("8M (1 signal)", BioTableBuilder.formatBodyBioColumnText(body));
        assertEquals("8M", BioTableBuilder.computeBioHeaderSummary(body));

        String html = BioTableBuilder.formatBodyBioColumnHtml(body, 10_000_000L);
        assertTrue(html.contains("(1 signal)"), "HTML should keep the full signal text: " + html);
    }

    @Test
    void bodyBioColumnText_partialClaim_showsRemainingRangeThenClaimedCredits() {
        BodyInfo body = new BodyInfo();
        body.setHasBio(true);
        body.setNumberOfBioSignals(4);
        markUnmappedForFirstBonus(body);
        body.setPredictions(new ArrayList<>(List.of(
                makeCandidate("Bacterium Acies"),
                makeCandidate("Bacterium Albus"))));
        body.setBioSampleCounts(Collections.singletonMap("Bacterium Acies", 3));

        assertEquals("5M (5M scanned)", BioTableBuilder.formatBodyBioColumnText(body));
    }

    @Test
    void bodyBioColumnText_allClaimed_showsClaimedCreditsOnly() {
        BodyInfo body = new BodyInfo();
        body.setHasBio(true);
        body.setNumberOfBioSignals(4);
        markUnmappedForFirstBonus(body);
        body.setPredictions(new ArrayList<>(List.of(
                makeCandidate("Bacterium Acies"),
                makeCandidate("Bacterium Albus"))));
        body.setBioSampleCounts(new java.util.HashMap<>(java.util.Map.of(
                "Bacterium Acies", 3,
                "Bacterium Albus", 3)));

        assertEquals("(10M scanned)", BioTableBuilder.formatBodyBioColumnText(body));
    }

    @Test
    void collapsedPredictionsOnly_allClaimed_valueShowsClaimedCredits() {
        BodyInfo body = new BodyInfo();
        body.setBodyId(BODY_ID);
        body.setHasBio(true);
        markUnmappedForFirstBonus(body);
        body.setObservedGenusPrefixes(null);
        body.setObservedBioDisplayNames(null);
        body.setPredictions(new ArrayList<>(List.of(
                makeCandidate("Bacterium Acies"),
                makeCandidate("Bacterium Albus"))));
        body.setBioSampleCounts(new java.util.HashMap<>(java.util.Map.of(
                "Bacterium Acies", 3,
                "Bacterium Albus", 3)));

        List<Row> rows = BioTableBuilder.buildRows(Collections.singletonList(body), true);

        List<String> bioLabels = bioRowLabels(rows);
        assertTrue(bioLabels.stream().anyMatch("Bacterium (2 signals)"::equals),
                "Expected genus row label; got: " + bioLabels);
        assertTrue(bioRowValues(rows).stream().anyMatch(v -> v.contains("(10M scanned)")),
                "Expected scanned total in value column; got: " + bioRowValues(rows));
    }

    private static List<String> bioRowLabels(List<Row> rows) {
        if (rows == null) {
            return List.of();
        }
        return rows.stream()
                .filter(r -> r.detail && !r.isRingDetail() && r.bioText != null)
                .map(r -> r.bioText)
                .collect(Collectors.toList());
    }

    private static List<String> bioRowValues(List<Row> rows) {
        if (rows == null) {
            return List.of();
        }
        return rows.stream()
                .filter(r -> r.detail && !r.isRingDetail() && r.bioValue != null && !r.bioValue.isEmpty())
                .map(r -> r.bioValue)
                .collect(Collectors.toList());
    }

    /**
     * Two predicted species in the same genus must contribute one slot for payout range (not both species
     * credits when FSS picks k of N).
     */
    @Test
    void bodyBioColumnText_mutuallyExclusiveGenus_reducesMaxComparedToPerSpeciesList() {
        BodyInfo body = new BodyInfo();
        body.setHasBio(true);
        body.setNumberOfBioSignals(2);
        body.setObservedGenusPrefixes(new HashSet<>(Set.of("cactoida", "bacterium")));
        body.setPredictions(new ArrayList<>(List.of(
                makeCandidate("Cactoida Lapis", 200_000_000L),
                makeCandidate("Cactoida Peperatis", 100_000_000L),
                makeCandidate("Bacterium Acies", 50_000_000L))));

        String text = BioTableBuilder.formatBodyBioColumnText(body);
        assertNotNull(text);
        assertFalse(text.contains(" species)"), "should not show species count; use FSS signals when known");
        assertTrue(text.contains("(2 signals)"), "expected FSS signals suffix: " + text);
        assertFalse(text.contains("300M"), "max must not sum 200M + 100M from Cactoida as two species");
        assertTrue(text.contains("250M") || text.contains("250\u2013") || text.contains("250–"),
                "expected max total ~ 200M + 50M (one Cactoida slot); got: " + text);
    }

    private static BioCandidate makeCandidate(String displayName) {
        return makeCandidate(displayName, 1_000_000L);
    }

    /**
     * Journal reports the planet unmapped — unlocks first-discovery bonus estimates
     * (see {@link org.dce.ed.util.FirstBonusHelper}).
     */
    private static void markUnmappedForFirstBonus(BodyInfo body) {
        body.setWasMapped(Boolean.FALSE);
    }

    private static BodyInfo sortBody(int id, double arrivalLs) {
        BodyInfo b = new BodyInfo();
        b.setBodyId(id);
        b.setBodyName("Test " + id);
        b.setBodyShortName("Test " + id);
        b.setDistanceLs(arrivalLs);
        return b;
    }

    private static BodyInfo sortBioBody(int id, double arrivalLs, long payout) {
        BodyInfo b = sortBody(id, arrivalLs);
        b.setHasBio(true);
        b.setPredictions(new ArrayList<>(List.of(makeCandidate("Bacterium Acies", payout))));
        return b;
    }

    /** 1, 2 are worthless; 3 is richest but far; 4 is a near high-value world; 5 has bio below the threshold. */
    private static java.util.Map<Integer, BodyInfo> moneySortBodies() {
        java.util.Map<Integer, BodyInfo> bodies = new java.util.LinkedHashMap<>();
        bodies.put(Integer.valueOf(1), sortBody(1, 500.0));
        bodies.put(Integer.valueOf(2), sortBody(2, 10.0));
        bodies.put(Integer.valueOf(3), sortBioBody(3, 1000.0, 80_000_000L));
        BodyInfo world = sortBody(4, 300.0);
        world.setHighValue(true);
        bodies.put(Integer.valueOf(4), world);
        bodies.put(Integer.valueOf(5), sortBioBody(5, 50.0, 1_000_000L));
        return bodies;
    }

    @Test
    void moneySort_putsWorthMoneyFirst_eachGroupClosestFirst() {
        List<String> order = bodyRowShortNames(BioTableBuilder.buildRows(moneySortBodies(), false, null, false, null,
                false, Long.valueOf(10_000_000L), null, null));
        assertEquals(List.of("Test 4", "Test 3", "Test 2", "Test 5", "Test 1"), order);
    }

    @Test
    void moneySort_usesDistanceFromShipWhenKnown() {
        java.util.Map<Integer, Double> ship = java.util.Map.of(1, 5.0, 2, 900.0, 3, 20.0, 4, 700.0, 5, 40.0);
        List<String> order = bodyRowShortNames(BioTableBuilder.buildRows(moneySortBodies(), false, null, true, ship,
                false, Long.valueOf(10_000_000L), null, null));
        assertEquals(List.of("Test 3", "Test 4", "Test 1", "Test 5", "Test 2"), order);
    }

    @Test
    void moneySort_putsTheBodyYouAreAtFirstEvenWhenItIsNotWorthMoney() {
        java.util.Map<Integer, Double> ship = java.util.Map.of(1, 5.0, 2, 900.0, 3, 20.0, 4, 700.0, 5, 0.0);
        List<String> order = bodyRowShortNames(BioTableBuilder.buildRows(moneySortBodies(), false, null, true, ship,
                false, Long.valueOf(10_000_000L), Integer.valueOf(5), null));
        assertEquals(List.of("Test 5", "Test 3", "Test 4", "Test 1", "Test 2"), order);
    }

    @Test
    void worthMoney_endsOnceEverySpeciesIsSampled() {
        BodyInfo b = sortBioBody(3, 1000.0, 80_000_000L);
        assertTrue(BioTableBuilder.isWorthMoney(b, 10_000_000L));
        b.addObservedBioDisplayName("Bacterium Acies");
        b.setBioSampleCounts(java.util.Map.of("Bacterium Acies", 3));
        assertFalse(BioTableBuilder.isWorthMoney(b, 10_000_000L));
    }

    @Test
    void sortByShipDistance_roundsToDisplayedLs_stableOrderForSubLsJitter() {
        BodyInfo near = new BodyInfo();
        near.setBodyId(10);
        near.setBodyName("Test Near");
        BodyInfo far = new BodyInfo();
        far.setBodyId(20);
        far.setBodyName("Test Far");
        java.util.Map<Integer, BodyInfo> bodies = new java.util.LinkedHashMap<>();
        bodies.put(Integer.valueOf(10), near);
        bodies.put(Integer.valueOf(20), far);
        java.util.Map<Integer, Double> ship = new java.util.HashMap<>();
        ship.put(Integer.valueOf(10), Double.valueOf(24047.4));
        ship.put(Integer.valueOf(20), Double.valueOf(24047.6));
        List<String> order1 = bodyRowShortNames(BioTableBuilder.buildRows(bodies, false, null, true, ship, false, null));
        ship.put(Integer.valueOf(10), Double.valueOf(24046.4));
        ship.put(Integer.valueOf(20), Double.valueOf(24047.6));
        List<String> order2 = bodyRowShortNames(BioTableBuilder.buildRows(bodies, false, null, true, ship, false, null));
        assertEquals(order1, order2, "sub-ls changes within same displayed Ls must not reshuffle");
    }

    private static List<String> bodyRowShortNames(List<Row> rows) {
        if (rows == null) {
            return List.of();
        }
        return rows.stream()
                .filter(r -> !r.detail && r.body != null && r.body.getShortName() != null)
                .map(r -> r.body.getShortName())
                .collect(Collectors.toList());
    }

    private static BioCandidate makeCandidate(String displayName, long basePayoutCr) {
        String[] parts = displayName.split(" ", 2);
        String genus = parts.length > 0 ? parts[0] : "";
        String species = parts.length > 1 ? parts[1] : "";
        SpeciesConstraint sc = new SpeciesConstraint(genus, species, basePayoutCr, Collections.emptyList());
        return new BioCandidate(sc, 0.5, null);
    }
}