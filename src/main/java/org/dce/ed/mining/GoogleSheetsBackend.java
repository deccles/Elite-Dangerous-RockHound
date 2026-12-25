package org.dce.ed.mining;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Objects;

import org.dce.ed.OverlayFrame;
import org.dce.ed.OverlayPreferences;
import org.dce.ed.ui.EdoOptionDialog;

import java.awt.Component;
import javax.swing.JOptionPane;
import javax.swing.SwingWorker;

import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.model.BatchGetValuesResponse;
import com.google.api.services.sheets.v4.model.BatchUpdateSpreadsheetRequest;
import com.google.api.services.sheets.v4.model.Request;
import com.google.api.services.sheets.v4.model.AddSheetRequest;
import com.google.api.services.sheets.v4.model.Sheet;
import com.google.api.services.sheets.v4.model.SheetProperties;
import com.google.api.services.sheets.v4.model.Spreadsheet;
import com.google.api.services.sheets.v4.model.ValueRange;

/**
 * Prospector log backend that writes to and reads from a Google Sheet.
 * <p>
 * Layout is the 17-column model (Run … Comments, Start time, End time). Invariants for <strong>run start on upsert</strong> and
 * <strong>which row receives run end on dock</strong> are centralized in {@link ProspectorMiningLogPolicy} with
 * unit tests — keep those rules out of ad-hoc conditionals here.
 * <p>
 * Google Sheets often omits <strong>trailing empty cells</strong> from API reads; rows are padded to 17 cells.
 * Worksheets whose header row skipped the Ship column (Commander / Start / End at M–O) are upgraded in place to
 * the canonical header and row shape via {@link #upgradeProspectorSheetIfCommanderStartEndLayoutWithoutShip}.
 * </p>
 * <p>
 * Run <em>number</em> selection for new rows is {@link MiningRunNumberResolver} (also tested).
 * </p>
 * Uses OAuth 2.0; requires client ID/secret and refresh token (see GoogleSheetsAuth and setup instructions).
 */
public final class GoogleSheetsBackend implements ProspectorLogBackend {

    private static final Pattern SPREADSHEET_ID_PATTERN = Pattern.compile("/d/([a-zA-Z0-9_-]+)");
    /**
     * Elite ring belt suffix: inner {@code A Ring}, outer {@code B Ring} (single-ring bodies often use A only).
     * Stripped from the body token after split so mining tables show the parent body index (e.g. {@code 6 B Ring} → {@code 6}).
     */
    private static final Pattern ELITE_AB_RING_SUFFIX = Pattern.compile("\\s+[AB]\\s+Ring$", Pattern.CASE_INSENSITIVE);
    private static final String VALUE_INPUT_OPTION_USER_ENTERED = "USER_ENTERED";
    /**
     * Date-times we write. ISO order is parsed as a date by USER_ENTERED in every spreadsheet locale; M/d/yyyy was
     * read day-first (or stored as text) in day-first locales such as en-GB.
     */
    static final DateTimeFormatter SHEET_DATE_TIME_WRITE_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
    /**
     * Reads that feed a rewrite of A:Q: formulas come back as formulas (not their results), numbers unrounded, and
     * date cells as serial numbers so their meaning does not depend on the spreadsheet locale.
     */
    private static final String VALUE_RENDER_FOR_REWRITE = "FORMULA";
    /** Reads for display / run resolution: raw values, dates as serial numbers (locale independent). */
    private static final String VALUE_RENDER_FOR_LOAD = "UNFORMATTED_VALUE";
    private static final String DATE_TIME_RENDER_SERIAL = "SERIAL_NUMBER";
    private static final DateTimeFormatter[] TIMESTAMP_PARSERS = {
        // Common US-style 24h date-times with and without seconds
        DateTimeFormatter.ofPattern("M/d/yyyy H:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("M/d/yyyy H:mm", Locale.US),
        DateTimeFormatter.ofPattern("MM/dd/yyyy HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("MM/dd/yyyy HH:mm", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US),

        // Day-first variants (some locales / manual edits)
        DateTimeFormatter.ofPattern("d/M/yyyy H:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("d/M/yyyy H:mm", Locale.US),

        // 12h clock with AM/PM (if sheet is formatted that way)
        DateTimeFormatter.ofPattern("M/d/yyyy h:mm:ss a", Locale.US),
        DateTimeFormatter.ofPattern("M/d/yyyy h:mm a", Locale.US),
        DateTimeFormatter.ofPattern("d/M/yyyy h:mm:ss a", Locale.US),
        DateTimeFormatter.ofPattern("d/M/yyyy h:mm a", Locale.US),
    };

    /** Prospector sheet columns (A:Q). Keep all index usage centralized here. */
    private static final class Col {
        static final int RUN = 0;
        static final int ASTEROID = 1;
        static final int TIMESTAMP = 2;
        static final int MATERIAL = 3;
        static final int PERCENT = 4;
        static final int BEFORE = 5;
        static final int AFTER = 6;
        static final int ACTUAL = 7;
        static final int CORE = 8;
        static final int DUDS = 9;
        static final int SYSTEM = 10;
        static final int BODY = 11;
        static final int COMMANDER = 12;
        static final int SHIP = 13;
        static final int COMMENTS = 14;
        static final int START = 15;
        static final int END = 16;
        static final int WIDTH_WITH_SHIP = 16; // legacy A:P shape
        static final int WIDTH_WITH_COMMENTS = 17; // A:Q shape
        // Legacy 12-column layout: run,asteroid,timestamp,material,percent,before,after,actual,core,body,duds,commander
        static final int LEGACY12_BODY = 9;
        static final int LEGACY12_DUDS = 10;
        static final int LEGACY12_COMMANDER = 11;
        // Legacy 9-column layout: run,timestamp,material,percent,before,after,actual,body,commander
        static final int LEGACY9_TIMESTAMP = 1;
        static final int LEGACY9_MATERIAL = 2;
        static final int LEGACY9_PERCENT = 3;
        static final int LEGACY9_BEFORE = 4;
        static final int LEGACY9_AFTER = 5;
        static final int LEGACY9_ACTUAL = 6;
        static final int LEGACY9_BODY = 7;
        static final int LEGACY9_COMMANDER = 8;
    }

    /** Preferences value: per-commander worksheet layout (after legacy migration). */
    public static final int MINING_LAYOUT_VERSION_PER_COMMANDER_TABS = 1;

    private static final int LAYOUT_VERSION_PER_COMMANDER = MINING_LAYOUT_VERSION_PER_COMMANDER_TABS;

    /**
     * Comparator for merged multi-tab prospector rows (ascending timestamp; null timestamps last).
     */
    public static final Comparator<ProspectorLogRow> PROSPECTOR_MERGED_ROWS_BY_TIMESTAMP =
            Comparator.comparing(ProspectorLogRow::getTimestamp, Comparator.nullsLast(Comparator.naturalOrder()));

    private final String spreadsheetId;
    private final String url;
    private static final String MISSING_SHEET_URL_MESSAGE =
            "Google Sheets URL is not configured. Open Mining preferences and set the sheet URL, then Connect to Google.";

    public GoogleSheetsBackend(String spreadsheetUrl) {
        this.url = spreadsheetUrl != null ? spreadsheetUrl.trim() : "";
        this.spreadsheetId = parseSpreadsheetId(this.url);
    }

    /**
     * Extract spreadsheet ID from the edit URL, e.g.
     * https://docs.google.com/spreadsheets/d/18bYWZFYQWKZREZIMOh6A/edit?gid=43311951
     */
    static String parseSpreadsheetId(String spreadsheetUrl) {
        if (spreadsheetUrl == null || spreadsheetUrl.isBlank()) {
            return "";
        }
        Matcher m = SPREADSHEET_ID_PATTERN.matcher(spreadsheetUrl);
        return m.find() ? m.group(1) : "";
    }

    /** True when {@code values} is null, empty, or only a header row (no data rows). */
    public static boolean legacySheetIsEmptyOrHeaderOnly(List<List<Object>> values) {
        return values == null || values.size() <= 1;
    }

    /**
     * True when the only row after the header is the standard migration note in column A (idempotent migrate).
     */
    public static boolean legacySheetIsMigrationNoteOnly(List<List<Object>> values) {
        if (values == null || values.size() != 2) {
            return false;
        }
        List<Object> r = values.get(1);
        if (r == null || r.isEmpty()) {
            return false;
        }
        Object a0 = r.get(0);
        String s = a0 == null ? "" : a0.toString();
        return s.contains("Migrated to per-commander");
    }

    /**
     * True when {@link #migrateLegacySheetToCommanderTabs()} would copy rows into commander tabs
     * (real data present, not already reduced to the migration note only).
     */
    public static boolean legacySheetNeedsCommanderTabSplit(List<List<Object>> values) {
        if (legacySheetIsEmptyOrHeaderOnly(values)) {
            return false;
        }
        if (legacySheetIsMigrationNoteOnly(values)) {
            return false;
        }
        return true;
    }

    /**
     * Whether first-launch migration may run for the given layout/backend/url. Does not read preferences or OAuth.
     */
    public static boolean shouldRunFirstLaunchMiningSheetMigration(int layoutVersion, String backend, String url) {
        if (layoutVersion >= MINING_LAYOUT_VERSION_PER_COMMANDER_TABS) {
            return false;
        }
        if (!"google".equals(backend) && !"both".equals(backend)) {
            return false;
        }
        return url != null && !url.isBlank();
    }

    /**
     * Whether first-launch migration may run (layout version, backend, URL from preferences). Does not check OAuth.
     */
    public static boolean shouldRunFirstLaunchMiningSheetMigration() {
        return shouldRunFirstLaunchMiningSheetMigration(
                OverlayPreferences.getMiningGoogleSheetsLayoutVersion(),
                OverlayPreferences.getMiningLogBackend(),
                OverlayPreferences.getMiningGoogleSheetsUrl());
    }

    private static Sheets createSheetsService() throws IOException, GeneralSecurityException {
        var credential = GoogleSheetsAuth.getCredential();
        if (credential == null) {
            return null;
        }
        var transport = GoogleNetHttpTransport.newTrustedTransport();
        var jsonFactory = GsonFactory.getDefaultInstance();
        return new Sheets.Builder(transport, jsonFactory, credential)
            .setApplicationName("EDO-Overlay-Mining")
            .build();
    }

    /** Sheet range: Run … Comments (A–Q) for a named worksheet. */
    static String rangeA1PForSheetTitle(String sheetTitle) {
        return MiningSheetTitles.rangeA1P(sheetTitle);
    }

    /**
     * True when the sheet header row uses the current layout with a dedicated Ship column (index 13).
     */
    public static boolean headerDefinesProspectorShipColumn(List<Object> header) {
        if (header == null || header.size() <= Col.SHIP) {
            return false;
        }
        return "Ship".equalsIgnoreCase(str(header.get(Col.SHIP)));
    }

    /**
     * Some tabs were saved without a Ship column: headers show Commander, then Start time, then End time (and
     * sometimes an extra column). Data was still written with indices 12–15 = Commander, Ship, Start, End, so the
     * ship name appeared under the "Start time" label. When every data row is at most 15 cells wide, remap from
     * (cmdr, start, end) at 12–14 into the canonical 16-column shape; when rows are already 16 wide, replace only the
     * header row with the canonical titles.
     */
    static void upgradeProspectorSheetIfCommanderStartEndLayoutWithoutShip(List<List<Object>> values) {
        if (values == null || values.size() < 2) {
            return;
        }
        List<Object> header = values.get(0);
        if (header == null || headerDefinesProspectorShipColumn(header)) {
            return;
        }
        if (header.size() < 14) {
            return;
        }
        String h12 = str(header.get(Col.COMMANDER));
        String h13 = str(header.get(Col.SHIP));
        if (!h12.toLowerCase(Locale.ROOT).contains("commander") || !h13.toLowerCase(Locale.ROOT).contains("start")) {
            return;
        }
        boolean anyDataRowLen16 = false;
        for (int i = 1; i < values.size(); i++) {
            List<Object> r = values.get(i);
            if (r != null && r.size() >= Col.WIDTH_WITH_SHIP) {
                anyDataRowLen16 = true;
                break;
            }
        }
        if (!anyDataRowLen16) {
            values.set(0, new ArrayList<>(headerRow17()));
            for (int i = 1; i < values.size(); i++) {
                List<Object> row = values.get(i);
                if (row == null) {
                    continue;
                }
                if (!(row instanceof ArrayList)) {
                    row = new ArrayList<>(row);
                    values.set(i, row);
                }
                List<Object> out = new ArrayList<>(Col.WIDTH_WITH_COMMENTS);
                for (int c = 0; c < Col.COMMANDER; c++) {
                    out.add(c < row.size() ? row.get(c) : "");
                }
                out.add(row.size() > Col.COMMANDER ? row.get(Col.COMMANDER) : "");
                out.add("");
                out.add("");
                out.add(row.size() > Col.SHIP ? row.get(Col.SHIP) : "");
                out.add(row.size() > Col.COMMENTS ? row.get(Col.COMMENTS) : "");
                values.set(i, out);
            }
        } else {
            values.set(0, new ArrayList<>(headerRow17()));
        }
    }

    /**
     * Pads a data row to 17 columns (Google may omit trailing empty cells) and clears obvious ship/start/end glitches.
     */
    static void normalizeProspectorDataRowForHeader(List<Object> header, List<Object> row) {
        if (row == null) {
            return;
        }
        ensureRowSize(row, Col.WIDTH_WITH_SHIP);
        recoverMisplacedShipNameIntoColumn13(row);
        repairDuplicateShipInRunTimeColumns(row);
        ensureRowSize(row, Col.WIDTH_WITH_COMMENTS);
    }

    /**
     * When Ship (13) is empty but Start or End holds non-timestamp text (e.g. ship name written into the wrong column),
     * move that value into Ship and clear the slot. Prefers recovering from End (16) then Start (15).
     */
    static void recoverMisplacedShipNameIntoColumn13(List<Object> row) {
        if (row == null || row.size() < Col.WIDTH_WITH_COMMENTS) {
            return;
        }
        if (!normProspectorShipCell(row.get(Col.SHIP)).isEmpty()) {
            return;
        }
        if (tryMoveNonTimestampFromSlotIntoShip(row, Col.END)) {
            return;
        }
        tryMoveNonTimestampFromSlotIntoShip(row, Col.START);
    }

    private static String normProspectorShipCell(Object o) {
        String s = str(o);
        return "-".equals(s) ? "" : s;
    }

    /**
     * @return true if a value was moved into column 13
     */
    private static boolean tryMoveNonTimestampFromSlotIntoShip(List<Object> row, int fromCol) {
        Object raw = row.get(fromCol);
        String t = str(raw);
        if (t.isEmpty() || "-".equals(t)) {
            return false;
        }
        if (parseTimestampCell(raw) != null) {
            return false;
        }
        if (fromCol == Col.START && ProspectorMiningLogPolicy.looksLikeRunStartTimestamp(t)) {
            return false;
        }
        row.set(Col.SHIP, raw);
        row.set(fromCol, "");
        return true;
    }

    /**
     * Clears Start / End when they repeat the ship cell text but do not parse as timestamps (classic N+O+P ship
     * duplication after a bad row-width fix). Does not clear real times or unrelated text.
     */
    static void repairDuplicateShipInRunTimeColumns(List<Object> row) {
        if (row == null || row.size() < Col.WIDTH_WITH_COMMENTS) {
            return;
        }
        String ship = str(row.get(Col.SHIP));
        if (ship.isEmpty() || "-".equals(ship)) {
            return;
        }
        Object rawStart = row.get(Col.START);
        Object rawEnd = row.get(Col.END);
        if (parseTimestampCell(rawStart) == null && ship.equalsIgnoreCase(str(rawStart))) {
            row.set(Col.START, "");
        }
        if (parseTimestampCell(rawEnd) == null && ship.equalsIgnoreCase(str(rawEnd))) {
            row.set(Col.END, "");
        }
    }

    /**
     * After reading A:Q from Sheets: upgrade wrong headers missing Ship, then pad every data row to 17 columns and
     * repair duplicate ship text in start/end slots.
     */
    static void normalizeProspectorSheetValuesInPlace(List<List<Object>> values) {
        if (values == null || values.size() < 2) {
            return;
        }
        upgradeProspectorSheetIfCommanderStartEndLayoutWithoutShip(values);
        List<Object> header = values.get(0);
        if (header != null && header.size() == 16) {
            List<Object> h = new ArrayList<>(header);
            h.add("Comments");
            values.set(0, h);
        }
        for (int i = 1; i < values.size(); i++) {
            List<Object> row = values.get(i);
            if (row == null) {
                continue;
            }
            // Arrays.asList / List.of cannot grow; ensureRowSize uses add.
            if (!(row instanceof ArrayList)) {
                row = new ArrayList<>(row);
                values.set(i, row);
            }
            normalizeProspectorDataRowForHeader(values.get(0), row);
        }
    }

    static int sheetRunStartColumnIndex(List<Object> row) {
        return row != null && row.size() >= Col.WIDTH_WITH_COMMENTS ? Col.START : Col.SHIP;
    }

    static int sheetRunEndColumnIndex(List<Object> row) {
        return row != null && row.size() >= Col.WIDTH_WITH_COMMENTS ? Col.END : Col.COMMENTS;
    }

    private static String truncateMsg(String m) {
        if (m == null) {
            return "Unknown error";
        }
        m = m.trim();
        return m.length() > 200 ? m.substring(0, 197) + "..." : m;
    }

    /** First worksheet that is not Archive; used as a legacy read fallback. */
    private static String firstNonArchiveWorksheetTitle(List<Sheet> sheetList) {
        if (sheetList == null) {
            return null;
        }
        for (Sheet sh : sheetList) {
            if (sh == null || sh.getProperties() == null) {
                continue;
            }
            String title = sh.getProperties().getTitle();
            if (title == null || title.isBlank()) {
                continue;
            }
            if ("Archive".equalsIgnoreCase(title.trim())) {
                continue;
            }
            return title;
        }
        return null;
    }

    /**
     * Tabs we already verified exist (or just created). Avoids a spreadsheets.get on every append/upsert.
     * Key is spreadsheetId + NUL + title. Cleared when the sheet is missing on a values call (best-effort).
     */
    private static final Set<String> ENSURED_SHEET_WITH_HEADER_KEYS = ConcurrentHashMap.newKeySet();

    /** For tests that need a clean slate when reusing the same spreadsheet id. */
    static void clearEnsuredSheetWithHeaderCacheForTests() {
        ENSURED_SHEET_WITH_HEADER_KEYS.clear();
    }

    static void forgetEnsuredSheetWithHeader(String spreadsheetId, String title) {
        if (spreadsheetId == null || title == null) {
            return;
        }
        ENSURED_SHEET_WITH_HEADER_KEYS.remove(spreadsheetId + "\0" + title);
    }

    private static boolean sheetErrorSuggestsMissingWorksheet(String m) {
        if (m == null) {
            return false;
        }
        return m.contains("Unable to parse range")
                || m.contains("not found")
                || m.contains("Invalid value at");
    }

    private void ensureSheetWithHeader(Sheets sheets, String title) throws IOException, GeneralSecurityException {
        String cacheKey = spreadsheetId + "\0" + title;
        if (ENSURED_SHEET_WITH_HEADER_KEYS.contains(cacheKey)) {
            return;
        }
        Spreadsheet spr = sheets.spreadsheets().get(spreadsheetId).execute();
        List<Sheet> list = spr.getSheets();
        if (list != null) {
            for (Sheet sh : list) {
                SheetProperties p = sh.getProperties();
                if (p != null && Objects.equals(title, p.getTitle())) {
                    ENSURED_SHEET_WITH_HEADER_KEYS.add(cacheKey);
                    return;
                }
            }
        }
        SheetProperties props = new SheetProperties().setTitle(title);
        AddSheetRequest add = new AddSheetRequest().setProperties(props);
        Request req = new Request().setAddSheet(add);
        BatchUpdateSpreadsheetRequest batch = new BatchUpdateSpreadsheetRequest()
            .setRequests(Collections.singletonList(req));
        sheets.spreadsheets().batchUpdate(spreadsheetId, batch).execute();
        ValueRange headerOnly = new ValueRange().setValues(Collections.singletonList(headerRow17()));
        sheets.spreadsheets().values()
            .update(spreadsheetId, rangeA1PForSheetTitle(title), headerOnly)
            .setValueInputOption(VALUE_INPUT_OPTION_USER_ENTERED)
            .execute();
        ENSURED_SHEET_WITH_HEADER_KEYS.add(cacheKey);
    }

    private static List<Object> headerRow17() {
        List<Object> h = new ArrayList<>();
        h.add("Run");
        h.add("Asteroid");
        h.add("Timestamp");
        h.add("Type");
        h.add("%");
        h.add("Before");
        h.add("After");
        h.add("Actual");
        h.add("Core");
        h.add("Duds");
        h.add("System");
        h.add("Body");
        h.add("Commander");
        h.add("Ship");
        h.add("Comments");
        h.add("Start time");
        h.add("End time");
        return h;
    }

    /**
     * Renumber prospector runs in the configured Google Sheet so that:
     * - Run numbers are globally unique (1, 2, 3, ...) across all commanders.
     * - Blocks of rows that previously shared the same (run, commander) stay together.
     * - Those blocks are sorted from earliest to latest by their first timestamp.
     *
     * This reads all rows, computes new run numbers, optionally reorders the blocks by time,
     * and writes the full A:Q range back to the sheet.
     */
    public static void renumberRunsAndSortUsingPreferences(Component parent) {
        String url = OverlayPreferences.getMiningGoogleSheetsUrl();
        if (url == null || url.isBlank()) {
            EdoOptionDialog.showMessage(parent,
                "Set a Google Sheets URL in the Mining preferences first.",
                "No Google Sheet configured",
                JOptionPane.WARNING_MESSAGE);
            return;
        }
        GoogleSheetsBackend backend = new GoogleSheetsBackend(url);
        backend.renumberRunsAndSort(parent);
    }

    /**
     * Reads every {@code CMDR …} mining worksheet (A:Q), normalizes row widths, clears Start/End cells that duplicate
     * the ship name without a parseable timestamp, and writes the full grid back. Use once after upgrading from a
     * build that mis-handled trailing-empty API rows.
     */
    public ProspectorWriteResult repairAllCmdrMiningWorksheetLayoutsResult() {
        if (spreadsheetId.isEmpty()) {
            return ProspectorWriteResult.failure("No spreadsheet ID");
        }
        try {
            Sheets sheets = createSheetsService();
            if (sheets == null) {
                return authFailure();
            }
            Spreadsheet spr = sheets.spreadsheets().get(spreadsheetId).execute();
            List<Sheet> sheetList = spr.getSheets();
            if (sheetList == null || sheetList.isEmpty()) {
                return ProspectorWriteResult.ok();
            }
            List<String> cmdrTitles = new ArrayList<>();
            for (Sheet sh : sheetList) {
                SheetProperties p = sh.getProperties();
                if (p == null) {
                    continue;
                }
                String title = p.getTitle();
                if (title == null || title.isBlank()) {
                    continue;
                }
                if (!MiningSheetTitles.isCmdrMiningWorksheet(title)) {
                    continue;
                }
                cmdrTitles.add(title);
            }
            if (cmdrTitles.isEmpty()) {
                return ProspectorWriteResult.ok();
            }
            int tabsWritten = 0;
            for (String sheetTitle : cmdrTitles) {
                ValueRange response = sheets.spreadsheets().values()
                        .get(spreadsheetId, rangeA1PForSheetTitle(sheetTitle))
                        .setValueRenderOption(VALUE_RENDER_FOR_REWRITE)
                        .setDateTimeRenderOption(DATE_TIME_RENDER_SERIAL)
                        .execute();
                List<List<Object>> values = response.getValues();
                if (values == null || values.size() <= 1) {
                    continue;
                }
                normalizeProspectorSheetValuesInPlace(values);
                serialDateCellsToWritableText(values);
                sheets.spreadsheets().values()
                        .update(spreadsheetId, rangeA1PForSheetTitle(sheetTitle), new ValueRange().setValues(values))
                        .setValueInputOption(VALUE_INPUT_OPTION_USER_ENTERED)
                        .execute();
                tabsWritten++;
            }
            if (tabsWritten == 0) {
                return ProspectorWriteResult.ok();
            }
            return ProspectorWriteResult.ok();
        } catch (Exception e) {
            return ProspectorWriteResult.failure(truncateMsg(e.getMessage()), e);
        }
    }

    private static ProspectorWriteResult authFailure() {
        return ProspectorWriteResult.failure("Google Sheets is not signed in. Configure OAuth in Mining preferences.");
    }

    private static ProspectorWriteResult missingSpreadsheetUrlFailure() {
        return ProspectorWriteResult.failure(MISSING_SHEET_URL_MESSAGE);
    }

    private static List<Object> rowToSheetValues(ProspectorLogRow r, ZoneId zone, DateTimeFormatter fmt) {
        String ts = r.getTimestamp() != null ? r.getTimestamp().atZone(zone).format(fmt) : "-";
        String fullBody = (r.getFullBodyName() != null) ? r.getFullBodyName() : "";
        String[] sysBody = splitSystemAndBody(fullBody);
        String system = sysBody[0];
        String body = sysBody[1];
        String commander = (r.getCommanderName() != null && !r.getCommanderName().isEmpty()) ? r.getCommanderName() : "-";
        String ship = (r.getShipType() != null && !r.getShipType().isEmpty()) ? r.getShipType() : "-";
        String material = (r.getMaterial() != null && !r.getMaterial().isEmpty()) ? r.getMaterial() : "-";
        String asteroid = (r.getAsteroidId() != null && !r.getAsteroidId().isEmpty()) ? r.getAsteroidId() : "-";
        String core = (r.getCoreType() != null && !r.getCoreType().isEmpty()) ? r.getCoreType() : "-";
        List<Object> row = new ArrayList<>();
        row.add(r.getRun());
        row.add(asteroid);
        row.add(ts);
        row.add(material);
        row.add(r.getPercent());
        row.add(r.getBeforeAmount());
        row.add(r.getAfterAmount());
        row.add(r.getDifference());
        row.add(core);
        row.add(r.getDuds());
        row.add(system);
        row.add(body);
        row.add(commander);
        row.add(ship);
        row.add(r.getComments() != null ? r.getComments() : "");
        row.add(r.getRunStartTime() != null ? r.getRunStartTime().atZone(zone).format(fmt) : "");
        row.add(r.getRunEndTime() != null ? r.getRunEndTime().atZone(zone).format(fmt) : "");
        return row;
    }

    /**
     * Append rows to the commander-specific worksheet (per-row commander must match for a single batch).
     */
    public ProspectorWriteResult appendRowsResult(List<ProspectorLogRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return ProspectorWriteResult.ok();
        }
        if (spreadsheetId.isEmpty()) {
            return missingSpreadsheetUrlFailure();
        }
        ProspectorLogRow first = rows.get(0);
        String sheetTitle = MiningSheetTitles.sheetTitleForCommander(first != null ? first.getCommanderName() : "-");
        try {
            Sheets sheets = createSheetsService();
            if (sheets == null) {
                return authFailure();
            }
            ensureSheetWithHeader(sheets, sheetTitle);
            List<List<Object>> values = new ArrayList<>();
            ZoneId zone = ZoneId.systemDefault();
            DateTimeFormatter fmt = SHEET_DATE_TIME_WRITE_FORMAT;
            for (ProspectorLogRow r : rows) {
                if (r != null) {
                    values.add(rowToSheetValues(r, zone, fmt));
                }
            }
            ValueRange bodyRange = new ValueRange().setValues(values);
            sheets.spreadsheets().values()
                .append(spreadsheetId, rangeA1PForSheetTitle(sheetTitle), bodyRange)
                .setValueInputOption(VALUE_INPUT_OPTION_USER_ENTERED)
                .setInsertDataOption("INSERT_ROWS")
                .execute();
            return ProspectorWriteResult.ok();
        } catch (Exception e) {
            if (sheetErrorSuggestsMissingWorksheet(e.getMessage())) {
                forgetEnsuredSheetWithHeader(spreadsheetId, sheetTitle);
            }
            return ProspectorWriteResult.failure(truncateMsg(e.getMessage()), e);
        }
    }

    @Override
    public void appendRows(List<ProspectorLogRow> rows) {
        appendRowsResult(rows);
    }

    /**
     * Insert or update prospector rows keyed by (run, asteroid, material, commander). System/body columns
     * are not part of row identity; existing non-blank location cells are preserved on update.
     */
    public ProspectorWriteResult upsertRowsResult(List<ProspectorLogRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return ProspectorWriteResult.ok();
        }
        if (spreadsheetId.isEmpty()) {
            return missingSpreadsheetUrlFailure();
        }
        ProspectorLogRow head = rows.stream().filter(Objects::nonNull).findFirst().orElse(null);
        if (head == null) {
            return ProspectorWriteResult.ok();
        }
        String sheetTitle = MiningSheetTitles.sheetTitleForCommander(head.getCommanderName());
        try {
            Sheets sheets = createSheetsService();
            if (sheets == null) {
                return authFailure();
            }
            ensureSheetWithHeader(sheets, sheetTitle);
            ValueRange response = sheets.spreadsheets().values()
                .get(spreadsheetId, rangeA1PForSheetTitle(sheetTitle))
                .setValueRenderOption(VALUE_RENDER_FOR_REWRITE)
                .setDateTimeRenderOption(DATE_TIME_RENDER_SERIAL)
                .execute();
            List<List<Object>> values = response.getValues();
            if (values == null || values.isEmpty()) {
                return appendRowsResult(rows);
            }

            List<Object> header = values.get(0);
            if (header == null || header.size() < 13) {
                return appendRowsResult(rows);
            }
            normalizeProspectorSheetValuesInPlace(values);

            ZoneId zone = ZoneId.systemDefault();
            DateTimeFormatter fmt = SHEET_DATE_TIME_WRITE_FORMAT;

            for (ProspectorLogRow r : rows) {
                if (r == null) {
                    continue;
                }
                String ts = r.getTimestamp() != null ? r.getTimestamp().atZone(zone).format(fmt) : "-";
                String fullBody = r.getFullBodyName() != null ? r.getFullBodyName() : "";
                String[] sysBody = splitSystemAndBody(fullBody);
                String incSystem = sysBody[0].trim();
                String incBody = sysBody[1].trim();
                String commander = (r.getCommanderName() != null && !r.getCommanderName().isEmpty()) ? r.getCommanderName() : "-";
                String shipCell = (r.getShipType() != null && !r.getShipType().isEmpty()) ? r.getShipType() : "-";
                String material = (r.getMaterial() != null && !r.getMaterial().isEmpty()) ? r.getMaterial() : "-";
                String asteroid = (r.getAsteroidId() != null && !r.getAsteroidId().isEmpty()) ? r.getAsteroidId() : "-";
                String incomingCore = (r.getCoreType() != null && !r.getCoreType().isEmpty()) ? r.getCoreType().trim() : "";
                String incomingComments = (r.getComments() != null && !r.getComments().isEmpty()) ? r.getComments().trim() : "";

                boolean updated = false;
                // Match (run, asteroid, material, commander) with flexible system/body so blank journal
                // location does not append a duplicate row. When incoming location is blank, prefer updating
                // a row that already has system/body so orphan "-" rows are not chosen first.
                int matchIdx = findProspectorUpsertRowIndex(values, r.getRun(), asteroid, material, commander,
                        incSystem, incBody);
                if (matchIdx >= 0) {
                    List<Object> row = values.get(matchIdx);
                    ensureRowSize(row, 17);
                    String existingSystem = str(row.get(Col.SYSTEM));
                    String existingBody = str(row.get(Col.BODY));

                    // Keep existing system/body when already set so journal location churn does not rewrite columns.
                    String outSystem = !isBlankSheetCell(existingSystem)
                            ? existingSystem
                            : (!isBlankSheetCell(incSystem) ? incSystem : "");
                    String outBody = !isBlankSheetCell(existingBody)
                            ? existingBody
                            : (!isBlankSheetCell(incBody) ? incBody : "");
                    if (isBlankSheetCell(outSystem)) {
                        outSystem = "";
                    }
                    if (isBlankSheetCell(outBody)) {
                        outBody = "";
                    }

                    row.set(Col.RUN, r.getRun());
                    row.set(Col.ASTEROID, asteroid);
                    row.set(Col.TIMESTAMP, ts);
                    row.set(Col.MATERIAL, material);
                    row.set(Col.PERCENT, r.getPercent());
                    row.set(Col.BEFORE, r.getBeforeAmount());
                    row.set(Col.AFTER, r.getAfterAmount());
                    row.set(Col.ACTUAL, r.getDifference());
                    String existingCore = row.size() > Col.CORE ? str(row.get(Col.CORE)) : "";
                    row.set(Col.CORE, mergeProspectorCoreForUpsert(incomingCore, existingCore));
                    row.set(Col.DUDS, mergeProspectorDudsForUpsert(r.getDuds(), parseInt(row.get(Col.DUDS), 0)));
                    row.set(Col.SYSTEM, outSystem);
                    row.set(Col.BODY, outBody);
                    row.set(Col.COMMANDER, commander);
                    row.set(Col.SHIP, shipCell);
                    int startCol = sheetRunStartColumnIndex(row);
                    int endCol = sheetRunEndColumnIndex(row);
                    String existingStart = row.size() > startCol ? str(row.get(startCol)) : "";
                    if (ProspectorMiningLogPolicy.shouldWriteRunStartOnUpsertExistingRow(
                            asteroid,
                            existingStart,
                            r.getRunStartTime())) {
                        row.set(startCol, r.getRunStartTime().atZone(zone).format(fmt));
                    }
                    if (r.getRunEndTime() != null) {
                        row.set(endCol, r.getRunEndTime().atZone(zone).format(fmt));
                    }
                    String existingComments = row.size() > Col.COMMENTS ? str(row.get(Col.COMMENTS)) : "";
                    row.set(Col.COMMENTS, mergeProspectorCommentsForUpsert(incomingComments, existingComments));
                    updated = true;
                }

                if (!updated) {
                    String outSystem = isBlankSheetCell(incSystem) ? "" : incSystem;
                    String outBody = isBlankSheetCell(incBody) ? "" : incBody;
                    String coreForNewRow = incomingCore.isEmpty() ? "-" : incomingCore;
                    List<Object> newRow = new ArrayList<>();
                    newRow.add(r.getRun());
                    newRow.add(asteroid);
                    newRow.add(ts);
                    newRow.add(material);
                    newRow.add(r.getPercent());
                    newRow.add(r.getBeforeAmount());
                    newRow.add(r.getAfterAmount());
                    newRow.add(r.getDifference());
                    newRow.add(coreForNewRow);
                    newRow.add(r.getDuds());
                    newRow.add(outSystem);
                    newRow.add(outBody);
                    newRow.add(commander);
                    newRow.add(shipCell);
                    boolean asteroidA = "A".equalsIgnoreCase(asteroid != null ? asteroid.trim() : "");
                    newRow.add(incomingComments.isEmpty() ? "" : incomingComments);
                    newRow.add((asteroidA && r.getRunStartTime() != null)
                            ? r.getRunStartTime().atZone(zone).format(fmt)
                            : "");
                    newRow.add(r.getRunEndTime() != null ? r.getRunEndTime().atZone(zone).format(fmt) : "");
                    values.add(newRow);
                }
            }
            sortProspectorDataRowsInPlace(values);
            serialDateCellsToWritableText(values);

            ValueRange bodyRange = new ValueRange().setValues(values);
            sheets.spreadsheets().values()
                .update(spreadsheetId, rangeA1PForSheetTitle(sheetTitle), bodyRange)
                .setValueInputOption(VALUE_INPUT_OPTION_USER_ENTERED)
                .execute();
            return ProspectorWriteResult.ok();
        } catch (Exception e) {
            if (sheetErrorSuggestsMissingWorksheet(e.getMessage())) {
                forgetEnsuredSheetWithHeader(spreadsheetId, sheetTitle);
            }
            return ProspectorWriteResult.failure(truncateMsg(e.getMessage()), e);
        }
    }

    public void upsertRows(List<ProspectorLogRow> rows) {
        upsertRowsResult(rows);
    }

    @Override
    public List<ProspectorLogRow> loadRows() {
        // Backwards-compatible: ignore status, just return whatever rows we have.
        ProspectorLoadResult result = loadRowsWithStatus();
        return result != null ? result.getRows() : Collections.emptyList();
    }

    /**
     * Load all rows from all worksheets (merged), for spreadsheet table display.
     */
    public ProspectorLoadResult loadRowsWithStatus() {
        if (spreadsheetId.isEmpty()) {
            return new ProspectorLoadResult(ProspectorLoadResult.Status.ERROR, Collections.emptyList(),
                    MISSING_SHEET_URL_MESSAGE);
        }
        try {
            Sheets sheets = createSheetsService();
            if (sheets == null) {
                return new ProspectorLoadResult(ProspectorLoadResult.Status.ERROR, Collections.emptyList(),
                        "Google Sheets is not signed in.");
            }
            Spreadsheet spr = sheets.spreadsheets().get(spreadsheetId).execute();
            List<Sheet> sheetList = spr.getSheets();
            if (sheetList == null || sheetList.isEmpty()) {
                return new ProspectorLoadResult(ProspectorLoadResult.Status.EMPTY_SHEET, Collections.emptyList());
            }
            List<String> cmdrTitles = new ArrayList<>();
            for (Sheet sh : sheetList) {
                SheetProperties p = sh.getProperties();
                if (p == null) {
                    continue;
                }
                String title = p.getTitle();
                if (title == null || title.isBlank()) {
                    continue;
                }
                if (!MiningSheetTitles.isCmdrMiningWorksheet(title)) {
                    continue;
                }
                cmdrTitles.add(title);
            }
            if (cmdrTitles.isEmpty()) {
                // Backward-compat fallback: some users still keep data on a legacy non-CMDR tab.
                // Prefer showing that data over returning an empty table in Google mode.
                String fallbackTitle = firstNonArchiveWorksheetTitle(sheetList);
                if (fallbackTitle == null) {
                    return new ProspectorLoadResult(ProspectorLoadResult.Status.EMPTY_SHEET, Collections.emptyList());
                }
                ValueRange vr = sheets.spreadsheets().values()
                        .get(spreadsheetId, rangeA1PForSheetTitle(fallbackTitle))
                        .setValueRenderOption(VALUE_RENDER_FOR_LOAD)
                        .setDateTimeRenderOption(DATE_TIME_RENDER_SERIAL)
                        .execute();
                List<List<Object>> values = vr != null ? vr.getValues() : null;
                if (values == null || values.size() <= 1) {
                    return new ProspectorLoadResult(ProspectorLoadResult.Status.EMPTY_SHEET, Collections.emptyList());
                }
                List<ProspectorLogRow> legacyRows = parseSheetDataRows(values, fallbackTitle);
                if (legacyRows.isEmpty()) {
                    return new ProspectorLoadResult(ProspectorLoadResult.Status.EMPTY_SHEET, Collections.emptyList());
                }
                legacyRows.sort(PROSPECTOR_MERGED_ROWS_BY_TIMESTAMP);
                return new ProspectorLoadResult(ProspectorLoadResult.Status.OK, legacyRows);
            }
            List<String> ranges = new ArrayList<>(cmdrTitles.size());
            for (String title : cmdrTitles) {
                ranges.add(rangeA1PForSheetTitle(title));
            }
            BatchGetValuesResponse batchResponse;
            try {
                batchResponse = sheets.spreadsheets().values()
                    .batchGet(spreadsheetId)
                    .setRanges(ranges)
                    .execute();
            } catch (Exception ex) {
                return new ProspectorLoadResult(ProspectorLoadResult.Status.ERROR, Collections.emptyList(),
                        truncateMsg(ex.getMessage()));
            }
            List<ValueRange> valueRanges = batchResponse.getValueRanges();
            List<ProspectorLogRow> all = new ArrayList<>();
            if (valueRanges == null || valueRanges.size() != cmdrTitles.size()) {
                return new ProspectorLoadResult(ProspectorLoadResult.Status.ERROR, Collections.emptyList(),
                        "Unexpected Google Sheets batch read response.");
            }
            for (int i = 0; i < cmdrTitles.size(); i++) {
                String title = cmdrTitles.get(i);
                ValueRange response = valueRanges.get(i);
                List<List<Object>> values = response != null ? response.getValues() : null;
                if (values == null || values.size() <= 1) {
                    continue;
                }
                all.addAll(parseSheetDataRows(values, title));
            }
            if (all.isEmpty()) {
                return new ProspectorLoadResult(ProspectorLoadResult.Status.EMPTY_SHEET, Collections.emptyList());
            }
            all.sort(PROSPECTOR_MERGED_ROWS_BY_TIMESTAMP);
            return new ProspectorLoadResult(ProspectorLoadResult.Status.OK, all);
        } catch (Exception e) {
            return new ProspectorLoadResult(ProspectorLoadResult.Status.ERROR, Collections.emptyList(),
                    truncateMsg(e.getMessage()));
        }
    }

    /**
     * Load rows for one commander only (that commander's worksheet), for run-number resolution.
     */
    public ProspectorLoadResult loadRowsWithStatusForCommander(String commander) {
        if (spreadsheetId.isEmpty()) {
            return new ProspectorLoadResult(ProspectorLoadResult.Status.ERROR, Collections.emptyList(),
                    MISSING_SHEET_URL_MESSAGE);
        }
        try {
            Sheets sheets = createSheetsService();
            if (sheets == null) {
                return new ProspectorLoadResult(ProspectorLoadResult.Status.ERROR, Collections.emptyList(),
                        "Google Sheets is not signed in.");
            }
            String sheetTitle = MiningSheetTitles.sheetTitleForCommander(commander);
            ValueRange response;
            try {
                response = sheets.spreadsheets().values()
                    .get(spreadsheetId, rangeA1PForSheetTitle(sheetTitle))
                    .setValueRenderOption(VALUE_RENDER_FOR_LOAD)
                    .setDateTimeRenderOption(DATE_TIME_RENDER_SERIAL)
                    .execute();
            } catch (Exception ex) {
                String m = ex.getMessage() != null ? ex.getMessage() : "";
                if (m.contains("Unable to parse range") || m.contains("not found")) {
                    forgetEnsuredSheetWithHeader(spreadsheetId, sheetTitle);
                    // Legacy fallback when a per-commander tab does not exist: load merged rows and filter.
                    ProspectorLoadResult all = loadRowsWithStatus();
                    if (all == null || all.getRows() == null || all.getRows().isEmpty()) {
                        return new ProspectorLoadResult(ProspectorLoadResult.Status.EMPTY_SHEET, Collections.emptyList());
                    }
                    List<ProspectorLogRow> filtered = new ArrayList<>();
                    String want = commander != null ? commander.trim() : "";
                    for (ProspectorLogRow r : all.getRows()) {
                        if (r == null) {
                            continue;
                        }
                        String got = r.getCommanderName() != null ? r.getCommanderName().trim() : "";
                        if (want.equalsIgnoreCase(got)) {
                            filtered.add(r);
                        }
                    }
                    if (filtered.isEmpty()) {
                        return new ProspectorLoadResult(ProspectorLoadResult.Status.EMPTY_SHEET, Collections.emptyList());
                    }
                    filtered.sort(Comparator.comparing(ProspectorLogRow::getTimestamp, Comparator.nullsLast(Comparator.naturalOrder())));
                    return new ProspectorLoadResult(ProspectorLoadResult.Status.OK, filtered);
                }
                return new ProspectorLoadResult(ProspectorLoadResult.Status.ERROR, Collections.emptyList(),
                        truncateMsg(ex.getMessage()));
            }
            List<List<Object>> values = response.getValues();
            if (values == null || values.size() <= 1) {
                return new ProspectorLoadResult(ProspectorLoadResult.Status.EMPTY_SHEET, Collections.emptyList());
            }
            List<ProspectorLogRow> out = parseSheetDataRows(values, MiningSheetTitles.sheetTitleForCommander(commander));
            out.sort(Comparator.comparing(ProspectorLogRow::getTimestamp, Comparator.nullsLast(Comparator.naturalOrder())));
            return new ProspectorLoadResult(ProspectorLoadResult.Status.OK, out);
        } catch (Exception e) {
            return new ProspectorLoadResult(ProspectorLoadResult.Status.ERROR, Collections.emptyList(),
                    truncateMsg(e.getMessage()));
        }
    }

    /**
     * @param worksheetTitle Google worksheet tab title; used when the Commander column is blank on per-commander tabs.
     */
    private List<ProspectorLogRow> parseSheetDataRows(List<List<Object>> values, String worksheetTitle) {
        if (values != null && values.size() > 1) {
            upgradeProspectorSheetIfCommanderStartEndLayoutWithoutShip(values);
        }
        List<ProspectorLogRow> out = new ArrayList<>();
        List<Object> header = values.size() > 0 ? values.get(0) : null;
        for (int i = 1; i < values.size(); i++) {
            List<Object> row = values.get(i);
            if (row == null || row.size() < 9) {
                continue;
            }
            List<Object> cells = new ArrayList<>(row);
            normalizeProspectorDataRowForHeader(header, cells);
            try {
                int run = parseInt(cells.get(Col.RUN), 0);
                if (run < 1) {
                    continue;
                }
                if (cells.size() > Col.COMMANDER) {
                    String asteroidId = str(cells.get(Col.ASTEROID));
                    Instant ts = parseTimestampCell(cells.get(Col.TIMESTAMP));
                    String material = str(cells.get(Col.MATERIAL));
                    double percent = parseDouble(cells.get(Col.PERCENT), 0.0);
                    double before = parseDouble(cells.get(Col.BEFORE), 0.0);
                    double after = parseDouble(cells.get(Col.AFTER), 0.0);
                    double diff = parseDouble(cells.get(Col.ACTUAL), 0.0);
                    String core = str(cells.get(Col.CORE));
                    int duds = parseInt(cells.get(Col.DUDS), 0);
                    String system = str(cells.get(Col.SYSTEM));
                    String body = str(cells.get(Col.BODY));
                    if (isBlankSheetCell(system)) {
                        system = "";
                    }
                    if (isBlankSheetCell(body)) {
                        body = "";
                    }
                    if (system.isEmpty() && !body.isEmpty()) {
                        String[] inferred = splitSystemAndBody(body);
                        if (!inferred[0].isEmpty()) {
                            system = inferred[0];
                            body = inferred[1];
                        }
                    }
                    String commander = commanderWithWorksheetDefault(str(cells.get(Col.COMMANDER)), worksheetTitle);
                    int startCol = sheetRunStartColumnIndex(cells);
                    int endCol = sheetRunEndColumnIndex(cells);
                    String shipType = "";
                    if (cells.size() >= Col.WIDTH_WITH_SHIP) {
                        shipType = str(cells.get(Col.SHIP));
                        if (isBlankSheetCell(shipType) || "-".equals(shipType.trim())) {
                            shipType = "";
                        }
                    }
                    String rawStart = (cells.size() > startCol && cells.get(startCol) != null) ? cells.get(startCol).toString() : "";
                    String rawEnd = (cells.size() > endCol && cells.get(endCol) != null) ? cells.get(endCol).toString() : "";
                    Instant runStart = (!rawStart.isBlank()) ? parseTimestampCell(cells.get(startCol)) : null;
                    Instant runEnd = (!rawEnd.isBlank()) ? parseTimestampCell(cells.get(endCol)) : null;
                    String fullBodyName = buildFullBodyName(system, body);
                    String comments = cells.size() > Col.COMMENTS ? str(cells.get(Col.COMMENTS)) : "";
                    out.add(new ProspectorLogRow(run, asteroidId, fullBodyName, ts, material, percent, before, after, diff, commander, shipType, core, duds, runStart, runEnd, comments));
                } else if (cells.size() > Col.BODY) {
                    String asteroidId = str(cells.get(Col.ASTEROID));
                    Instant ts = parseTimestampCell(cells.get(Col.TIMESTAMP));
                    String material = str(cells.get(Col.MATERIAL));
                    double percent = parseDouble(cells.get(Col.PERCENT), 0.0);
                    double before = parseDouble(cells.get(Col.BEFORE), 0.0);
                    double after = parseDouble(cells.get(Col.AFTER), 0.0);
                    double diff = parseDouble(cells.get(Col.ACTUAL), 0.0);
                    String core = str(cells.get(Col.CORE));
                    String body = str(cells.get(Col.LEGACY12_BODY));
                    if (isBlankSheetCell(body)) {
                        body = "";
                    }
                    int duds = parseInt(cells.get(Col.LEGACY12_DUDS), 0);
                    String commander = commanderWithWorksheetDefault(str(cells.get(Col.LEGACY12_COMMANDER)), worksheetTitle);
                    String fullBodyName = buildFullBodyName("", body);
                    out.add(new ProspectorLogRow(run, asteroidId, fullBodyName, ts, material, percent, before, after, diff, commander, core, duds));
                } else {
                    Instant ts = parseTimestampCell(cells.get(Col.LEGACY9_TIMESTAMP));
                    String material = str(cells.get(Col.LEGACY9_MATERIAL));
                    double percent = parseDouble(cells.get(Col.LEGACY9_PERCENT), 0.0);
                    double before = parseDouble(cells.get(Col.LEGACY9_BEFORE), 0.0);
                    double after = parseDouble(cells.get(Col.LEGACY9_AFTER), 0.0);
                    double diff = parseDouble(cells.get(Col.LEGACY9_ACTUAL), 0.0);
                    String fullBodyName = str(cells.get(Col.LEGACY9_BODY));
                    String commander = commanderWithWorksheetDefault(str(cells.get(Col.LEGACY9_COMMANDER)), worksheetTitle);
                    out.add(new ProspectorLogRow(run, fullBodyName, ts, material, percent, before, after, diff, commander));
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static String commanderWithWorksheetDefault(String commander, String worksheetTitle) {
        if (commander != null && !commander.isBlank()) {
            return commander;
        }
        if (worksheetTitle == null || worksheetTitle.isBlank()) {
            return commander != null ? commander : "";
        }
        if (!MiningSheetTitles.isCmdrMiningWorksheet(worksheetTitle)) {
            return commander != null ? commander : "";
        }
        String fromTab = MiningSheetTitles.commanderNameFromCmdrWorksheetTitle(worksheetTitle);
        return !fromTab.isBlank() ? fromTab : "";
    }

    /**
     * Background task: renumber and sort prospector runs, then report result to the user.
     */
    public void renumberRunsAndSort(Component parent) {
        SwingWorker<Void, Void> worker = new SwingWorker<>() {
            private Exception failure;
            private int groupsUpdated;
            private int rowsUpdated;

            @Override
            protected Void doInBackground() {
                try {
                    int[] result = renumberRunsAndSortInternal();
                    groupsUpdated = result[0];
                    rowsUpdated = result[1];
                } catch (Exception ex) {
                    failure = ex;
                }
                return null;
            }

            @Override
            protected void done() {
                if (failure != null) {
                    EdoOptionDialog.showMessage(parent,
                        "Unable to fix mining runs:\n" + failure.getMessage(),
                        "Mining Sheet Update Failed",
                        JOptionPane.ERROR_MESSAGE);
                    return;
                }
                if (rowsUpdated == 0) {
                    EdoOptionDialog.showMessage(parent,
                        "No mining rows were found to update.",
                        "Mining Sheet",
                        JOptionPane.INFORMATION_MESSAGE);
                    return;
                }
                EdoOptionDialog.showMessage(parent,
                    String.format(Locale.US,
                        "Updated %d run group(s), %d row(s).\nRuns are now unique and sorted from earliest to latest.",
                        groupsUpdated, rowsUpdated),
                    "Mining Sheet Updated",
                    JOptionPane.INFORMATION_MESSAGE);
            }
        };
        worker.execute();
    }

    /**
     * Core renumber/sort logic: each worksheet is renumbered 1..n within that sheet. Returns [groupCount, rowCount].
     */
    private int[] renumberRunsAndSortInternal() throws IOException, GeneralSecurityException {
        if (spreadsheetId == null || spreadsheetId.isBlank()) {
            return new int[] {0, 0};
        }
        Sheets sheets = createSheetsService();
        if (sheets == null) {
            return new int[] {0, 0};
        }
        Spreadsheet spr = sheets.spreadsheets().get(spreadsheetId).execute();
        List<Sheet> sheetList = spr.getSheets();
        if (sheetList == null || sheetList.isEmpty()) {
            return new int[] {0, 0};
        }
        int totalGroups = 0;
        int totalRows = 0;
        for (Sheet sh : sheetList) {
            SheetProperties p = sh.getProperties();
            if (p == null) {
                continue;
            }
            String title = p.getTitle();
            if (title == null || "Archive".equalsIgnoreCase(title.trim())) {
                continue;
            }
            int[] part = renumberOneSheet(sheets, title);
            totalGroups += part[0];
            totalRows += part[1];
        }
        return new int[] {totalGroups, totalRows};
    }

    private int[] renumberOneSheet(Sheets sheets, String sheetTitle) throws IOException {
        ValueRange response = sheets.spreadsheets().values()
            .get(spreadsheetId, rangeA1PForSheetTitle(sheetTitle))
            .setValueRenderOption(VALUE_RENDER_FOR_REWRITE)
            .setDateTimeRenderOption(DATE_TIME_RENDER_SERIAL)
            .execute();
        List<List<Object>> values = response.getValues();
        if (values == null || values.size() <= 1) {
            return new int[] {0, 0};
        }
        normalizeProspectorSheetValuesInPlace(values);

        List<Object> header = values.get(0);
        List<DataRow> dataRows = new ArrayList<>();

        for (int i = 1; i < values.size(); i++) {
            List<Object> row = values.get(i);
            if (isAllBlankRow(row)) {
                continue;
            }
            int run = parseInt(row.size() > Col.RUN ? row.get(Col.RUN) : null, 0);
            String commander;
            if (row.size() > Col.COMMANDER) {
                commander = str(row.get(Col.COMMANDER));
            } else if (row.size() > Col.BODY) {
                commander = str(row.get(Col.BODY));
            } else {
                commander = "";
            }
            Instant ts = row.size() > Col.TIMESTAMP ? parseTimestampCell(row.get(Col.TIMESTAMP)) : null;
            dataRows.add(new DataRow(i, run, commander, ts, row));
        }

        if (dataRows.isEmpty()) {
            return new int[] {0, 0};
        }

        Map<GroupKey, List<DataRow>> groups = new HashMap<>();
        for (DataRow r : dataRows) {
            GroupKey key = new GroupKey(r.oldRun, r.commander);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }

        List<Group> groupList = new ArrayList<>();
        for (Map.Entry<GroupKey, List<DataRow>> e : groups.entrySet()) {
            Instant earliest = null;
            for (DataRow r : e.getValue()) {
                if (r.timestamp == null) {
                    continue;
                }
                if (earliest == null || r.timestamp.isBefore(earliest)) {
                    earliest = r.timestamp;
                }
            }
            groupList.add(new Group(e.getKey(), e.getValue(), earliest));
        }

        groupList.sort(Comparator
            .comparing((Group g) -> g.earliest, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(g -> g.key.oldRun)
            .thenComparing(g -> g.key.commander, String.CASE_INSENSITIVE_ORDER));

        for (Group g : groupList) {
            g.rows.sort(Comparator
                .comparing((DataRow r) -> r.timestamp, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(r -> r.originalIndex));
        }

        int nextRun = 1;
        List<List<Object>> newDataRows = new ArrayList<>();
        for (Group g : groupList) {
            int newRun = nextRun++;
            for (DataRow r : g.rows) {
                while (r.cells.size() <= Col.RUN) {
                    r.cells.add("");
                }
                r.cells.set(Col.RUN, newRun);
                newDataRows.add(r.cells);
            }
        }

        List<List<Object>> updated = new ArrayList<>();
        updated.add(header);
        updated.addAll(newDataRows);
        // Blank rows were skipped, so pad with empty rows: the update only overwrites the cells it is given, and
        // without this the last rows of the old layout would be left behind as duplicates at the bottom.
        while (updated.size() < values.size()) {
            List<Object> blank = new ArrayList<>();
            for (int c = 0; c < Col.WIDTH_WITH_COMMENTS; c++) {
                blank.add("");
            }
            updated.add(blank);
        }
        serialDateCellsToWritableText(updated);

        ValueRange body = new ValueRange().setValues(updated);
        sheets.spreadsheets().values()
            .update(spreadsheetId, rangeA1PForSheetTitle(sheetTitle), body)
            .setValueInputOption(VALUE_INPUT_OPTION_USER_ENTERED)
            .execute();

        return new int[] {groupList.size(), newDataRows.size()};
    }

    private static String str(Object o) {
        return o != null ? o.toString().trim() : "";
    }

    /** True for a missing row or one whose cells are all empty (rows are padded to full width on read). */
    static boolean isAllBlankRow(List<Object> row) {
        if (row == null) {
            return true;
        }
        for (Object o : row) {
            if (!str(o).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /** Blank, whitespace-only, or legacy "-" placeholder from older writes — treat as no location. */
    static boolean isBlankSheetCell(String s) {
        return ProspectorRowMergeRules.isBlankCell(s);
    }

    static String normSheetCell(String s) {
        return isBlankSheetCell(s) ? "" : s.trim();
    }

    /**
     * Normalizes run/asteroid/material/commander identity for upsert matching. Must stay aligned with
     * {@link LocalCsvBackend} UpsertKey (case-insensitive after blank/dash collapse) so Sheets and CSV never disagree
     * on whether two rows are the same logical key.
     */
    static String normUpsertIdentityPart(String s) {
        return ProspectorRowMergeRules.normIdentityPart(s);
    }

    /**
     * When upserting a row, incoming cargo-driven updates often have no core type; keep a previously written Core
     * cell instead of replacing it with {@code "-"}. Delegates to {@link ProspectorRowMergeRules#mergeCore} so the
     * CSV and Sheets backends produce identical results.
     */
    static String mergeProspectorCoreForUpsert(String incomingCore, String existingCoreCell) {
        return ProspectorRowMergeRules.mergeCore(incomingCore, existingCoreCell);
    }

    /** Like {@link #mergeProspectorCoreForUpsert} but column Q stays blank instead of {@code "-"}. */
    static String mergeProspectorCommentsForUpsert(String incomingComments, String existingCell) {
        return ProspectorRowMergeRules.mergeComments(incomingComments, existingCell);
    }

    /**
     * Duds are counted per asteroid attempt until first mined row. Preserve an existing non-zero value when a later
     * update for the same row arrives with zero.
     */
    static int mergeProspectorDudsForUpsert(int incomingDuds, int existingDuds) {
        return ProspectorRowMergeRules.mergeDuds(incomingDuds, existingDuds);
    }

    /**
     * Row identity for prospector upserts is (run, asteroid, material, commander) only — not system/body.
     * Location columns are display data; journal system/body changes must never skip an upsert and append a duplicate row.
     */
    @SuppressWarnings("unused")
    static boolean locationsCompatibleForUpsert(String incSys, String incBody, String existingSys, String existingBody) {
        return true;
    }

    private static boolean upsertCoreKeyMatches(List<Object> row, int run, String asteroid, String material, String commander) {
        if (row == null || row.size() < 4) {
            return false;
        }
        int existingRun = parseInt(row.get(Col.RUN), 0);
        String existingAsteroid = str(row.get(Col.ASTEROID));
        String existingMaterial = row.size() > Col.MATERIAL ? str(row.get(Col.MATERIAL)) : "";
        String existingCommander = row.size() > Col.COMMANDER ? str(row.get(Col.COMMANDER)) : "";
        return existingRun == run
            && normUpsertIdentityPart(existingAsteroid).equals(normUpsertIdentityPart(asteroid))
            && normUpsertIdentityPart(existingMaterial).equals(normUpsertIdentityPart(material))
            && normUpsertIdentityPart(existingCommander).equals(normUpsertIdentityPart(commander));
    }

    /**
     * Find a data row (index into {@code values}) to upsert, or -1. When incoming system/body are blank,
     * prefers matches with a populated location. Among multiple rows matching the core key, prefer the most recent by
     * timestamp (column C), then the last row index.
     */
    static int findProspectorUpsertRowIndex(List<List<Object>> values, int run, String asteroid, String material,
            String commander, String incSystem, String incBody) {
        if (values == null || values.size() <= 1) {
            return -1;
        }
        String nis = normSheetCell(incSystem);
        String nib = normSheetCell(incBody);
        boolean incLocBlank = nis.isEmpty() && nib.isEmpty();

        if (incLocBlank) {
            int best = -1;
            for (int i = 1; i < values.size(); i++) {
                List<Object> row = values.get(i);
                if (row == null) {
                    continue;
                }
                if (!upsertCoreKeyMatches(row, run, asteroid, material, commander)) {
                    continue;
                }
                String es = row.size() > Col.SYSTEM ? str(row.get(Col.SYSTEM)) : "";
                String eb = row.size() > Col.BODY ? str(row.get(Col.BODY)) : "";
                if (!locationsCompatibleForUpsert(incSystem, incBody, es, eb)) {
                    continue;
                }
                if (!normSheetCell(es).isEmpty() || !normSheetCell(eb).isEmpty()) {
                    best = pickPreferredUpsertRow(values, best, i);
                }
            }
            if (best >= 0) {
                return best;
            }
        }
        int best = -1;
        for (int i = 1; i < values.size(); i++) {
            List<Object> row = values.get(i);
            if (row == null) {
                continue;
            }
            if (!upsertCoreKeyMatches(row, run, asteroid, material, commander)) {
                continue;
            }
            String es = row.size() > Col.SYSTEM ? str(row.get(Col.SYSTEM)) : "";
            String eb = row.size() > Col.BODY ? str(row.get(Col.BODY)) : "";
            if (locationsCompatibleForUpsert(incSystem, incBody, es, eb)) {
                best = pickPreferredUpsertRow(values, best, i);
            }
        }
        return best;
    }

    private static int pickPreferredUpsertRow(List<List<Object>> values, int currentBestIdx, int candidateIdx) {
        if (candidateIdx < 0) {
            return currentBestIdx;
        }
        if (currentBestIdx < 0) {
            return candidateIdx;
        }
        List<Object> best = currentBestIdx < values.size() ? values.get(currentBestIdx) : null;
        List<Object> cand = candidateIdx < values.size() ? values.get(candidateIdx) : null;
        Instant bestTs = (best != null && best.size() > Col.TIMESTAMP) ? parseTimestampCell(best.get(Col.TIMESTAMP)) : null;
        Instant candTs = (cand != null && cand.size() > Col.TIMESTAMP) ? parseTimestampCell(cand.get(Col.TIMESTAMP)) : null;
        if (bestTs == null && candTs != null) {
            return candidateIdx;
        }
        if (bestTs != null && candTs != null && candTs.isAfter(bestTs)) {
            return candidateIdx;
        }
        if (bestTs != null && candTs == null) {
            return currentBestIdx;
        }
        return candidateIdx > currentBestIdx ? candidateIdx : currentBestIdx;
    }

    /**
     * Keep rows stable and human-scannable in Sheets: same commander/run rows stay together and asteroid letters
     * sort A, B, ... Z, AA, AB so a late append for asteroid A does not appear far below newer asteroids.
     */
    static void sortProspectorDataRowsInPlace(List<List<Object>> values) {
        if (values == null || values.size() <= 2) {
            return;
        }
        List<Object> header = values.get(0);
        List<List<Object>> data = new ArrayList<>(values.subList(1, values.size()));
        data.sort(Comparator
                .comparingInt((List<Object> row) -> parseInt(row != null && row.size() > Col.RUN ? row.get(Col.RUN) : null, Integer.MAX_VALUE))
                .thenComparing((List<Object> row) -> str(row != null && row.size() > Col.COMMANDER ? row.get(Col.COMMANDER) : ""), String.CASE_INSENSITIVE_ORDER)
                .thenComparingInt(row -> asteroidIdSortIndex(row != null && row.size() > Col.ASTEROID ? str(row.get(Col.ASTEROID)) : ""))
                .thenComparing((List<Object> row) -> {
                    Instant ts = row != null && row.size() > Col.TIMESTAMP ? parseTimestampCell(row.get(Col.TIMESTAMP)) : null;
                    return ts != null ? ts : Instant.EPOCH;
                })
                .thenComparing((List<Object> row) -> str(row != null && row.size() > Col.MATERIAL ? row.get(Col.MATERIAL) : ""), String.CASE_INSENSITIVE_ORDER));
        values.clear();
        values.add(header);
        values.addAll(data);
    }

    static int asteroidIdSortIndex(String asteroidId) {
        return ProspectorRowMergeRules.asteroidIdSortIndex(asteroidId);
    }

    private static int parseInt(Object o, int def) {
        if (o == null) return def;
        if (o instanceof Number) return ((Number) o).intValue();
        try {
            return Integer.parseInt(o.toString().trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static void ensureRowSize(List<Object> row, int size) {
        while (row.size() < size) {
            row.add("");
        }
    }

    public ProspectorWriteResult updateRunEndTimeResult(String commander, int run, Instant endTime) {
        if (endTime == null) {
            return ProspectorWriteResult.ok();
        }
        if (spreadsheetId.isEmpty()) {
            return missingSpreadsheetUrlFailure();
        }
        String sheetTitle = MiningSheetTitles.sheetTitleForCommander(commander);
        try {
            Sheets sheets = createSheetsService();
            if (sheets == null) {
                return authFailure();
            }
            ValueRange response = sheets.spreadsheets().values()
                .get(spreadsheetId, rangeA1PForSheetTitle(sheetTitle))
                .setValueRenderOption(VALUE_RENDER_FOR_REWRITE)
                .setDateTimeRenderOption(DATE_TIME_RENDER_SERIAL)
                .execute();
            List<List<Object>> values = response.getValues();
            if (values == null || values.size() < 2) {
                return ProspectorWriteResult.ok();
            }
            normalizeProspectorSheetValuesInPlace(values);
            ZoneId zone = ZoneId.systemDefault();
            DateTimeFormatter fmt = SHEET_DATE_TIME_WRITE_FORMAT;
            String endStr = endTime.atZone(zone).format(fmt);
            String cmdr = commander != null ? commander : "";
            int rowIndex = ProspectorMiningLogPolicy.findDataRowIndexForCanonicalRunEnd(values, run, cmdr);
            if (rowIndex >= 0) {
                List<Object> row = values.get(rowIndex);
                ensureRowSize(row, 17);
                row.set(sheetRunEndColumnIndex(row), endStr);
                serialDateCellsToWritableText(values);
                ValueRange bodyRange = new ValueRange().setValues(values);
                sheets.spreadsheets().values()
                        .update(spreadsheetId, rangeA1PForSheetTitle(sheetTitle), bodyRange)
                        .setValueInputOption(VALUE_INPUT_OPTION_USER_ENTERED)
                        .execute();
            }
            return ProspectorWriteResult.ok();
        } catch (Exception e) {
            if (sheetErrorSuggestsMissingWorksheet(e.getMessage())) {
                forgetEnsuredSheetWithHeader(spreadsheetId, sheetTitle);
            }
            return ProspectorWriteResult.failure(truncateMsg(e.getMessage()), e);
        }
    }

    @Override
    public void updateRunEndTime(String commander, int run, Instant endTime) {
        updateRunEndTimeResult(commander, run, endTime);
    }

    @Override
    public String displayName() {
        return "Google Sheets";
    }

    @Override
    public boolean prefersDebouncedRefresh() {
        return true;
    }

    /**
     * Renumber rows in memory (header + data), same rules as {@link #renumberOneSheet}.
     */
    List<List<Object>> renumberSheetValuesInMemory(List<List<Object>> values) {
        if (values == null || values.size() <= 1) {
            return values;
        }
        normalizeProspectorSheetValuesInPlace(values);
        List<Object> header = values.get(0);
        List<DataRow> dataRows = new ArrayList<>();
        for (int i = 1; i < values.size(); i++) {
            List<Object> row = values.get(i);
            if (isAllBlankRow(row)) {
                continue;
            }
            int run = parseInt(row.size() > Col.RUN ? row.get(Col.RUN) : null, 0);
            String commander;
            if (row.size() > Col.COMMANDER) {
                commander = str(row.get(Col.COMMANDER));
            } else if (row.size() > Col.BODY) {
                commander = str(row.get(Col.BODY));
            } else {
                commander = "";
            }
            Instant ts = row.size() > Col.TIMESTAMP ? parseTimestampCell(row.get(Col.TIMESTAMP)) : null;
            dataRows.add(new DataRow(i, run, commander, ts, row));
        }
        if (dataRows.isEmpty()) {
            return values;
        }
        Map<GroupKey, List<DataRow>> groups = new HashMap<>();
        for (DataRow r : dataRows) {
            GroupKey key = new GroupKey(r.oldRun, r.commander);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }
        List<Group> groupList = new ArrayList<>();
        for (Map.Entry<GroupKey, List<DataRow>> e : groups.entrySet()) {
            Instant earliest = null;
            for (DataRow r : e.getValue()) {
                if (r.timestamp == null) {
                    continue;
                }
                if (earliest == null || r.timestamp.isBefore(earliest)) {
                    earliest = r.timestamp;
                }
            }
            groupList.add(new Group(e.getKey(), e.getValue(), earliest));
        }
        groupList.sort(Comparator
            .comparing((Group g) -> g.earliest, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(g -> g.key.oldRun)
            .thenComparing(g -> g.key.commander, String.CASE_INSENSITIVE_ORDER));
        for (Group g : groupList) {
            g.rows.sort(Comparator
                .comparing((DataRow r) -> r.timestamp, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(r -> r.originalIndex));
        }
        int nextRun = 1;
        List<List<Object>> newDataRows = new ArrayList<>();
        for (Group g : groupList) {
            int newRun = nextRun++;
            for (DataRow r : g.rows) {
                while (r.cells.size() <= Col.RUN) {
                    r.cells.add("");
                }
                r.cells.set(Col.RUN, newRun);
                newDataRows.add(r.cells);
            }
        }
        List<List<Object>> updated = new ArrayList<>();
        updated.add(header);
        updated.addAll(newDataRows);
        return updated;
    }

    /**
     * Split legacy (first) sheet rows by commander into per-commander worksheets and renumber 1..n per sheet.
     */
    public ProspectorWriteResult migrateLegacySheetToCommanderTabs() {
        if (spreadsheetId.isEmpty()) {
            return ProspectorWriteResult.failure("No spreadsheet ID");
        }
        try {
            Sheets sheets = createSheetsService();
            if (sheets == null) {
                return authFailure();
            }
            Spreadsheet spr = sheets.spreadsheets().get(spreadsheetId).execute();
            List<Sheet> sheetList = spr.getSheets();
            if (sheetList == null || sheetList.isEmpty()) {
                OverlayPreferences.setMiningGoogleSheetsLayoutVersion(LAYOUT_VERSION_PER_COMMANDER);
                return ProspectorWriteResult.ok();
            }
            String legacyTitle = sheetList.get(0).getProperties().getTitle();
            if (legacyTitle == null) {
                legacyTitle = "Sheet1";
            }
            ValueRange vr = sheets.spreadsheets().values()
                .get(spreadsheetId, rangeA1PForSheetTitle(legacyTitle))
                .execute();
            List<List<Object>> values = vr.getValues();
            if (legacySheetIsEmptyOrHeaderOnly(values)) {
                OverlayPreferences.setMiningGoogleSheetsLayoutVersion(LAYOUT_VERSION_PER_COMMANDER);
                return ProspectorWriteResult.ok();
            }
            if (legacySheetIsMigrationNoteOnly(values)) {
                OverlayPreferences.setMiningGoogleSheetsLayoutVersion(LAYOUT_VERSION_PER_COMMANDER);
                return ProspectorWriteResult.ok();
            }
            normalizeProspectorSheetValuesInPlace(values);
            Set<String> usedTitles = new HashSet<>();
            for (Sheet sh : sheetList) {
                SheetProperties p = sh.getProperties();
                if (p != null && p.getTitle() != null) {
                    usedTitles.add(p.getTitle());
                }
            }
            Map<String, List<List<Object>>> byCmdr = new LinkedHashMap<>();
            for (int i = 1; i < values.size(); i++) {
                List<Object> row = values.get(i);
                if (row == null || row.isEmpty()) {
                    continue;
                }
                String cmdr;
                if (row.size() > Col.COMMANDER) {
                    cmdr = str(row.get(Col.COMMANDER));
                } else if (row.size() > Col.BODY) {
                    cmdr = str(row.get(Col.BODY));
                } else {
                    cmdr = "-";
                }
                if (cmdr.isBlank()) {
                    cmdr = "-";
                }
                List<Object> migrated = new ArrayList<>(row);
                byCmdr.computeIfAbsent(cmdr, k -> new ArrayList<>()).add(migrated);
            }
            if (byCmdr.isEmpty()) {
                OverlayPreferences.setMiningGoogleSheetsLayoutVersion(LAYOUT_VERSION_PER_COMMANDER);
                return ProspectorWriteResult.ok();
            }
            for (Map.Entry<String, List<List<Object>>> e : byCmdr.entrySet()) {
                List<List<Object>> sheetGrid = new ArrayList<>();
                sheetGrid.add(headerRow17());
                sheetGrid.addAll(e.getValue());
                List<List<Object>> renumbered = renumberSheetValuesInMemory(sheetGrid);
                String wantTitle = MiningSheetTitles.sheetTitleForCommander(e.getKey());
                String unique = MiningSheetTitles.uniqueTitle(wantTitle, usedTitles);
                usedTitles.add(unique);
                ensureSheetWithHeader(sheets, unique);
                ValueRange body = new ValueRange().setValues(renumbered);
                sheets.spreadsheets().values()
                    .update(spreadsheetId, rangeA1PForSheetTitle(unique), body)
                    .setValueInputOption(VALUE_INPUT_OPTION_USER_ENTERED)
                    .execute();
            }
            List<List<Object>> cleared = new ArrayList<>();
            cleared.add(headerRow17());
            List<Object> noteRow = new ArrayList<>();
            for (int c = 0; c < 17; c++) {
                noteRow.add(c == 0 ? ("Migrated to per-commander tabs — " + LocalDate.now()) : "");
            }
            cleared.add(noteRow);
            sheets.spreadsheets().values()
                .update(spreadsheetId, rangeA1PForSheetTitle(legacyTitle), new ValueRange().setValues(cleared))
                .setValueInputOption(VALUE_INPUT_OPTION_USER_ENTERED)
                .execute();
            OverlayPreferences.setMiningGoogleSheetsLayoutVersion(LAYOUT_VERSION_PER_COMMANDER);
            return ProspectorWriteResult.ok();
        } catch (Exception e) {
            return ProspectorWriteResult.failure(truncateMsg(e.getMessage()), e);
        }
    }

    /**
     * First launch: migrate legacy mixed sheet to per-commander tabs when layout version is still 0.
     */
    public static void scheduleFirstLaunchMigration(OverlayFrame frame) {
        if (org.dce.ed.EdoTestFlags.isolateUi()) {
            return;
        }
        if (!shouldRunFirstLaunchMiningSheetMigration()) {
            return;
        }
        String url = OverlayPreferences.getMiningGoogleSheetsUrl();
        SwingWorker<Void, Void> worker = new SwingWorker<>() {
            private ProspectorWriteResult result;

            @Override
            protected Void doInBackground() {
                GoogleSheetsBackend backend = new GoogleSheetsBackend(url);
                result = backend.migrateLegacySheetToCommanderTabs();
                return null;
            }

            @Override
            protected void done() {
                if (result != null && result.isOk()) {
                    OverlayPreferences.setMiningGoogleSheetsLayoutVersion(LAYOUT_VERSION_PER_COMMANDER);
                    if (frame != null) {
                        frame.clearMiningSheetsStatusError();
                    }
                } else if (frame != null && result != null) {
                    frame.setMiningSheetsStatusError("Mining sheet migration: " + result.getMessage());
                }
            }
        };
        worker.execute();
    }

    private static double parseDouble(Object o, double def) {
        if (o == null) return def;
        if (o instanceof Number) return ((Number) o).doubleValue();
        try {
            return Double.parseDouble(o.toString().trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static Instant parseTimestamp(String s) {
        if (s == null || s.isBlank()) return null;
        s = s.trim();
        try {
            return java.time.Instant.parse(s);
        } catch (Exception ignored) {
        }
        for (DateTimeFormatter fmt : TIMESTAMP_PARSERS) {
            try {
                return java.time.LocalDateTime.parse(s, fmt).atZone(ZoneId.systemDefault()).toInstant();
            } catch (DateTimeParseException ignored) {
            }
        }
        return null;
    }

    /**
     * Parse a sheet cell that may be a formatted string, ISO text, Unix epoch number, or Sheets serial date.
     * Package-private for tests in {@code org.dce.ed.mining}.
     */
    static Instant parseTimestampCell(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return instantFromNumericTimestamp(n.doubleValue());
        }
        return parseTimestamp(str(o));
    }

    /**
     * Interpret numeric cells from Google Sheets API: serial dates (~25k–60k), Unix seconds, or milliseconds.
     */
    private static Instant instantFromNumericTimestamp(double n) {
        if (Double.isNaN(n) || !Double.isFinite(n)) {
            return null;
        }
        // Milliseconds since epoch (e.g. 1.71e12)
        if (n >= 1e11) {
            return Instant.ofEpochMilli((long) n);
        }
        // Seconds since epoch
        if (n >= 1e9 && n < 1e11) {
            return Instant.ofEpochSecond((long) n);
        }
        // Google Sheets / Excel serial: days since 1899-12-30 (UTC), optional fractional day
        if (n > 20_000 && n < 80_000) {
            return sheetsSerialDateToInstant(n);
        }
        return null;
    }

    private static Instant sheetsSerialDateToInstant(double serial) {
        long wholeDays = (long) Math.floor(serial);
        double frac = serial - wholeDays;
        LocalDate base = LocalDate.of(1899, 12, 30);
        // Round to the millisecond: the double cannot carry nanoseconds, and Sheets stores no finer than that.
        long millis = Math.round(frac * 86_400_000d);
        // Serial dates are wall-clock time; we write local wall-clock time, so read it back in the same zone.
        return base.plusDays(wholeDays).atStartOfDay().plusNanos(millis * 1_000_000L)
                .atZone(ZoneId.systemDefault()).toInstant();
    }

    private static LocalDateTime sheetsSerialDateToLocalDateTime(double serial) {
        long wholeDays = (long) Math.floor(serial);
        double frac = serial - wholeDays;
        long seconds = Math.round(frac * 86_400d);
        return LocalDate.of(1899, 12, 30).plusDays(wholeDays).atStartOfDay().plusSeconds(seconds);
    }

    /**
     * Rows read with {@link #DATE_TIME_RENDER_SERIAL} hold date cells as numbers. Writing a bare number back would
     * show as a number wherever the sort moved it onto a cell without date formatting, so the Timestamp / Start /
     * End columns are written back as ISO text, which USER_ENTERED turns into a date in any locale.
     */
    static void serialDateCellsToWritableText(List<List<Object>> values) {
        if (values == null) {
            return;
        }
        for (int i = 1; i < values.size(); i++) {
            List<Object> row = values.get(i);
            if (row == null) {
                continue;
            }
            for (int c : new int[] {Col.TIMESTAMP, Col.START, Col.END}) {
                if (c < row.size() && row.get(c) instanceof Number n) {
                    double d = n.doubleValue();
                    if (d > 20_000 && d < 80_000) {
                        row.set(c, sheetsSerialDateToLocalDateTime(d).format(SHEET_DATE_TIME_WRITE_FORMAT));
                    }
                }
            }
        }
    }

    /**
     * Encodes system and body for {@link ProspectorLogRow#getFullBodyName()} so {@link #splitSystemAndBody} can
     * recover columns: when the body is empty, uses {@code system + " >"} (not raw system) so the name is not
     * mistaken for a body-only value.
     */
    public static String buildFullBodyNameForProspectorRow(String system, String body) {
        String sys = system != null ? system.trim() : "";
        String b = body != null ? body.trim() : "";
        if (sys.isEmpty() && b.isEmpty()) {
            return "";
        }
        if (sys.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return sys + " >";
        }
        return sys + " > " + b;
    }

    /**
     * Split a combined \"system > body\" string into [system, body], with ring / duplicate-prefix cleanup.
     * Public for {@link org.dce.ed.MiningTabPanel} table display (same rules as sheet columns).
     */
    public static String[] splitSystemAndBody(String fullBodyName) {
        String system = "";
        String body = "";
        if (fullBodyName == null) {
            return new String[] {"", ""};
        }
        String s = fullBodyName.trim();
        if (s.isEmpty()) {
            return new String[] {"", ""};
        }
        int idx = s.indexOf(" > ");
        if (idx >= 0) {
            system = s.substring(0, idx).trim();
            body = s.substring(idx + 3).trim();
        } else {
            int idx2 = s.indexOf(" >");
            if (idx2 >= 0) {
                system = s.substring(0, idx2).trim();
                body = s.substring(idx2 + 2).trim();
            } else {
                body = s;
            }
        }
        // If the body repeats the full system name, strip it only when followed by a space and the system
        // name is long enough to avoid treating \"1\" as a prefix of \"1 B Ring\" (which would yield \"B\").
        if (system.length() >= 3 && body.startsWith(system + " ")) {
            body = body.substring(system.length() + 1).trim();
        }
        body = stripEliteAbRingSuffix(body);
        return new String[] {system, body};
    }

    /** Removes trailing Elite {@code A Ring} / {@code B Ring} from the body fragment (inner vs outer belt). */
    static String stripEliteAbRingSuffix(String body) {
        if (body == null || body.isEmpty()) {
            return "";
        }
        return ELITE_AB_RING_SUFFIX.matcher(body.trim()).replaceFirst("").trim();
    }

    private static String buildFullBodyName(String system, String body) {
        return buildFullBodyNameForProspectorRow(system, body);
    }

    // Helper types for renumbering/sorting
    private static final class DataRow {
        final int originalIndex;
        final int oldRun;
        final String commander;
        final Instant timestamp;
        final List<Object> cells;

        DataRow(int originalIndex, int oldRun, String commander, Instant timestamp, List<Object> cells) {
            this.originalIndex = originalIndex;
            this.oldRun = oldRun;
            this.commander = commander != null ? commander : "";
            this.timestamp = timestamp;
            this.cells = new ArrayList<>(cells);
        }
    }

    private static final class GroupKey {
        final int oldRun;
        final String commander;

        GroupKey(int oldRun, String commander) {
            this.oldRun = oldRun;
            this.commander = commander != null ? commander : "";
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof GroupKey)) return false;
            GroupKey other = (GroupKey) o;
            return oldRun == other.oldRun && java.util.Objects.equals(commander, other.commander);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(oldRun, commander);
        }
    }

    private static final class Group {
        final GroupKey key;
        final List<DataRow> rows;
        final Instant earliest;

        Group(GroupKey key, List<DataRow> rows, Instant earliest) {
            this.key = key;
            this.rows = rows;
            this.earliest = earliest;
        }
    }
}
