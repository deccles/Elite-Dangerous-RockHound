package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import javax.swing.JButton;

import org.dce.ed.ui.tabdock.OverlayTabId;
import org.junit.jupiter.api.Test;

class ExecOverlayButtonSupportTest {

    @Test
    void tabButtonsKeepTheConfiguredBindingOrder() {
        ExecBinding firstRoute = bindingForTab("First", OverlayTabId.ROUTE);
        ExecBinding controlOnly = bindingForTab("Control", null);
        ExecBinding secondRoute = bindingForTab("Second", OverlayTabId.ROUTE);

        List<ExecBinding> result = ExecOverlayButtonSupport.bindingsForButtonTab(
                List.of(firstRoute, controlOnly, secondRoute), OverlayTabId.ROUTE);

        assertEquals(List.of(firstRoute, secondRoute), result);
    }

    @Test
    void disablesButtonAndExplainsEveryUnsetRequiredPlaceholder() {
        ExecBinding binding = new ExecBinding();
        binding.setProgramArgs("--mode route $ROUTE_SELECTED_DESTINATION $STATUS_DEST_NAME");
        JButton button = new JButton("Run");

        ExecOverlayButtonSupport.applyRequiredPlaceholderAvailability(button, binding, Map.of(
                "ROUTE_SELECTED_DESTINATION", "Unknown",
                "STATUS_DEST_NAME", ""));

        assertFalse(button.isEnabled());
        assertEquals("$ROUTE_SELECTED_DESTINATION not set; $STATUS_DEST_NAME not set",
                button.getToolTipText());
    }

    @Test
    void enablesButtonWhenRequiredPlaceholdersAreAvailable() {
        ExecBinding binding = new ExecBinding();
        binding.setProgramArgs("$ROUTE_SELECTED_DESTINATION --literal Unknown");
        JButton button = new JButton("Run");

        ExecOverlayButtonSupport.applyRequiredPlaceholderAvailability(button, binding,
                Map.of("ROUTE_SELECTED_DESTINATION", "Sol"));

        assertTrue(button.isEnabled());
        assertNull(button.getToolTipText());
    }

    @Test
    void manualTriggerAndTimestampAreAvailableAtButtonLaunch() {
        ExecBinding binding = new ExecBinding();
        binding.setProgramArgs("$TRIGGER $TIMESTAMP");
        JButton button = new JButton("Run");

        ExecOverlayButtonSupport.applyRequiredPlaceholderAvailability(button, binding, Map.of(
                "TRIGGER", "Unknown",
                "TIMESTAMP", "Unknown"));

        assertTrue(button.isEnabled());
    }

    private static ExecBinding withArgs(String args) {
        ExecBinding binding = new ExecBinding();
        binding.setProgramArgs(args);
        return binding;
    }

    @Test
    void onlyScriptsThatPickOpenAList_andTheBodyIsOptional() {
        ExecTriggerService service = new ExecTriggerService();
        JButton plain = new JButton("Run");
        plain.addActionListener(e -> { });
        ExecOverlayButtonSupport.addPicker(plain, withArgs("--play x $SYSTEM_NAME"), service, () -> false);
        assertNull(plain.getIcon());
        assertEquals(1, plain.getActionListeners().length);

        JButton fetch = new JButton("Fetch");
        fetch.addActionListener(e -> { throw new AssertionError("ran before anything was picked"); });
        ExecBinding binding = withArgs("--play jump $SYSTEM_NAME $PICK_BODY");
        ExecOverlayButtonSupport.addPicker(fetch, binding, service, () -> false);
        assertTrue(fetch.getIcon() instanceof ExecPicker.Arrow);
        fetch.doClick(); // opens the list (not on screen in a test) instead of running the script
        ExecOverlayButtonSupport.applyRequiredPlaceholderAvailability(fetch, binding, Map.of("SYSTEM_NAME", "Sol"));
        assertTrue(fetch.isEnabled());
        ExecOverlayButtonSupport.applyRequiredPlaceholderAvailability(fetch, binding, Map.of());
        assertFalse(fetch.isEnabled());
    }

    @Test
    void withoutKnownBodies_theScriptCanStillBeRunWithoutOne() {
        ExecTriggerService service = new ExecTriggerService();
        service.setPlaceholderContext(new org.dce.ed.exec.placeholder.ExecPlaceholderContext());
        ExecPicker.Choices none = ExecOverlayButtonSupport.bodyChoices(service);
        assertEquals(List.of("No planet"), none.first().stream().map(PickItem::label).toList());
        List<String> picked = new java.util.ArrayList<>();
        javax.swing.JPanel list = new ExecPicker(new JButton(), picked::add, () -> false).content(none);
        List<JButton> rows = ExecPicker.buttonsIn(list);
        assertEquals(1, rows.size());
        rows.get(0).doClick();
        assertEquals(List.of("Unknown"), picked);
    }

    @Test
    void theShipButtonIsActiveOnlyWhileAnotherShipIsStoredHere() {
        ExecTriggerService service = new ExecTriggerService();
        JButton button = new JButton("Switch Ship");
        button.addActionListener(e -> { throw new AssertionError("ran without a ship"); });
        ExecBinding binding = withArgs("--play switch-ship $PICK_SHIP");
        ExecOverlayButtonSupport.addPicker(button, binding, service, () -> false);
        assertTrue(button.getIcon() instanceof ExecPicker.Arrow);
        ExecOverlayButtonSupport.refreshRequiredPlaceholderAvailability(List.of(button), List.of(binding), service);
        assertFalse(button.isEnabled());
        assertEquals("No other ship is stored here", button.getToolTipText());

        for (String line : List.of("{\"event\":\"Docked\",\"MarketID\":5}", "{\"event\":\"StoredShips\",\"MarketID\":5,"
                + "\"ShipsHere\":[{\"ShipID\":9,\"ShipType\":\"mandalay\"}]}")) {
            service.storedShips().observe(com.google.gson.JsonParser.parseString(line).getAsJsonObject());
        }
        ExecOverlayButtonSupport.refreshRequiredPlaceholderAvailability(List.of(button), List.of(binding), service);
        assertTrue(button.isEnabled());
        button.doClick(); // opens the list (not on screen in a test) instead of running the script
    }

    @Test
    void aListIsCentredUnderItsButton_orStartsAtIt_andStaysOnTheScreen() {
        java.awt.Rectangle screen = new java.awt.Rectangle(0, 0, 3440, 1440);
        java.awt.Rectangle wide = new java.awt.Rectangle(2750, 250, 680, 40);
        java.awt.Dimension list = new java.awt.Dimension(270, 245);
        assertEquals(new java.awt.Point(2955, 290), ExecPicker.place(wide, list, screen, true));
        assertEquals(new java.awt.Point(2750, 290), ExecPicker.place(wide, list, screen, false));
        java.awt.Rectangle corner = new java.awt.Rectangle(3400, 1400, 40, 30);
        assertEquals(new java.awt.Point(3170, 1155), ExecPicker.place(corner, list, screen, true));
    }

    @Test
    void whatWasPickedReachesTheScript() {
        var ctx = new org.dce.ed.exec.placeholder.ExecPlaceholderContext();
        var picked = ExecLaunchContext.builder(ExecTriggerId.MANUAL).picked("Sol 3 a").build();
        var plain = ExecLaunchContext.builder(ExecTriggerId.MANUAL).build();
        assertEquals("Sol 3 a", org.dce.ed.exec.placeholder.ExecPlaceholderResolver.resolveToken(ctx, picked, "$PICK_BODY"));
        assertEquals("Unknown", org.dce.ed.exec.placeholder.ExecPlaceholderResolver.resolveToken(ctx, plain, "$PICK_BODY"));
    }

    private static ExecBinding bindingForTab(String name, OverlayTabId tab) {
        ExecBinding binding = new ExecBinding();
        binding.setName(name);
        binding.setButtonTab(tab != null ? tab.cardName() : "");
        return binding;
    }
}
