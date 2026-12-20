package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import javax.swing.JButton;
import javax.swing.JPanel;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonParser;

class StoredShipsTrackerTest {

    private final StoredShipsTracker ships = new StoredShipsTracker();

    private void journal(String... lines) {
        for (String line : lines) {
            ships.observe(JsonParser.parseString(line).getAsJsonObject());
        }
    }

    private List<String> offered() {
        return ships.choices().stream().map(PickItem::label).toList();
    }

    private static final String DOCKED = "{\"event\":\"Docked\",\"MarketID\":3714348544}";
    private static final String STORED = """
            {"event":"StoredShips","MarketID":3714348544,"ShipsHere":[
            {"ShipID":4,"ShipType":"type9","ShipType_Localised":"Type-9 Heavy"},
            {"ShipID":7,"ShipType":"anaconda","Name":"Exception Handler"},
            {"ShipID":19,"ShipType":"panthermkii","ShipType_Localised":"Panther Clipper Mk II"}],
            "ShipsRemote":[{"ShipID":3,"ShipType":"Vulture","Name":"","ShipMarketID":99},
            {"ShipID":2,"ShipType":"SideWinder","InTransit":true}]}""";

    @Test
    void listsTheShipsStoredWhereDocked() {
        journal(STORED);
        assertEquals(List.of(), offered());
        journal(DOCKED);
        assertEquals(List.of("Anaconda (Exception Handler)", "Panther Clipper Mk II", "Type-9 Heavy"), offered());
        assertEquals("Anaconda", ships.choices().get(0).value());
        journal("{\"event\":\"Undocked\"}");
        assertEquals(List.of(), offered());
        journal("{\"event\":\"Docked\",\"MarketID\":99}");
        assertEquals(List.of("Vulture"), offered());
    }

    @Test
    void followsSwapsSalesAndTransfers() {
        journal("{\"event\":\"Loadout\",\"ShipID\":11,\"ShipName\":\"Far\"}", DOCKED, STORED,
                "{\"event\":\"ShipyardSwap\",\"ShipType\":\"panthermkii\",\"ShipID\":19,"
                        + "\"StoreOldShip\":\"Explorer_NX\",\"StoreShipID\":11,\"MarketID\":3714348544}");
        assertEquals(List.of("Anaconda (Exception Handler)", "Caspian Explorer (Far)", "Type-9 Heavy"), offered());
        journal("{\"event\":\"ShipyardSell\",\"SellShipID\":4,\"MarketID\":3714348544}",
                "{\"event\":\"ShipyardTransfer\",\"ShipID\":3,\"MarketID\":3714348544}");
        assertEquals(List.of("Anaconda (Exception Handler)", "Caspian Explorer (Far)"), offered());
        journal("{\"event\":\"Docked\",\"MarketID\":99}");
        assertEquals(List.of(), offered());
    }

    @Test
    void theShipBeingFlownIsNamed_butCannotBePicked() {
        assertEquals(List.of(), ships.currentChoice());
        journal(DOCKED, STORED, "{\"event\":\"Loadout\",\"Ship\":\"type9\",\"ShipID\":40,\"ShipName\":\"\"}");
        assertEquals(List.of(new PickItem("Current: Type-9 Heavy", null, List.of())), ships.currentChoice());
        journal("{\"event\":\"SetUserShipName\",\"ShipID\":40,\"UserShipName\":\"Cow\"}");
        assertEquals("Current: Type-9 Heavy (Cow)", ships.currentChoice().get(0).label());
        onlyStoredShipsAreButtons();
    }

    /** The row for the ship being flown is text, so neither a click nor resting the pointer there starts anything. */
    private void onlyStoredShipsAreButtons() {
        ExecPicker picker = new ExecPicker(new JButton(), s -> { }, () -> false);
        JPanel list = picker.content(new ExecPicker.Choices(ships.currentChoice(), ships.choices(), ""));
        assertEquals(offered(), ExecPicker.buttonsIn(list).stream().map(JButton::getText).toList());
    }

    @Test
    void twoOfOneTypeAreOneRow() {
        journal(DOCKED, "{\"event\":\"StoredShips\",\"MarketID\":3714348544,\"ShipsHere\":["
                + "{\"ShipID\":1,\"ShipType\":\"python\",\"Name\":\"One\"},{\"ShipID\":2,\"ShipType\":\"python\"}]}");
        assertEquals(List.of("Python (2 here)"), offered());
        assertEquals("Python", ships.choices().get(0).value());
    }
}
