package org.dce.ed;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.dce.ed.binds.EliteControls;
import org.dce.ed.binds.EliteControls.Control;
import org.dce.ed.engineering.MaterialTradeExecutor;
import org.dce.ed.exobiology.scan.GenusScanService;

/** Looks for the things in a commander's own setup that would stop RockHound's features from working. */
final class SetupGuideChecks {

    enum State {
        /** Something the commander uses does not work until this is done. */
        FIX,
        /** Works, but could do more. */
        OPTIONAL,
        OK
    }

    /** One line of the guide; {@code steps} say what to do about it, and are empty when it is fine. */
    record Item(State state, String title, String text, List<String> steps) {
    }

    /**
     * What the checks are about. {@code fullScreen} is Elite's own number (1 is exclusive), or -1 when unknown;
     * {@code menus} and {@code ship} hold the usable controls; {@code combat} the commands with a button on show.
     */
    record Facts(boolean journals, int fullScreen, boolean bindingsKnown, Map<String, Control> menus,
            Map<String, Control> ship, boolean trading, boolean exobiology, boolean scanOn, boolean secondaryFire,
            List<CombatTabCommands.Command> combat) {
    }

    private static final Pattern FULL_SCREEN = Pattern.compile("<FullScreen>\\s*(\\d+)\\s*</FullScreen>");

    private SetupGuideChecks() {
    }

    static Facts look() {
        boolean secondary = OverlayPreferences.isGenusScanSecondaryFire();
        List<CombatTabCommands.Command> combat = new ArrayList<>();
        if (OverlayPreferences.isOverlayTabCombatVisible()) {
            if (OverlayPreferences.isCombatTabTargetingSectionVisible()) {
                combat.addAll(CombatTabCommands.TARGETING);
            }
            if (OverlayPreferences.isCombatTabFighterSectionVisible()) {
                combat.addAll(CombatTabCommands.FIGHTER);
            }
            combat.removeIf(c -> !OverlayPreferences.isCombatTabCommandVisible(c.bindName()));
        }
        List<String> ship = Stream.concat(GenusScanService.CONTROLS.stream(),
                combat.stream().map(CombatTabCommands.Command::bindName)).toList();
        return new Facts(OverlayPreferences.isJournalDirectoryAvailable(EliteDangerousOverlay.clientKey),
                fullScreen(System.getenv("LOCALAPPDATA")), EliteControls.canReadBindings(),
                EliteControls.findAllGeneral(MaterialTradeExecutor.menuControls()), EliteControls.findAll(ship),
                OverlayPreferences.isOverlayTabEngineeringVisible(), OverlayPreferences.isOverlayTabBiologyVisible(),
                OverlayPreferences.isGenusScanEnabled(), secondary, List.copyOf(combat));
    }

    static int fullScreen(String localAppData) {
        try {
            Matcher m = FULL_SCREEN.matcher(Files.readString(Path.of(localAppData, "Frontier Developments",
                    "Elite Dangerous", "Options", "Graphics", "DisplaySettings.xml"), StandardCharsets.UTF_8));
            return m.find() ? Integer.parseInt(m.group(1)) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /** What needs doing first, then what could be better, then what is fine. */
    static List<Item> check(Facts f) {
        List<Item> out = new ArrayList<>();
        out.add(f.journals() ? ok("Elite's game files found")
                : new Item(State.FIX, "Elite's game files were not found",
                        "Without them RockHound cannot follow what you do in the game.",
                        List.of("Start Elite once if you have not played on this computer yet.",
                                "If you moved the folder: in RockHound, open Preferences > Logging and choose it.")));
        if (f.fullScreen() == 1) {
            out.add(new Item(State.FIX, "Elite covers RockHound",
                    "Elite runs in fullscreen, which hides every other window.",
                    List.of("In Elite, open Options > Graphics > Display.", "Set Fullscreen to Borderless, and apply.")));
        } else if (f.fullScreen() >= 0) {
            out.add(ok("RockHound can show on top of Elite"));
        }
        if (!f.bindingsKnown()) {
            if (f.trading() || f.exobiology() || !f.combat().isEmpty()) {
                out.add(new Item(State.OPTIONAL, "Your keys have not been checked yet",
                        "Some features press your keys in Elite for you.",
                        List.of("Start Elite and leave this guide open. It checks your keys by itself.")));
            }
        } else {
            if (f.trading()) {
                out.add(trading(f));
            }
            if (f.exobiology()) {
                out.add(scan(f));
            }
            if (!f.combat().isEmpty()) {
                out.add(combat(f));
            }
        }
        out.sort(java.util.Comparator.comparing(Item::state));
        return out;
    }

    private static Item trading(Facts f) {
        List<String> missing = MaterialTradeExecutor.missingMenuKeys(f.menus());
        return missing.isEmpty() ? ok("Automatic material trading")
                : new Item(State.FIX, "Automatic material trading needs keys",
                        "RockHound trades by pressing your menu keys.",
                        List.of("In Elite, open Options > Controls > General controls > Interface mode.",
                                "Give a keyboard key to: " + String.join(", ", missing) + "."));
    }

    private static Item scan(Facts f) {
        List<String> steps = new ArrayList<>();
        String missing = GenusScanService.missingControl(f.ship(), f.secondaryFire());
        boolean fire = f.ship().containsKey(f.secondaryFire() ? "SecondaryFire" : "PrimaryFire");
        boolean next = f.ship().containsKey("ExplorationSAANextGenus")
                || f.ship().containsKey("ExplorationSAAPreviousGenus");
        if (!fire) {
            steps.add("In Elite, open Options > Controls > Ship controls > Weapons, and give "
                    + (f.secondaryFire() ? "Secondary" : "Primary") + " fire a spare key or mouse button.");
        }
        if (!next) {
            steps.add("In Elite, open Options > Controls > Ship controls, find the surface scanner's section, and give "
                    + "the next genus filter a key, such as E.");
        }
        if (missing != null && f.scanOn()) {
            return new Item(State.FIX, "The planet scan needs keys",
                    "On arrival it steps through the surface scanner's colours for the ExoBio map.", steps);
        }
        if (!f.scanOn()) {
            steps.add("In RockHound, open Preferences > Exobiology, tick \"Scan genus maps on arrival at a mapped "
                    + "planet\", and set the scanner's fire group.");
            return new Item(State.OPTIONAL, "The planet scan is off",
                    "It maps where each genus grows, and points you to the nearest patch once you land.", steps);
        }
        return f.ship().containsKey("ExplorationSAAExitThirdPerson") ? ok("Planet scan")
                : new Item(State.OPTIONAL, "The planet scan cannot close the scanner for you",
                        "It works, but you close the scanner yourself afterwards.",
                        List.of("In Elite, open Options > Controls > Ship controls, find the surface scanner's section, "
                                + "and give the control that exits it a key, such as Backspace."));
    }

    private static Item combat(Facts f) {
        List<String> missing = f.combat().stream().filter(c -> !f.ship().containsKey(c.bindName()))
                .map(CombatTabCommands.Command::label).toList();
        return missing.isEmpty() ? ok("Combat tab buttons")
                : new Item(State.OPTIONAL, "Some Combat tab buttons are greyed out",
                        "They have no key in Elite: " + String.join(", ", missing) + ".",
                        List.of("To use one, open Options > Controls > Ship controls in Elite and give it a key under "
                                + "Targeting or Fighter orders.",
                                "To hide the ones you do not want, open Preferences > Combat in RockHound."));
    }

    private static Item ok(String title) {
        return new Item(State.OK, title, "", List.of());
    }
}
