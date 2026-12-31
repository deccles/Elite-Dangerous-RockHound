package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;

import org.dce.ed.SetupGuideChecks.Facts;
import org.dce.ed.SetupGuideChecks.Item;
import org.dce.ed.SetupGuideChecks.State;
import org.dce.ed.binds.EliteControls.Control;
import org.dce.ed.binds.EliteControls.Input;
import org.dce.ed.engineering.MaterialTradeExecutor;
import org.dce.ed.exobiology.scan.GenusScanService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SetupGuideTest {

    private static final Control KEY = new Control(List.of(new Input(0x11, false, 0)), "W");
    private static final Control MOUSE = new Control(List.of(new Input(0, false, 1)), "Mouse 1");

    private final Map<String, Control> menus = new HashMap<>();
    private final Map<String, Control> ship = new HashMap<>();
    private boolean journals = true;
    private boolean known = true;
    private boolean scanOn = true;
    private int fullScreen = 2;

    SetupGuideTest() {
        MaterialTradeExecutor.menuControls().forEach(c -> menus.put(c, KEY));
        GenusScanService.CONTROLS.forEach(c -> ship.put(c, KEY));
        CombatTabCommands.TARGETING.forEach(c -> ship.put(c.bindName(), KEY));
    }

    private List<Item> check() {
        return SetupGuideChecks.check(new Facts(journals, fullScreen, known, menus, ship, true, true, scanOn, false,
                CombatTabCommands.TARGETING));
    }

    private Item first(State state) {
        return check().stream().filter(i -> i.state() == state).findFirst().orElseThrow();
    }

    @Test
    void aCompleteSetupHasNothingToDo() {
        assertTrue(check().stream().allMatch(i -> i.state() == State.OK));
        assertTrue(SetupGuide.wantedAtStartup(false, check()));
        assertFalse(SetupGuide.wantedAtStartup(true, check()));
    }

    @Test
    void tradingNeedsKeyboardKeysAndNamesThem() {
        menus.remove("UI_Up");
        menus.put("UI_Select", MOUSE);
        assertTrue(first(State.FIX).steps().get(1).contains("UI Panel Up, UI Panel Select."));
        assertTrue(SetupGuide.wantedAtStartup(true, check()));
    }

    @Test
    void theScanNamesOnlyWhatIsMissing() {
        ship.put("PrimaryFire", MOUSE);
        ship.remove("ExplorationSAANextGenus");
        assertTrue(check().stream().allMatch(i -> i.state() == State.OK), "the previous genus does as well");
        ship.remove("ExplorationSAAPreviousGenus");
        assertEquals(1, first(State.FIX).steps().size());
        ship.remove("PrimaryFire");
        assertEquals(2, first(State.FIX).steps().size());
        scanOn = false;
        assertEquals(3, first(State.OPTIONAL).steps().size(), "with the switch in the preferences");
        assertFalse(SetupGuide.wantedAtStartup(true, check()), "a feature that is off is no reason to interrupt");
    }

    @Test
    void exitKeyAndCombatButtonsAreOptional() {
        ship.remove("ExplorationSAAExitThirdPerson");
        ship.remove("SelectTarget");
        assertEquals(2, check().stream().filter(i -> i.state() == State.OPTIONAL).count());
        assertFalse(SetupGuide.wantedAtStartup(true, check()));
    }

    @Test
    void unknownBindingsAreNotCalledMissing() {
        known = false;
        menus.clear();
        ship.clear();
        assertTrue(check().stream().noneMatch(i -> i.state() == State.FIX));
    }

    @Test
    void fullscreenAndMissingGameFilesComeFirst() {
        journals = false;
        fullScreen = 1;
        assertEquals(State.FIX, check().get(0).state());
        assertEquals(State.FIX, check().get(1).state());
        assertEquals("2 things to fix before you fly", SetupGuide.headline(2));
    }

    @Test
    void readsElitesDisplayMode(@TempDir Path dir) throws Exception {
        assertEquals(-1, SetupGuideChecks.fullScreen(dir.toString()));
        Path f = dir.resolve("Frontier Developments/Elite Dangerous/Options/Graphics/DisplaySettings.xml");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "<DisplayConfig>\n\t<FullScreen>1</FullScreen>\n</DisplayConfig>");
        assertEquals(1, SetupGuideChecks.fullScreen(dir.toString()));
    }

    @Test
    void theTourOpensOnlyWhenAskedForAndAfterTheGuideIsGone() {
        List<String> done = new ArrayList<>();
        JButton tour = SetupGuide.tourButton(() -> done.add("guide closed"), () -> done.add("tour opened"));
        assertTrue(done.isEmpty());
        tour.doClick(0);
        assertEquals(List.of("guide closed", "tour opened"), done);
    }
}
