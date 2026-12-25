package org.dce.ed.mining;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

class GoogleSheetsBackendSplitAndTimestampTest {

    @Test
    void locationsCompatibleForUpsert_blankIncoming_matchesAnyExisting() {
        assertTrue(GoogleSheetsBackend.locationsCompatibleForUpsert("", "", "Sol", "Mars"));
        assertTrue(GoogleSheetsBackend.locationsCompatibleForUpsert("", "", "-", "-"));
    }

    @Test
    void locationsCompatibleForUpsert_exactMatch() {
        assertTrue(GoogleSheetsBackend.locationsCompatibleForUpsert("Sol", "Mars", "Sol", "Mars"));
        assertTrue(GoogleSheetsBackend.locationsCompatibleForUpsert("Sol", "Mars", "Sol", "Phobos"));
    }

    @Test
    void findProspectorUpsertRowIndex_prefersRowWithLocationWhenIncomingBlank() {
        List<List<Object>> values = new java.util.ArrayList<>();
        values.add(Arrays.asList("Run", "A", "Time", "Mat", "0", "0", "0", "0", "c", "0", "Sys", "Body", "Cmdr"));
        values.add(Arrays.asList(8, "A", "t", "Tritium", 0, 0, 0, 0, "-", 0, "-", "-", "Villunus"));
        values.add(Arrays.asList(8, "A", "t", "Tritium", 0, 0, 0, 0, "-", 0, "Phraa", "Ring 1", "Villunus"));
        int idx = GoogleSheetsBackend.findProspectorUpsertRowIndex(values, 8, "A", "Tritium", "Villunus", "", "");
        assertEquals(2, idx);
    }

    @Test
    void buildFullBodyNameForProspectorRow_systemOnly_splitsToSystemColumnNotBody() {
        String enc = GoogleSheetsBackend.buildFullBodyNameForProspectorRow("Phraa Flyuae", "");
        String[] p = GoogleSheetsBackend.splitSystemAndBody(enc);
        assertEquals("Phraa Flyuae", p[0]);
        assertEquals("", p[1]);
    }

    @Test
    void splitSystemAndBody_doesNotStripSingleDigitSystemFromRingName() {
        // Regression: old logic used body.startsWith(system) and turned "1 B Ring" into "B".
        String[] p = GoogleSheetsBackend.splitSystemAndBody("1 > 1 B Ring");
        assertEquals("1", p[0]);
        assertEquals("1", p[1]);
    }

    @Test
    void splitSystemAndBody_stripsDuplicateLongSystemPrefixBeforeRing() {
        String[] p = GoogleSheetsBackend.splitSystemAndBody("Achenar > Achenar 3 A Ring");
        assertEquals("Achenar", p[0]);
        assertEquals("3", p[1]);
    }

    @Test
    void stripEliteAbRingSuffix_stripsInnerOrOuterBeltOnly() {
        assertEquals("6", GoogleSheetsBackend.stripEliteAbRingSuffix("6 B Ring"));
        assertEquals("6", GoogleSheetsBackend.stripEliteAbRingSuffix("6 A Ring"));
        assertEquals("3", GoogleSheetsBackend.stripEliteAbRingSuffix("3 a ring"));
        // Moons (lowercase letter, no " Ring") unchanged
        assertEquals("6 b", GoogleSheetsBackend.stripEliteAbRingSuffix("6 b"));
    }

    @Test
    void parseTimestampCell_sheetsSerial_returnsInstant() {
        Instant t = GoogleSheetsBackend.parseTimestampCell(45_000.25);
        assertNotNull(t);
        assertTrue(t.isAfter(Instant.parse("2020-01-01T00:00:00Z")));
    }

    @Test
    void parseTimestampCell_unixMillis() {
        Instant expected = Instant.ofEpochMilli(1_700_000_000_000L);
        assertEquals(expected, GoogleSheetsBackend.parseTimestampCell(1_700_000_000_000.0));
    }

    /**
     * When System column was left blank but Body holds "Sys > body", infer system and normalize duplicate body prefix.
     */
    @Test
    void parseSheetDataRows_infersSystemFromCombinedBodyColumn() throws Exception {
        var m = GoogleSheetsBackend.class.getDeclaredMethod(
                "parseSheetDataRows", List.class, String.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<ProspectorLogRow> rows = (List<ProspectorLogRow>) m.invoke(
                new GoogleSheetsBackend("https://docs.google.com/spreadsheets/d/x/edit"),
                Arrays.asList(
                        Arrays.asList(
                                "Run", "Asteroid", "Time", "Mat", "0", "0", "0", "0", "c", "0",
                                "System", "Body", "Cmdr", "Start", "End"),
                        Arrays.asList(
                                1,
                                "A",
                                "2026-04-01 10:00:00",
                                "Painite",
                                10.0,
                                0.0,
                                1.0,
                                1.0,
                                "-",
                                0,
                                "",
                                "UkeBard > UkeBard 2 A Ring",
                                "UkeBard",
                                "",
                                "")),
                "CMDR UkeBard");
        assertEquals(1, rows.size());
        assertEquals("UkeBard > 2", rows.get(0).getFullBodyName());
    }

    private static double serialFor(java.time.LocalDateTime t) {
        long days = java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.of(1899, 12, 30), t.toLocalDate());
        return days + t.toLocalTime().toSecondOfDay() / 86_400d;
    }

    @Test
    void writeFormat_isIsoOrder_andParsesBack() {
        java.time.LocalDateTime t = java.time.LocalDateTime.of(2026, 3, 4, 15, 19, 4);
        String cell = t.format(GoogleSheetsBackend.SHEET_DATE_TIME_WRITE_FORMAT);
        assertEquals("2026-03-04 15:19:04", cell);
        assertEquals(t.atZone(java.time.ZoneId.systemDefault()).toInstant(), GoogleSheetsBackend.parseTimestampCell(cell));
    }

    @Test
    void parseTimestampCell_serial_isLocalWallClock() {
        java.time.LocalDateTime t = java.time.LocalDateTime.of(2026, 3, 14, 9, 30, 0);
        assertEquals(t.atZone(java.time.ZoneId.systemDefault()).toInstant(),
                GoogleSheetsBackend.parseTimestampCell(serialFor(t)));
    }

    @Test
    void serialDateCellsToWritableText_convertsDateColumnsOnly() {
        java.time.LocalDateTime t = java.time.LocalDateTime.of(2026, 3, 14, 9, 30, 15);
        double serial = serialFor(t);
        List<List<Object>> values = new java.util.ArrayList<>();
        values.add(new java.util.ArrayList<>(List.of("header")));
        List<Object> row = new java.util.ArrayList<>();
        for (int i = 0; i < 17; i++) {
            row.add("");
        }
        row.set(0, new java.math.BigDecimal("7"));       // run stays a number
        row.set(2, new java.math.BigDecimal(serial));    // timestamp
        row.set(4, new java.math.BigDecimal("33.333"));  // percent stays unrounded
        row.set(15, serial);                             // run start
        row.set(16, "=NOW()");                           // a formula is left alone
        values.add(row);

        GoogleSheetsBackend.serialDateCellsToWritableText(values);

        assertEquals(new java.math.BigDecimal("7"), row.get(0));
        assertEquals("2026-03-14 09:30:15", row.get(2));
        assertEquals(new java.math.BigDecimal("33.333"), row.get(4));
        assertEquals("2026-03-14 09:30:15", row.get(15));
        assertEquals("=NOW()", row.get(16));
    }

    @Test
    void normUpsertIdentityPart_treatsDashAsBlank() {
        assertEquals("", GoogleSheetsBackend.normUpsertIdentityPart("-"));
        assertEquals("", GoogleSheetsBackend.normUpsertIdentityPart("  "));
        assertEquals("a", GoogleSheetsBackend.normUpsertIdentityPart(" A "));
    }

    @Test
    void renumber_skipsBlankSpacerRows() {
        List<List<Object>> values = new java.util.ArrayList<>();
        values.add(new java.util.ArrayList<>(Arrays.asList("Run", "Asteroid", "Timestamp", "Material", "Percent",
                "Before", "After", "Actual", "Core", "Duds", "System", "Body", "Commander", "Ship", "Comments",
                "Start time", "End time")));
        values.add(new java.util.ArrayList<>(Arrays.asList(5, "A", "2026-03-01 10:00:00", "Platinum", 10, 0, 1, 1,
                "-", 0, "Sol", "1", "Cmdr", "-", "", "", "")));
        values.add(new java.util.ArrayList<>(Arrays.asList("", "", "")));   // spacer row
        values.add(new java.util.ArrayList<>(Arrays.asList(9, "A", "2026-03-02 10:00:00", "Painite", 10, 0, 1, 1,
                "-", 0, "Sol", "1", "Cmdr", "-", "", "", "")));

        List<List<Object>> out = new GoogleSheetsBackend("").renumberSheetValuesInMemory(values);

        assertEquals(3, out.size(), "header + two data rows; the spacer gets no run number");
        assertEquals(1, out.get(1).get(0));
        assertEquals(2, out.get(2).get(0));
        assertTrue(GoogleSheetsBackend.isAllBlankRow(Arrays.asList("", " ", null)));
    }
}
