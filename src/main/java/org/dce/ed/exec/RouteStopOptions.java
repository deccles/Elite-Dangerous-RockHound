package org.dce.ed.exec;

import java.awt.Cursor;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Insets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;

import org.dce.ed.OverlayPreferences;
import org.dce.ed.cache.CachedSystem;
import org.dce.ed.cache.SystemCache;
import org.dce.ed.edsm.BodiesResponse;
import org.dce.ed.route.RouteEntry;
import org.dce.ed.state.BodyInfo;
import org.dce.ed.state.SystemState;
import org.dce.ed.ui.EdoUi;
import org.dce.ed.util.EdsmClient;

/** The list under a stop of the carrier's route: the body to park at there, and whether to wait there. */
public final class RouteStopOptions {

    static final String HOLD = "<hold>";
    static final String ANYWHERE = "<anywhere>";

    private RouteStopOptions() {
    }

    /** The button that opens the list; filled, so that it stands out on the selected row. */
    public static JButton button() {
        JButton b = new JButton() {
            private static final long serialVersionUID = 1L;

            @Override
            protected void paintComponent(Graphics g) {
                // Itself: the overlay makes its buttons see-through, which would leave dark text on the row.
                g.setColor(getBackground());
                g.fillRect(0, 0, getWidth(), getHeight());
                super.paintComponent(g);
            }
        };
        b.setHorizontalTextPosition(SwingConstants.LEFT);
        b.setMargin(new Insets(0, 0, 0, 0));
        b.setFocusable(false);
        b.setOpaque(true);
        b.setContentAreaFilled(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        label(b, true, OverlayPreferences.getUiFont());
        return b;
    }

    /** Says what the list is for at this stop: the planet to park at, or only whether to wait there. */
    public static void label(JButton b, boolean canPark, Font font) {
        b.setText(canPark ? "Planet" : "Hold");
        b.setToolTipText(canPark ? "Choose the planet or station to park at, or hold here"
                : "Choose whether the carrier waits here");
        b.setFont(font.deriveFont(Font.BOLD));
        b.setForeground(EdoUi.Internal.HIT_PLATE_BG);
        b.setBackground(EdoUi.User.MAIN_TEXT);
        b.setBorder(BorderFactory.createEmptyBorder(0, 6, 0, 6));
        b.setIcon(new ExecPicker.Arrow(true, font, EdoUi.Internal.HIT_PLATE_BG));
        b.setIconTextGap(6);
    }

    /**
     * Opens the list under {@code anchor}, or closes it.
     *
     * @param canPark whether the carrier is still to come here
     * @param canHold whether the route goes on from here
     * @param changed run after {@code stop} was changed
     */
    public static void toggle(JButton anchor, RouteEntry stop, boolean canPark, boolean canHold, EdsmClient edsm,
            ExecTriggerService triggerService, BooleanSupplier hoverEnabled, Runnable changed) {
        SystemState system = new SystemState();
        system.setSystemName(stop.systemName);
        system.setSystemAddress(stop.systemAddress);
        if (canPark) {
            SystemCache cache = SystemCache.getInstance();
            CachedSystem known = cache.get(stop.systemAddress, stop.systemName);
            if (known != null) {
                cache.loadInto(system, known);
            }
        }
        List<BodyInfo> bodies = new ArrayList<>(system.getBodies().values());
        boolean[] loading = { canPark };
        // Read again each time the list is shown: bodies and stations are answered apart.
        Supplier<ExecPicker.Choices> choices = () -> choices(stop, canPark, canHold, bodies,
                SystemBodyList.stations(triggerService, stop.systemName, stop.systemAddress), loading[0]);
        ExecPicker.toggle(anchor, choices, picked -> {
            pick(stop, picked);
            changed.run();
        }, hoverEnabled);
        if (!canPark) {
            return;
        }
        SystemBodyList.askForStations(triggerService, stop.systemName, anchor, choices);
        Thread t = new Thread(() -> {
            List<BodyInfo> all = null;
            try {
                BodiesResponse answer = edsm.showBodies(stop.systemName);
                if (answer != null) {
                    SystemCache.getInstance().mergeBodiesFromEdsm(system, answer, true);
                    all = new ArrayList<>(system.getBodies().values());
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                System.err.println("[EDO] No bodies from EDSM for " + stop.systemName + ": " + ex);
            }
            List<BodyInfo> now = all;
            SwingUtilities.invokeLater(() -> {
                loading[0] = false;
                if (now != null) {
                    bodies.clear();
                    bodies.addAll(now);
                }
                ExecPicker.update(anchor, choices);
            });
        }, "EDO-RouteStopBodies");
        t.setDaemon(true);
        t.start();
    }

    static ExecPicker.Choices choices(RouteEntry stop, boolean canPark, boolean canHold, Collection<BodyInfo> bodies,
            SystemStations.Known known, boolean loading) {
        List<PickItem> first = new ArrayList<>();
        if (canHold) {
            first.add(new PickItem(stop.stopHold ? "Don't hold here" : "Hold here until I press Jump", HOLD,
                    List.of()));
        }
        if (!canPark) {
            return new ExecPicker.Choices(first, List.of(), "The carrier is here");
        }
        if (stop.stopBody != null) {
            first.add(new PickItem("Park anywhere", ANYWHERE, List.of()));
        }
        first.add(new PickItem(stop.stopBody == null ? "Park at:" : "Parks at " + stop.stopBodyLabel() + ", or at:",
                null, List.of()));
        return SystemBodyList.of(stop.systemName, bodies, known, rows -> first,
                loading ? "Looking up its bodies..." : "No bodies known in this system");
    }

    static void pick(RouteEntry stop, String picked) {
        if (HOLD.equals(picked)) {
            stop.stopHold = !stop.stopHold;
        } else {
            stop.stopBody = ANYWHERE.equals(picked) ? null : picked;
        }
    }
}
