package org.dce.ed.exec;

import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.IllegalComponentStateException;
import java.awt.event.ActionListener;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import javax.swing.JButton;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;

import org.dce.ed.OverlayFrame;
import org.dce.ed.OverlayPreferences;
import org.dce.ed.exec.SystemStations.Station;
import org.dce.ed.exec.placeholder.ExecArgsTokenizer;
import org.dce.ed.exec.placeholder.ExecPlaceholderContext;
import org.dce.ed.exec.placeholder.ExecPlaceholderId;
import org.dce.ed.exec.placeholder.ExecPlaceholderResolver;
import org.dce.ed.state.SystemState;
import org.dce.ed.ui.HoverClickPoller;
import org.dce.ed.ui.OverlayOutlineButtonStyle;
import org.dce.ed.ui.tabdock.OverlayTabId;

/**
 * Shared helpers for overlay Exec action buttons (Control Panel, Route strip, per-tab footers).
 */
public final class ExecOverlayButtonSupport {

    public static final int BUTTON_HOVER_DELAY_MS = 500;
    public static final int AVAILABILITY_REFRESH_MS = 250;

    private ExecOverlayButtonSupport() {
    }

    public static List<ExecBinding> loadBindingsForButtonTab(ExecTriggerService triggerService, OverlayTabId tab) {
        List<ExecBinding> result = new ArrayList<>();
        if (triggerService == null || tab == null) {
            return result;
        }
        ExecBindingsConfig config = triggerService.store().load();
        if (config == null) {
            return result;
        }
        return bindingsForButtonTab(config.getBindings(), tab);
    }

    static List<ExecBinding> bindingsForButtonTab(List<ExecBinding> bindings, OverlayTabId tab) {
        List<ExecBinding> result = new ArrayList<>();
        if (bindings == null || tab == null) {
            return result;
        }
        String card = tab.cardName();
        for (ExecBinding binding : bindings) {
            if (binding != null && card.equalsIgnoreCase(nullToEmpty(binding.getButtonTab()))) {
                result.add(binding);
            }
        }
        return result;
    }

    public static JButton createActionButton(ExecBinding binding, ExecTriggerService triggerService,
            BooleanSupplier passThroughEnabledSupplier) {
        Objects.requireNonNull(binding, "binding");
        String bindingId = binding.getId();
        Font uiFont = OverlayPreferences.getUiFont();
        JButton button = new JButton(binding.controlPanelLabel());
        OverlayOutlineButtonStyle.applyPrimaryHitSafe(button, uiFont);
        Dimension pref = button.getPreferredSize();
        int height = Math.max(28, pref.height);
        button.setPreferredSize(new Dimension(pref.width, height));
        ActionListener runAction = e -> runBindingById(triggerService, bindingId);
        button.addActionListener(runAction);
        HoverClickPoller.register(button, BUTTON_HOVER_DELAY_MS, () -> hoverClick(button),
                passThroughEnabledSupplier);
        addPicker(button, binding, triggerService, passThroughEnabledSupplier);
        return button;
    }

    private static final String OPENS_LIST_KEY = "edo.execOpensList";

    /**
     * Makes {@code button} open a list to pick from, with a V after its name, when its script takes
     * {@code $PICK_BODY} or {@code $PICK_SHIP}; and one that books a carrier jump cancel that jump while it can.
     */
    public static void addPicker(JButton button, ExecBinding binding, ExecTriggerService triggerService,
            BooleanSupplier passThroughEnabledSupplier) {
        addList(button, binding, triggerService, passThroughEnabledSupplier);
        if (triggerService == null || !BookedCarrierJump.books(binding)) {
            return;
        }
        String bindingId = binding.getId();
        boolean list = button.getClientProperty(OPENS_LIST_KEY) != null;
        for (ActionListener usual : button.getActionListeners()) {
            button.removeActionListener(usual);
            button.addActionListener(e -> {
                // What the button says is what it does, also when the jump is booked or leaves in this moment.
                if (button.getClientProperty(CANCELS_KEY) == null && list) {
                    usual.actionPerformed(e); // the list asks once a row is picked
                } else if (button.getClientProperty(CANCELS_KEY) == null) {
                    ExecPicker.confirm(button, jumpQuestion(destination(binding, triggerService)), "Jump",
                            () -> usual.actionPerformed(e), passThroughEnabledSupplier);
                } else if (button.isEnabled()) {
                    button.setEnabled(false);
                    triggerService.setStatusListener(ExecOverlayButtonSupport::publishExecStatus);
                    triggerService.cancelBookedJump(bindingId);
                }
            });
        }
    }

    /** The question asked before a carrier jump is booked. */
    static String jumpQuestion(String where) {
        return where == null || where.isBlank() ? "Jump the carrier?" : "Jump the carrier to " + where + "?";
    }

    /** What a row of the list of bodies stands for, for the question. */
    static String destination(PickItem row, String system) {
        if (ExecPlaceholderResolver.UNKNOWN.equals(row.value())) {
            return system == null || system.isBlank() ? null : system;
        }
        String label = row.label().replaceFirst("^(Target|Nearest): ", "");
        // A station that can be at one body or another is the destination itself.
        return row.stations().size() == 1 && label.contains(" or ") ? row.stations().get(0).name() + " (" + label + ")"
                : label;
    }

    /** The values of the placeholders that the button's script is given, for the question. */
    private static String destination(ExecBinding binding, ExecTriggerService triggerService) {
        List<String> out = new ArrayList<>();
        for (String token : ExecArgsTokenizer.tokenize(binding.getProgramArgs())) {
            ExecPlaceholderId.fromToken(token).ifPresent(id -> {
                String v = ExecPlaceholderResolver.resolveOne(triggerService.placeholderContext(), null, id);
                if (v != null && !v.isBlank() && !ExecPlaceholderResolver.UNKNOWN.equalsIgnoreCase(v.trim())) {
                    // A body's name starts with its system's: that says it all.
                    if (!out.isEmpty() && v.trim().startsWith(out.get(out.size() - 1) + " ")) {
                        out.remove(out.size() - 1);
                    }
                    out.add(v.trim());
                }
            });
        }
        return String.join(", ", out);
    }

    private static final String CANCELS_KEY = "edo.execCancels";
    private static final String CHANGED_KEY = "edo.execChangedUnderPointer";

    /** A hover does not count while the button has changed under the pointer and not been left since. */
    public static void hoverClick(JButton button) {
        if (button.getClientProperty(CHANGED_KEY) == null) {
            button.doClick();
        }
    }

    /** Makes the button that booked a carrier jump say Cancel until the jump is cancelled or leaves. */
    static void showCancel(JButton button, ExecBinding binding, BookedCarrierJump.Cancel cancel, boolean scriptRunning,
            boolean pointerOver) {
        boolean cancels = cancel != BookedCarrierJump.Cancel.NO;
        if (cancels != (button.getClientProperty(CANCELS_KEY) != null)) {
            button.putClientProperty(CANCELS_KEY, cancels ? Boolean.TRUE : null);
            button.putClientProperty(CHANGED_KEY, Boolean.TRUE);
            button.setText(cancels ? "Cancel" : binding.controlPanelLabel());
            stylePicker(button);
            fit(button);
        } else if (!pointerOver) {
            button.putClientProperty(CHANGED_KEY, null);
        }
        if (cancels) {
            button.setEnabled(cancel == BookedCarrierJump.Cancel.POSSIBLE && !scriptRunning);
            button.setToolTipText(cancel == BookedCarrierJump.Cancel.TOO_LATE
                    ? "Too late to cancel: the jump is locked for its last 10 minutes"
                    : scriptRunning ? "A script is running" : "Cancel the carrier jump");
        }
    }

    /** As wide as what it says now needs. */
    private static void fit(JButton button) {
        button.setPreferredSize(null);
        Dimension pref = button.getPreferredSize();
        button.setPreferredSize(new Dimension(pref.width, Math.max(28, pref.height)));
        button.revalidate();
        button.repaint();
    }

    private static boolean pointerOver(JButton button) {
        java.awt.PointerInfo pointer = java.awt.GraphicsEnvironment.isHeadless() ? null
                : java.awt.MouseInfo.getPointerInfo();
        return pointer != null && containsScreenPoint(button, pointer.getLocation());
    }

    private static void addList(JButton button, ExecBinding binding, ExecTriggerService triggerService,
            BooleanSupplier passThroughEnabledSupplier) {
        Set<ExecPlaceholderId> used = new LinkedHashSet<>();
        for (String token : ExecArgsTokenizer.tokenize(binding.getProgramArgs())) {
            ExecPlaceholderId.fromToken(token).ifPresent(used::add);
        }
        boolean ship = used.contains(ExecPlaceholderId.PICK_SHIP);
        if (triggerService == null || !ship && !used.contains(ExecPlaceholderId.PICK_BODY)) {
            return;
        }
        String bindingId = binding.getId();
        for (ActionListener run : button.getActionListeners()) {
            button.removeActionListener(run);
        }
        button.putClientProperty(OPENS_LIST_KEY, true);
        button.addActionListener(e -> ExecPicker.toggle(button, () -> {
            if (ship) {
                return shipChoices(triggerService);
            }
            askForStations(triggerService, button);
            return bodyChoices(triggerService);
        }, picked -> {
            triggerService.setStatusListener(ExecOverlayButtonSupport::publishExecStatus);
            triggerService.runBindingNowById(bindingId, picked);
        }, passThroughEnabledSupplier, !BookedCarrierJump.books(binding) ? null : row -> {
            SystemState system = triggerService.placeholderContext().systemState();
            return jumpQuestion(destination(row, system == null ? null : system.getSystemName()));
        }));
        stylePicker(button);
        fit(button); // the V needs room too
    }

    /** The list opens with the stations known already; any others are added to it when EDSM answers. */
    private static void askForStations(ExecTriggerService triggerService, JButton button) {
        SystemState system = triggerService.placeholderContext().systemState();
        if (system != null) {
            triggerService.systemStations().refresh(system.getSystemName(), () -> SwingUtilities.invokeLater(
                    () -> ExecPicker.update(button, () -> bodyChoices(triggerService))));
        }
    }

    private static ExecPicker.Choices shipChoices(ExecTriggerService triggerService) {
        return new ExecPicker.Choices(triggerService.storedShips().currentChoice(),
                triggerService.storedShips().choices(), "No other ship is stored here");
    }

    static ExecPicker.Choices bodyChoices(ExecTriggerService triggerService) {
        ExecPlaceholderContext ctx = triggerService.placeholderContext();
        SystemState system = ctx.systemState();
        SystemStations.Known known = system == null ? SystemStations.Known.NOTHING
                : triggerService.systemStations().known(system.getSystemName());
        List<Station> stations = system == null ? List.of()
                : BodyPickList.place(system.getSystemName(), system.getBodies().values(), triggerService
                        .stationSignals().corrected(system.getSystemAddress(), known.stations()));
        List<PickItem> bodies = system == null ? List.of()
                : BodyPickList.of(system.getSystemName(), system.getBodies().values(), stations);
        PickItem target = PickItem.find(bodies,
                ExecPlaceholderResolver.resolveOne(ctx, null, ExecPlaceholderId.TARGET_BODY_NAME));
        PickItem nearest = PickItem.find(bodies,
                ExecPlaceholderResolver.resolveOne(ctx, null, ExecPlaceholderId.NEAR_BODY_NAME));
        List<PickItem> first = new ArrayList<>();
        // The script then does what it does without a body.
        first.add(new PickItem("No planet", ExecPlaceholderResolver.UNKNOWN, List.of()));
        if (target != null) {
            first.add(new PickItem("Target: " + target.label(), target.value(), List.of(), target.stations()));
        }
        if (nearest != null && nearest != target) {
            first.add(new PickItem("Nearest: " + nearest.label(), nearest.value(), List.of(),
                    nearest.stations()));
        }
        return new ExecPicker.Choices(first, bodies, "No bodies known in this system yet",
                BodyPickList.unplaced(bodies, stations), known.failed());
    }

    /** Puts the V after the name of a button that opens a list; call after styling the button. */
    public static void stylePicker(JButton button) {
        if (button == null || button.getClientProperty(OPENS_LIST_KEY) == null) {
            return;
        }
        if (button.getClientProperty(CANCELS_KEY) != null) {
            button.setIcon(null);
            button.setDisabledIcon(null);
            return;
        }
        ExecPicker.Arrow after = new ExecPicker.Arrow(true, button.getFont());
        button.setIcon(after);
        button.setDisabledIcon(after);
        button.setHorizontalTextPosition(SwingConstants.LEFT);
        button.setIconTextGap(after.getIconWidth());
    }

    /** Enables an action only when every placeholder argument has a value for a manual launch. */
    public static void applyRequiredPlaceholderAvailability(JButton button, ExecBinding binding,
            Map<String, String> placeholderValues) {
        if (button == null || binding == null) {
            return;
        }
        Set<ExecPlaceholderId> missing = new LinkedHashSet<>();
        for (String token : ExecArgsTokenizer.tokenize(binding.getProgramArgs())) {
            ExecPlaceholderId.fromToken(token).ifPresent(id -> {
                // Manual launches always create these values at click time.
                // Without a picked body the script does what it does by default.
                if (id == ExecPlaceholderId.TRIGGER || id == ExecPlaceholderId.TIMESTAMP
                        || id == ExecPlaceholderId.PICK_BODY || id == ExecPlaceholderId.FLEET_CARRIER_BODY) {
                    return;
                }
                String value = placeholderValues != null ? placeholderValues.get(id.name()) : null;
                if (value == null || value.isBlank()
                        || ExecPlaceholderResolver.UNKNOWN.equalsIgnoreCase(value.trim())) {
                    missing.add(id);
                }
            });
        }
        button.setEnabled(missing.isEmpty());
        if (missing.isEmpty()) {
            button.setToolTipText(null);
            return;
        }
        StringJoiner reason = new StringJoiner("; ");
        for (ExecPlaceholderId id : missing) {
            reason.add(id == ExecPlaceholderId.PICK_SHIP ? "No other ship is stored here"
                    : id.token() + " not set");
        }
        button.setToolTipText(reason.toString());
    }

    /** Resolves only symbols used by these buttons, then applies enabled state and explanations. */
    public static void refreshRequiredPlaceholderAvailability(List<JButton> buttons,
            List<ExecBinding> bindings, ExecTriggerService triggerService) {
        if (buttons == null || bindings == null) {
            return;
        }
        Set<ExecPlaceholderId> required = new LinkedHashSet<>();
        for (ExecBinding binding : bindings) {
            if (binding == null) {
                continue;
            }
            for (String token : ExecArgsTokenizer.tokenize(binding.getProgramArgs())) {
                ExecPlaceholderId.fromToken(token).ifPresent(id -> {
                    if (id != ExecPlaceholderId.TRIGGER && id != ExecPlaceholderId.TIMESTAMP) {
                        required.add(id);
                    }
                });
            }
        }
        Map<String, String> values = new java.util.LinkedHashMap<>();
        if (triggerService != null) {
            for (ExecPlaceholderId id : required) {
                values.put(id.name(), id == ExecPlaceholderId.PICK_SHIP
                        ? (triggerService.storedShips().here().isEmpty() ? "" : "stored here")
                        : ExecPlaceholderResolver.resolveOne(triggerService.placeholderContext(), null, id));
            }
        }
        int count = Math.min(buttons.size(), bindings.size());
        for (int i = 0; i < count; i++) {
            JButton button = buttons.get(i);
            ExecBinding binding = bindings.get(i);
            BookedCarrierJump.Cancel cancel = triggerService == null || !BookedCarrierJump.books(binding)
                    ? BookedCarrierJump.Cancel.NO
                    : triggerService.bookedJump().cancel(binding.getId(), java.time.Instant.now());
            if (cancel == BookedCarrierJump.Cancel.NO) {
                applyRequiredPlaceholderAvailability(button, binding, values);
            }
            showCancel(button, binding, cancel, JarExecRunner.runningProcessCount() > 0, pointerOver(button));
        }
    }

    public static void runBindingById(ExecTriggerService triggerService, String bindingId) {
        if (triggerService == null) {
            publishExecStatus("Exec service not ready.");
            return;
        }
        triggerService.setStatusListener(ExecOverlayButtonSupport::publishExecStatus);
        triggerService.runBindingNowById(bindingId);
    }

    public static void publishExecStatus(String message) {
        OverlayFrame frame = OverlayFrame.overlayFrame;
        if (frame != null) {
            frame.setExecOverlayStatus(message);
        }
    }

    public static boolean containsScreenPoint(Component component, Point screenPoint) {
        if (component == null || !component.isShowing() || screenPoint == null) {
            return false;
        }
        try {
            Point origin = component.getLocationOnScreen();
            return new Rectangle(origin.x, origin.y, component.getWidth(), component.getHeight())
                    .contains(screenPoint);
        } catch (IllegalComponentStateException ex) {
            return false;
        }
    }

    public static boolean anyButtonContains(List<JButton> buttons, Point screenPoint) {
        if (buttons == null) {
            return false;
        }
        for (JButton button : buttons) {
            if (containsScreenPoint(button, screenPoint)) {
                return true;
            }
        }
        return false;
    }

    public static OverlayTabId parseButtonTab(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return OverlayTabId.fromCardName(raw.trim().toUpperCase(Locale.ROOT)).orElse(null);
    }

    public static String displayLabel(OverlayTabId tab) {
        return tab != null ? tab.label() : "None";
    }

    public static void forEachPlacementTab(Consumer<OverlayTabId> consumer) {
        for (OverlayTabId id : OverlayTabId.execButtonPlacementValues()) {
            consumer.accept(id);
        }
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }
}
