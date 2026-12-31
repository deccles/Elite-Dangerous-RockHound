package org.dce.ed.systemmap.orrery;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.RadialGradientPaint;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.AffineTransform;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

import javax.swing.BorderFactory;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import org.dce.ed.OverlayPreferences;
import org.dce.ed.state.BodyInfo;
import org.dce.ed.state.PlanetaryRingBand;
import org.dce.ed.systemmap.orrery.Orrery.Node;
import org.dce.ed.ui.EdoUi;
import org.dce.ed.ui.LeafIcon;
import org.dce.ed.util.SystemOrbitGeometry;

/**
 * The System tab's map: real orbits on their real planes, one family of bodies at a time. Click a body to open what
 * circles it, click empty space (or roll the wheel back) to go out again. See {@link OrreryView} for when it moves.
 */
public final class OrreryPanel extends JPanel {

    private static final long serialVersionUID = 1L;

    private static final int GAP = 10;
    private static final int WHEEL_REST_MS = 350;
    private static final Color ORBIT = new Color(176, 138, 98);
    private static final Color PLANE_FILL = new Color(255, 179, 92);
    private static final Color RING = new Color(216, 189, 147);
    private static final Color GAP_MARK = new Color(188, 200, 214);
    private static final Color TARGET = new Color(79, 208, 255);
    private static final Color BIO_TEXT = new Color(127, 232, 156);
    private static final Color SHIP_FILL = new Color(255, 235, 75);
    private static final Color SHIP_EDGE = new Color(195, 25, 25);

    /** Told while the player leans the view by dragging, and once more when they let go. */
    @FunctionalInterface
    public interface LeanListener {
        void leaned(int degrees, boolean done);
    }

    private record Filter(String name, Predicate<BodyInfo> shows) {
    }

    private static final List<Filter> FILTERS = List.of(
            new Filter("All bodies", b -> true),
            new Filter("Biology", BodyInfo::showsExobiologyLeafIndicator),
            new Filter("Landable", BodyInfo::isLandable),
            new Filter("Terraformable", b -> b.getTerraformState() != null
                    && b.getTerraformState().toLowerCase(Locale.ROOT).contains("terraformable")),
            new Filter("Ringed", b -> !b.getPlanetaryRingBands().isEmpty()));

    /** A body as it stands in the current picture. */
    private static final class Spot {
        final Node node;
        double x;
        double y;
        double depth;
        double alpha;
        double radius;
        /** 0 when its family is a speck, 1 when it is spread out. */
        double open;
        double orbitAlpha;
        /** Already put beside its partner. */
        boolean placed;

        Spot(Node node) {
            this.node = node;
        }
    }

    /** Something that can be clicked. */
    private record Hit(Shape area, Node node, Runnable action) {
    }

    private final OrreryView view = new OrreryView();
    private final Timer frames = new Timer(16, e -> repaint());
    private final Map<Node, Spot> spots = new HashMap<>();
    /** Replaced as a whole on every paint; also read by the overlay's pointer poll. */
    private volatile List<Hit> hits = List.of();

    private Integer selected;
    private Node hovered;
    private int filter;
    private Instant playFrom;
    private Instant epoch;
    private Integer nearBody;
    private long lastWheel;
    private Point press;
    private double pressLean;
    private double pressYaw;
    private boolean turning;
    private Point measureTo;
    private transient LeanListener leanListener = (degrees, done) -> { };
    private transient LeafIcon leaf;

    public OrreryPanel() {
        setOpaque(false);
        setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, EdoUi.Internal.GRAY_180));
        MouseAdapter mouse = new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                if (ignored()) {
                    return;
                }
                press = e.getPoint();
                pressLean = view.leanDegrees();
                pressYaw = view.yaw();
                turning = false;
                if (SwingUtilities.isRightMouseButton(e)) {
                    measureTo = e.getPoint();
                    repaint();
                }
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                if (ignored() || press == null) {
                    return;
                }
                if (measureTo != null) {
                    measureTo = e.getPoint();
                    repaint();
                } else if (SwingUtilities.isLeftMouseButton(e) && (turning || press.distance(e.getPoint()) > 5)) {
                    turning = true;
                    turnBy(e.getX() - press.x, e.getY() - press.y);
                }
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                if (turning) {
                    leanListener.leaned((int) Math.round(view.leanDegrees()), true);
                }
                boolean click = press != null && !turning && measureTo == null && SwingUtilities.isLeftMouseButton(e);
                press = null;
                measureTo = null;
                if (click && !ignored()) {
                    clickAt(e.getPoint());
                }
                repaint();
            }

            @Override
            public void mouseMoved(MouseEvent e) {
                if (!ignored()) {
                    hover(e.getPoint());
                }
            }

            @Override
            public void mouseExited(MouseEvent e) {
                hover(null);
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
        addMouseWheelListener(e -> wheel(e.getPoint(), e.getWheelRotation()));
    }

    private static boolean ignored() {
        return OverlayPreferences.isOverlayFullMousePassThrough();
    }

    @Override
    public Dimension getPreferredSize() {
        return new Dimension(Math.max(400, super.getPreferredSize().width), 432);
    }

    @Override
    public Dimension getMinimumSize() {
        return new Dimension(120, 200);
    }

    // ---- what the System tab tells it ----

    public void clearScene() {
        view.clear();
        hits = List.of();
        spots.clear();
        selected = null;
        hovered = null;
        nearBody = null;
        playFrom = null;
        repaint();
    }

    /**
     * Shows a system, or the same one with more known about it.
     *
     * @param systemKey  anything that tells one system from another
     * @param nearBodyId body the ship has come close to, or {@code null}
     * @param playedSince when the player started running time forward, or {@code null} for the live system
     */
    public void setScene(Map<Integer, BodyInfo> bodies, Object systemKey, Integer shipBodyId, Integer nearBodyId,
            Integer targetBodyId, Instant when, Instant playedSince) {
        Orrery next = Orrery.build(bodies, when);
        if (next == null) {
            clearScene();
            return;
        }
        long now = System.nanoTime();
        boolean sameSystem = view.orrery() != null && Objects.equals(systemKey, shownSystem);
        shownSystem = systemKey;
        epoch = when;
        playFrom = playedSince;
        hovered = hovered != null && sameSystem ? next.node(hovered.id) : null;
        if (!sameSystem) {
            selected = null;
            nearBody = null;
        }
        view.setAnimated(isShowing());
        view.setOrrery(next, systemKey, shipBodyId, targetBodyId, now);
        boolean cameClose = nearBodyId != null && !nearBodyId.equals(nearBody);
        /* Remembered while it is unknown, so a reading that comes and goes does not move the map again. */
        nearBody = nearBodyId != null ? nearBodyId : nearBody;
        Node near = nearBodyId != null ? next.node(nearBodyId.intValue()) : null;
        if (cameClose && near != null && !near.star) {
            view.approached(near.id, now);
        }
        wake();
    }

    private Object shownSystem;

    /** The player picked a destination: always takes the map there. */
    public void focusTarget(int bodyId) {
        selected = null;
        view.setAnimated(isShowing());
        view.targeted(bodyId, System.nanoTime());
        wake();
    }

    /** The ship is closing in on a body: always takes the map there. */
    public void focusApproach(int bodyId) {
        selected = null;
        view.setAnimated(isShowing());
        view.approached(bodyId, System.nanoTime());
        wake();
    }

    /** 0 looks straight down on the family's plane, 90 along it. */
    public void setLeanDegrees(int degrees) {
        if (degrees != (int) Math.round(view.leanDegrees())) {
            view.setAngle(degrees, view.yaw());
            repaint();
        }
    }

    public void setLeanListener(LeanListener listener) {
        leanListener = listener;
    }

    /** Overlay with click-through: rolling the wheel over a body opens it, rolling back goes out. */
    public boolean applyPassThroughWheelIfHit(int screenX, int screenY, int rotation) {
        Point p = localPoint(new Point(screenX, screenY));
        if (rotation == 0 || p == null || view.orrery() == null) {
            return false;
        }
        wheel(p, rotation);
        return true;
    }

    /** True where a click would do something, so an overlay that lets clicks through can keep this one. */
    public boolean isPointerOverTarget(Point screen) {
        Point p = localPoint(screen);
        return p != null && hitAt(p, 4) != null;
    }

    private Point localPoint(Point screen) {
        if (screen == null || !isShowing()) {
            return null;
        }
        Point p = new Point(screen);
        SwingUtilities.convertPointFromScreen(p, this);
        return contains(p) ? p : null;
    }

    // ---- what the player does ----

    private void wake() {
        if (view.moving() && isShowing()) {
            frames.start();
        }
        repaint();
    }

    private void turnBy(int dx, int dy) {
        double lean = Math.max(0, Math.min(88, pressLean + dy * 0.35));
        view.setAngle(lean, pressYaw + dx * 0.008);
        leanListener.leaned((int) Math.round(lean), false);
        repaint();
    }

    void wheel(Point p, int rotation) {
        long now = System.nanoTime();
        if (rotation == 0 || (now - lastWheel) / 1e6 < WHEEL_REST_MS) {
            return;
        }
        view.setAnimated(isShowing());
        if (rotation > 0) {
            if (!view.out(now)) {
                return;
            }
        } else {
            Hit h = hitAt(p, 26);
            if (h == null || h.node() == null || h.node() == view.focus() || h.node().kids.isEmpty()) {
                return;
            }
            view.open(h.node(), now);
        }
        lastWheel = now;
        selected = null;
        wake();
    }

    void clickAt(Point p) {
        if (view.orrery() == null) {
            return;
        }
        view.setAnimated(isShowing());
        Hit h = hitAt(p, 8);
        long now = System.nanoTime();
        if (h == null) {
            selected = null;
            view.out(now);
        } else if (h.action() != null) {
            h.action().run();
        } else if (h.node() != view.focus() && !h.node().kids.isEmpty()) {
            selected = null;
            view.open(h.node(), now);
        } else {
            selected = Integer.valueOf(h.node().id);
        }
        wake();
    }

    private void hover(Point p) {
        Hit h = p != null ? hitAt(p, 8) : null;
        Node n = h != null ? h.node() : null;
        setCursor(Cursor.getPredefinedCursor(h != null ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
        if (n != hovered) {
            hovered = n;
            repaint();
        }
    }

    /** The first thing under the pointer, or else the nearest within reach. */
    private Hit hitAt(Point p, double reach) {
        Hit best = null;
        double nearest = reach;
        for (Hit h : hits) {
            if (h.area().contains(p)) {
                return h;
            }
            Rectangle2D b = h.area().getBounds2D();
            double d = h.area() instanceof Ellipse2D
                    ? p.distance(b.getCenterX(), b.getCenterY()) - b.getWidth() / 2
                    : Math.hypot(Math.max(0, Math.max(b.getMinX() - p.x, p.x - b.getMaxX())),
                            Math.max(0, Math.max(b.getMinY() - p.y, p.y - b.getMaxY())));
            if (d < nearest) {
                nearest = d;
                best = h;
            }
        }
        return best;
    }

    // ---- drawing ----

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            paintMap(g2, System.nanoTime());
        } finally {
            g2.dispose();
        }
        if (!view.moving()) {
            frames.stop();
        }
    }

    void paintMap(Graphics2D g, long now) {
        g.setFont(getFont() != null ? getFont() : new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        FontMetrics fm = g.getFontMetrics();
        int line = fm.getHeight();
        if (view.orrery() == null) {
            text(g, "No bodies to plot", GAP, GAP + fm.getAscent(), EdoUi.Internal.GRAY_180, 1);
            hits = List.of();
            return;
        }
        double top = line + 2.0 * GAP;
        double bottom = line + GAP;
        double height = Math.max(40, getHeight() - top - bottom);
        double side = Math.min(64, getWidth() * 0.1);
        view.setFrame(new OrreryCamera.Frame(getWidth() / 2.0, top + height / 2, Math.max(20, getWidth() / 2.0 - side),
                Math.max(16, height / 2 - line * 0.6)));

        OrreryCamera camera = view.camera(now);
        spots.clear();
        Node root = view.orrery().root();
        survey(root, 1, camera, now);
        for (Spot s : spots.values()) {
            if (s.node.up != null && s.orbitAlpha > 0.02) {
                paintOrbit(g, s, camera);
            }
        }
        List<Spot> byDepth = spots.values().stream().filter(s -> s.node.name != null && s.alpha > 0.02)
                .sorted(Comparator.comparingDouble((Spot s) -> s.depth).thenComparingInt(s -> s.node.id)).toList();
        for (Spot s : byDepth) {
            paintBody(g, s, camera);
        }

        List<Hit> found = new ArrayList<>();
        List<Rectangle2D> taken = new ArrayList<>();
        paintControls(g, fm, found, taken);
        Mark ship = mark(view.ship());
        Mark target = mark(view.target());
        if (ship != null && target != null && ship.on != target.on) {
            g.setColor(fade(TARGET, 0.75));
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1, new float[] { 6, 5 }, 0));
            g.draw(new Line2D.Double(ship.x, ship.y, target.x, target.y));
        }
        if (target != null) {
            paintTarget(g, target);
        }
        if (ship != null) {
            paintShip(g, fm, ship, target != null && ship.on == target.on, taken);
        }
        paintNames(g, fm, byDepth, view.namesVisible(now), found, taken);
        paintGaps(g, camera, view.namesVisible(now));
        paintRuler(g, fm, camera);
        if (measureTo != null && press != null) {
            paintMeasure(g, camera);
        }
        for (int i = byDepth.size() - 1; i >= 0; i--) {
            Spot s = byDepth.get(i);
            Node opens = s.alpha > 0.4 ? memberOfFocus(s.node) : null;
            if (opens != null) {
                double r = Math.max(4, s.radius);
                found.add(new Hit(new Ellipse2D.Double(s.x - r, s.y - r, 2 * r, 2 * r), opens, null));
            }
        }
        hits = List.copyOf(found);
    }

    /** The member of the family on show that this body belongs to. */
    private Node memberOfFocus(Node n) {
        Node focus = view.focus();
        for (Node q = n; q != null; q = q.up) {
            if (q == focus || q.up == focus) {
                return q;
            }
        }
        return null;
    }

    /** Works out where a node and all below it appear, and how visible they are at this scale. */
    private Spot survey(Node n, double alpha, OrreryCamera camera, long now) {
        Spot s = spots.computeIfAbsent(n, Spot::new);
        double[] p = camera.project(n.shown, view.frame());
        if (!s.placed) {
            s.x = p[0];
            s.y = p[1];
        }
        s.depth = p[2];
        s.alpha = alpha;
        double wide = 0;
        double inner = Double.MAX_VALUE;
        for (Node k : n.kids) {
            wide = Math.max(wide, k.shownFarLs() * camera.scale());
            inner = Math.min(inner, k.shownNearLs() * camera.scale());
        }
        s.open = OrreryView.smooth(wide, 10, 60);
        double symbol = symbolRadius(n) * (n == view.focus() ? 1.5 : 1);
        double crowded = Math.min(symbol, Math.max(2.5, inner * 0.45));
        s.radius = Math.max(symbol + (crowded - symbol) * s.open, n.radiusLs() * n.size * camera.scale());
        for (Node k : n.leads) {
            if (!spots.containsKey(k)) {
                Spot beside = new Spot(k);
                double[] at = leadPlace(n, k, camera);
                beside.x = at[0];
                beside.y = at[1];
                beside.placed = true;
                spots.put(k, beside);
            }
        }
        for (Node k : n.kids) {
            double px = k.shownFarLs() * camera.scale();
            double age = view.age(k, now);
            double seen = holds(k, n.leads) ? alpha : alpha * OrreryView.smooth(px, 9, 24);
            Spot ks = survey(k, seen * age, camera, now);
            ks.orbitAlpha = alpha * age * OrreryView.smooth(px, 9, 26)
                    * (1 - OrreryView.smooth(px, getWidth() * 2.2, getWidth() * 7.0));
        }
        return s;
    }

    /**
     * Bodies that circle each other stand side by side until the view is close enough to see them apart. A pair inside
     * a pair does the same in its turn.
     */
    private double[] leadPlace(Node centre, Node lead, OrreryCamera camera) {
        double total = -2;
        double before = 0;
        for (Node k : centre.leads) {
            if (k == lead) {
                before = total + 2;
            }
            total += 2 * symbolRadius(k) + 2;
        }
        double far = 0;
        for (Node k : centre.kids) {
            far = Math.max(far, holds(k, centre.leads) ? k.shownFarLs() * camera.scale() : 0);
        }
        double apart = OrreryView.smooth(far, 10, 34);
        Node via = lead;
        while (via.up != centre) {
            via = via.up;
        }
        double[] open = via == lead ? camera.project(lead.shown, view.frame()) : leadPlace(via, lead, camera);
        double[] at = camera.project(centre.shown, view.frame());
        double x = at[0] - total / 2 + before + symbolRadius(lead);
        return new double[] { x * (1 - apart) + open[0] * apart, at[1] * (1 - apart) + open[1] * apart };
    }

    private static boolean holds(Node n, List<Node> leads) {
        return leads.contains(n) || n.name == null && n.leads.stream().anyMatch(leads::contains);
    }

    private static double symbolRadius(Node n) {
        double km = n.radiusLs() * 299792.458;
        if (km <= 0) {
            return n.star ? 9 : 4;
        }
        return Math.max(2.4, 1.6 + 2.1 * Math.log10(km / 200));
    }

    private boolean matches(Node n) {
        if (filter == 0) {
            return true;
        }
        if (n.body != null && n.name != null && !n.star && FILTERS.get(filter).shows().test(n.body)) {
            return true;
        }
        return n.kids.stream().anyMatch(this::matches);
    }

    private double lit(Node n) {
        return matches(n) ? 1 : 0.2;
    }

    private void paintOrbit(Graphics2D g, Spot s, OrreryCamera camera) {
        Node n = s.node;
        Node up = n.up;
        boolean here = up == view.focus();
        boolean hot = n == hovered || selected != null && selected.intValue() == n.id;
        double strength = s.orbitAlpha * lit(n) * (hot ? 1 : here ? 0.9 : OrreryView.chain(view.focus()).contains(n) ? 0.22 : 0.4);
        double[][] path = n.path();
        Path2D whole = new Path2D.Double();
        Path2D above = new Path2D.Double();
        Path2D below = new Path2D.Double();
        double[] was = null;
        boolean wasAbove = false;
        for (int i = 0; i < path.length; i++) {
            double[] v = path[i];
            double[] p = camera.project(new double[] { up.shown[0] + v[0] * n.size, up.shown[1] + v[1] * n.size,
                    up.shown[2] + v[2] * n.size }, view.frame());
            if (was == null) {
                whole.moveTo(p[0], p[1]);
            } else {
                whole.lineTo(p[0], p[1]);
                boolean isAbove = n.heightOf(v) + n.heightOf(path[i - 1]) >= 0;
                Path2D half = isAbove ? above : below;
                if (i == 1 || isAbove != wasAbove) {
                    half.moveTo(was[0], was[1]);
                }
                half.lineTo(p[0], p[1]);
                wasAbove = isAbove;
            }
            was = p;
        }
        if (here && n.tiltDegrees() > 4) {
            g.setColor(fade(PLANE_FILL, s.orbitAlpha * 0.07 * lit(n)));
            g.fill(whole);
        }
        g.setStroke(n.measured ? new BasicStroke(hot ? 2f : 1.2f)
                : new BasicStroke(1.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1, new float[] { 3, 6 }, 0));
        Color c = hot ? PLANE_FILL : ORBIT;
        g.setColor(fade(c, strength));
        g.draw(above);
        /* The far side of a tilted orbit is dimmer; a flat one has no sides. */
        g.setColor(fade(c, n.tiltDegrees() > 1 ? strength * 0.55 : strength));
        g.draw(below);

        double height = n.heightOf(n.offset) * n.size;
        if (here && Math.abs(height) * camera.scale() * Math.sin(Math.toRadians(view.leanDegrees())) > 6) {
            double[] u = Rot.up(up.familyPlane);
            double[] f = camera.project(new double[] { n.shown[0] - u[0] * height, n.shown[1] - u[1] * height,
                    n.shown[2] - u[2] * height }, view.frame());
            g.setStroke(new BasicStroke(1f));
            g.setColor(fade(RING, s.orbitAlpha * 0.6 * lit(n)));
            g.draw(new Line2D.Double(s.x, s.y, f[0], f[1]));
            double flat = 4 * Math.cos(Math.toRadians(view.leanDegrees())) + 0.5;
            g.draw(new Ellipse2D.Double(f[0] - 4, f[1] - flat, 8, 2 * flat));
        }
    }

    private void paintBody(Graphics2D g, Spot s, OrreryCamera camera) {
        double r = s.radius;
        if (s.x < -r * 3 || s.x > getWidth() + r * 3 || s.y < -r * 3 || s.y > getHeight() + r * 3) {
            return;
        }
        Node n = s.node;
        double a = s.alpha * lit(n);
        Color c = colour(n);
        if (n.star) {
            g.setPaint(new RadialGradientPaint((float) s.x, (float) s.y, (float) (r * 2.8), new float[] { 0.3f, 0.5f, 1f },
                    new Color[] { fade(c, a * 0.75), fade(c, a * 0.28), fade(c, 0) }));
            g.fill(circle(s.x, s.y, r * 2.8));
            g.setColor(fade(c, a));
            g.fill(circle(s.x, s.y, r));
            return;
        }
        List<double[]> rings = ringsOf(n, r, camera.scale() * n.size);
        double[] pole = Rot.times(camera.turn(), Rot.up(n.frame));
        if (pole[2] < 0) {
            pole = new double[] { -pole[0], -pole[1], -pole[2] };
        }
        double flat = Math.max(0.05, pole[2]);
        double turn = Math.hypot(pole[0], pole[1]) < 1e-6 ? 0 : Math.atan2(pole[1], -pole[0]) - Math.PI / 2;
        paintRings(g, s, rings, flat, turn, true, a);
        double[] sun = sunward(n, camera);
        g.setPaint(new RadialGradientPaint(new Point.Double(s.x + sun[0] * r * 0.3, s.y - sun[1] * r * 0.3), (float) (r * 1.5),
                new Point.Double(s.x + sun[0] * r * 0.6, s.y - sun[1] * r * 0.6), new float[] { 0f, 0.3f, 1f },
                new Color[] { fade(new Color(255, 243, 223), a), fade(c, a), fade(new Color(23, 18, 14), a) },
                java.awt.MultipleGradientPaint.CycleMethod.NO_CYCLE));
        g.fill(circle(s.x, s.y, r));
        paintRings(g, s, rings, flat, turn, false, a);

        int moons = n.kids.size();
        if (moons > 0 && s.open < 0.95 && memberOfFocus(n) == n && n != view.focus()) {
            /* A crown of dots: this one has moons to open. */
            g.setColor(fade(new Color(214, 204, 190), a * 0.85 * (1 - s.open)));
            double d = (rings.isEmpty() ? r : rings.get(0)[1]) + 4;
            for (int i = 0; i < moons; i++) {
                double q = -Math.PI / 2 + (i - (moons - 1) / 2.0) * Math.min(0.42, 5.5 / moons);
                g.fill(circle(s.x + Math.cos(q) * d, s.y + Math.sin(q) * d, 1.4));
            }
        }
    }

    private static List<double[]> ringsOf(Node n, double r, double scale) {
        List<double[]> out = new ArrayList<>();
        for (PlanetaryRingBand b : n.body.getPlanetaryRingBands()) {
            if (b != null && b.hasGeometry() && (b.name == null || !b.name.toLowerCase(Locale.ROOT).contains("belt"))) {
                double k = scale / SystemOrbitGeometry.LIGHT_SECOND_METRES;
                out.add(new double[] { b.innerRadM.doubleValue() * k, b.outerRadM.doubleValue() * k });
            }
        }
        if (!out.isEmpty() && out.get(0)[1] < r * 1.6) {
            /* The planet is still a symbol, so its rings are too. */
            return List.of(new double[] { r * 1.35, r * 1.95 });
        }
        return out;
    }

    private static void paintRings(Graphics2D g, Spot s, List<double[]> rings, double flat, double turn, boolean behind, double a) {
        AffineTransform before = g.getTransform();
        g.translate(s.x, s.y);
        g.rotate(turn);
        g.scale(1, flat);
        for (double[] ring : rings) {
            double outer = ring[1];
            double inner = Math.min(outer, Math.max(ring[0], s.radius));
            Path2D half = new Path2D.Double(Path2D.WIND_EVEN_ODD);
            /* Arc2D angles run anticlockwise, so the lower half of the screen is 180 to 360. */
            half.append(new Arc2D.Double(-outer, -outer, 2 * outer, 2 * outer, behind ? 0 : 180, 180, Arc2D.OPEN), false);
            half.append(new Arc2D.Double(-inner, -inner, 2 * inner, 2 * inner, behind ? 180 : 0, -180, Arc2D.OPEN), true);
            half.closePath();
            /* Very wide rings are thin veils. */
            g.setColor(fade(RING, a * (outer > s.radius * 5 ? 0.16 : 0.6)));
            g.fill(half);
        }
        g.setTransform(before);
    }

    /** Direction of the star that lights a body, as seen in the picture. */
    private double[] sunward(Node n, OrreryCamera camera) {
        for (Node q = n.up; q != null; q = q.up) {
            Node star = q.star ? q : !q.leads.isEmpty() && q.leads.get(0).star ? q.leads.get(0) : null;
            if (star != null) {
                double[] v = Rot.times(camera.turn(), star.place[0] - n.place[0], star.place[1] - n.place[1],
                        star.place[2] - n.place[2]);
                double len = Math.sqrt(Rot.dot(v, v));
                if (len > 0) {
                    return new double[] { v[0] / len, v[1] / len };
                }
            }
        }
        return new double[] { -0.6, 0.6 };
    }

    private static Color colour(Node n) {
        if (n.star) {
            String type = n.body != null ? n.body.getStarType() : null;
            if (type == null || type.isBlank()) {
                type = n.body != null ? n.body.getAtmoOrType() : null;
            }
            return switch (type == null || type.isBlank() ? '?' : Character.toUpperCase(type.trim().charAt(0))) {
                case 'O' -> new Color(130, 175, 255);
                case 'B' -> new Color(175, 200, 255);
                case 'A', 'D', 'N' -> new Color(240, 245, 255);
                case 'F' -> new Color(255, 246, 224);
                case 'G' -> new Color(255, 233, 150);
                case 'K' -> new Color(255, 190, 110);
                case 'M' -> new Color(255, 122, 74);
                case 'L' -> new Color(216, 67, 46);
                case 'T' -> new Color(178, 58, 96);
                case 'Y' -> new Color(140, 66, 122);
                default -> new Color(255, 205, 100);
            };
        }
        String k = n.body != null && n.body.getPlanetClass() != null ? n.body.getPlanetClass().toLowerCase(Locale.ROOT) : "";
        if (k.contains("gas giant")) {
            return new Color(217, 166, 108);
        }
        if (k.contains("earth")) {
            return new Color(90, 168, 255);
        }
        if (k.contains("water")) {
            return new Color(75, 134, 217);
        }
        if (k.contains("ammonia")) {
            return new Color(196, 160, 92);
        }
        if (k.contains("metal")) {
            return new Color(185, 128, 88);
        }
        return k.contains("ic") && !k.contains("rock") ? new Color(169, 196, 212) : new Color(166, 148, 128);
    }

    private static final class Mark {
        double x;
        double y;
        double radius;
        boolean outside;
        Node body;
        Node on;
    }

    /** The body, or the nearest thing in the picture that holds it; pinned to the edge when it is out of view. */
    private Mark mark(Integer id) {
        Node n = id != null ? view.orrery().node(id.intValue()) : null;
        if (n == null) {
            return null;
        }
        Node on = n;
        while (on.up != null && (spots.get(on) == null || spots.get(on).alpha < 0.3)) {
            on = on.up;
        }
        Spot s = spots.get(on);
        Mark m = new Mark();
        m.body = n;
        m.on = on;
        m.radius = s.radius;
        double top = view.frame().midY() - view.frame().halfH();
        m.x = Math.max(16, Math.min(getWidth() - 16, s.x));
        m.y = Math.max(top, Math.min(view.frame().midY() + view.frame().halfH(), s.y));
        m.outside = s.x < 0 || s.x > getWidth() || s.y < 0 || s.y > getHeight();
        if (!m.outside) {
            m.x = s.x;
            m.y = s.y;
        }
        return m;
    }

    private static void paintTarget(Graphics2D g, Mark t) {
        double r = Math.max(10, Math.min(36, t.radius + 6));
        g.setColor(TARGET);
        g.setStroke(new BasicStroke(2f));
        for (int i = 0; i < 4; i++) {
            int sx = i % 2 == 0 ? -1 : 1;
            int sy = i < 2 ? -1 : 1;
            Path2D corner = new Path2D.Double();
            corner.moveTo(t.x + sx * r, t.y + sy * (r - 6));
            corner.lineTo(t.x + sx * r, t.y + sy * r);
            corner.lineTo(t.x + sx * (r - 6), t.y + sy * r);
            g.draw(corner);
        }
    }

    private void paintShip(Graphics2D g, FontMetrics fm, Mark s, boolean atTarget, List<Rectangle2D> taken) {
        double y = s.y - (s.outside ? 0 : Math.min(30, s.radius)) - 5;
        Path2D arrow = new Path2D.Double();
        arrow.moveTo(s.x, y - 13);
        arrow.lineTo(s.x + 7.5, y);
        arrow.lineTo(s.x - 7.5, y);
        arrow.closePath();
        g.setColor(SHIP_FILL);
        g.fill(arrow);
        g.setColor(SHIP_EDGE);
        g.setStroke(new BasicStroke(1.5f));
        g.draw(arrow);
        taken.add(new Rectangle2D.Double(s.x - 9, y - 15, 18, 17));
        if (s.outside && !atTarget) {
            String where = "You are at " + s.body;
            int w = fm.stringWidth(where);
            double x = s.x > getWidth() / 2.0 ? s.x - 12 - w : s.x + 12;
            text(g, where, x, y, SHIP_FILL, 1);
            taken.add(new Rectangle2D.Double(x, y - fm.getAscent(), w, fm.getHeight()));
        }
    }

    private void paintNames(Graphics2D g, FontMetrics fm, List<Spot> bodies, double alpha, List<Hit> found,
            List<Rectangle2D> taken) {
        if (alpha <= 0) {
            return;
        }
        for (Spot s : bodies) {
            if (s.alpha > 0.3) {
                taken.add(new Rectangle2D.Double(s.x - s.radius, s.y - s.radius, 2 * s.radius, 2 * s.radius));
            }
        }
        Node focus = view.focus();
        List<Node> named = new ArrayList<>();
        if (focus.name != null) {
            named.add(focus);
        }
        named.addAll(focus.kids);
        named.sort(Comparator.comparingInt((Node n) -> n == hovered || isSelected(n) ? 0 : n == focus || n.star ? 1 : 2));
        int size = fm.getAscent();
        for (Node n : named) {
            Spot s = spots.get(n);
            if (s == null || s.x < 0 || s.x > getWidth() || s.y < 0 || s.y > getHeight() || view.age(n, System.nanoTime()) < 0.2) {
                continue;
            }
            String name = nameTag(n, focus);
            boolean bio = n != focus && hasBiology(n);
            double w = fm.stringWidth(name) + (bio ? size + 3 : 0);
            double h = fm.getHeight();
            double r = s.radius;
            if (n.name == null) {
                r = n.leads.stream().mapToDouble(k -> spots.get(k).radius * 1.15).sum();
            } else if (!n.star && n.body != null && !n.body.getPlanetaryRingBands().isEmpty()) {
                r *= 1.95;
            }
            if (view.target() != null && view.target().intValue() == n.id) {
                r = Math.max(r, 13);
            }
            Rectangle2D spot = freeSpot(s.x, s.y, r, w, h, taken);
            if (spot == null) {
                continue;
            }
            taken.add(spot);
            found.add(new Hit(spot, n, null));
            double dx = Math.max(spot.getMinX(), Math.min(spot.getMaxX(), s.x));
            double dy = Math.max(spot.getMinY(), Math.min(spot.getMaxY(), s.y));
            double d = Math.hypot(dx - s.x, dy - s.y);
            double dim = Math.max(0.35, lit(n));
            if (d > r + 12) {
                g.setColor(fade(RING, alpha * 0.5 * lit(n)));
                g.setStroke(new BasicStroke(1f));
                g.draw(new Line2D.Double(s.x + (dx - s.x) * (r + 2) / d, s.y + (dy - s.y) * (r + 2) / d, dx, dy));
            }
            double x = spot.getX();
            double base = spot.getY() + fm.getAscent();
            if (bio) {
                if (leaf == null || leaf.getIconHeight() != size) {
                    leaf = new LeafIcon(size, size);
                }
                Graphics2D gl = (Graphics2D) g.create();
                gl.setComposite(java.awt.AlphaComposite.SrcOver.derive((float) (alpha * dim)));
                leaf.paintIcon(this, gl, (int) x, (int) Math.round(base - size + 1));
                gl.dispose();
                x += size + 3;
            }
            text(g, name, x, base, n == hovered || isSelected(n) ? Color.WHITE : bio ? BIO_TEXT : EdoUi.User.MAIN_TEXT,
                    alpha * dim);
        }
    }

    /** A dotted ring where empty space is drawn shorter than it is; no words, they cluttered the view. */
    private void paintGaps(Graphics2D g, OrreryCamera camera, double alpha) {
        Node focus = view.focus();
        if (alpha <= 0) {
            return;
        }
        for (Orrery.Gap gap : focus.gaps) {
            int steps = 72;
            double mark = gap.markLs() * focus.size;
            double[][] ring = new double[steps][];
            Path2D line = new Path2D.Double();
            for (int i = 0; i < steps; i++) {
                double a = Math.PI * 2 * i / steps;
                double[] v = Rot.times(focus.familyPlane, Math.cos(a) * mark, Math.sin(a) * mark, 0);
                ring[i] = camera.project(new double[] { focus.shown[0] + v[0], focus.shown[1] + v[1], focus.shown[2] + v[2] },
                        view.frame());
                if (i == 0) {
                    line.moveTo(ring[i][0], ring[i][1]);
                } else {
                    line.lineTo(ring[i][0], ring[i][1]);
                }
            }
            line.closePath();
            g.setColor(fade(GAP_MARK, alpha * 0.7));
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1, new float[] { 2, 7 }, 0));
            g.draw(line);
        }
    }

    private boolean isSelected(Node n) {
        return selected != null && selected.intValue() == n.id;
    }

    private static boolean hasBiology(Node n) {
        return n.body != null && n.name != null && n.body.showsExobiologyLeafIndicator()
                || n.kids.stream().anyMatch(OrreryPanel::hasBiology);
    }

    private static int planets(Node n) {
        int own = 0;
        for (Node k : n.kids) {
            own += k.star || k.name == null ? planets(k) : 1;
        }
        return own;
    }

    private static String nameTag(Node n, Node focus) {
        StringBuilder sb = new StringBuilder(Orrery.label(n));
        if (n == focus) {
            return sb.toString();
        }
        int planets = n.star || n.leads.stream().anyMatch(k -> k.star) ? planets(n) : 0;
        if (planets > 0 && focus.up == null && focus.name == null) {
            sb.append(", ").append(planets).append(planets == 1 ? " planet" : " planets");
        }
        long tilt = Math.round(n.tiltDegrees());
        if (tilt > 4 && n.measured) {
            sb.append(", ").append(tilt).append("° tilt");
        }
        return sb.toString();
    }

    /** The nearest place beside a body where a name covers nothing. */
    private Rectangle2D freeSpot(double x, double y, double r, double w, double h, List<Rectangle2D> taken) {
        int[] around = { 0, 180, 45, -45, 135, -135, 90, -90, 22, -22, 158, -158 };
        for (int away : new int[] { 5, 18, 34, 52, 74, 98 }) {
            for (int deg : around) {
                double c = Math.cos(Math.toRadians(deg));
                double s = Math.sin(Math.toRadians(deg));
                double px = x + c * (r + away);
                double py = y + s * (r + away);
                Rectangle2D b = new Rectangle2D.Double(Math.abs(c) < 0.1 ? px - w / 2 : c > 0 ? px : px - w,
                        Math.abs(deg) == 90 ? s > 0 ? py : py - h : py - h / 2, w, h);
                if (b.getMinX() > 2 && b.getMaxX() < getWidth() - 2 && b.getMinY() > 2
                        && b.getMaxY() < getHeight() - h && taken.stream().noneMatch(b::intersects)) {
                    return b;
                }
            }
        }
        return null;
    }

    /** Where you are, along the top; and what to light up. */
    private void paintControls(Graphics2D g, FontMetrics fm, List<Hit> found, List<Rectangle2D> taken) {
        double y = GAP + fm.getAscent();
        double right = getWidth() - GAP;
        right = button(g, fm, "Show: " + FILTERS.get(filter).name(), right, y, filter != 0, found, taken,
                () -> filter = (filter + 1) % FILTERS.size());
        double x = GAP;
        List<Node> chain = OrreryView.chain(view.focus());
        for (int i = 0; i < chain.size(); i++) {
            Node n = chain.get(i);
            boolean last = i == chain.size() - 1;
            String s = (i > 0 ? "› " : "") + (n.up == null && n.name != null && !last ? "System" : Orrery.label(n));
            int w = fm.stringWidth(s);
            text(g, s, x, y, last ? Color.WHITE : EdoUi.User.MAIN_TEXT, 1);
            Rectangle2D area = new Rectangle2D.Double(x - 3, y - fm.getAscent() - 3, w + 6, fm.getHeight() + 6);
            taken.add(area);
            if (!last) {
                found.add(new Hit(area, n, () -> view.open(n, System.nanoTime())));
            }
            x += w + 8;
        }
        Node followed = view.followed();
        if (!view.following() && followed != null && followed != view.focus()) {
            /* Under the other button when the path needs the room. */
            boolean fits = x + fm.stringWidth("Follow me") + 12 < right - GAP;
            button(g, fm, "Follow me", fits ? right - GAP : getWidth() - GAP, fits ? y : y + fm.getHeight() + GAP, true, found, taken, () -> view.follow(System.nanoTime()));
        }
        Node about = hovered != null ? hovered : selected != null ? view.orrery().node(selected.intValue()) : null;
        if (about != null) {
            double ty = y;
            for (String s : wrap(describe(about), fm, getWidth() - 2 * GAP)) {
                ty += fm.getHeight();
                text(g, s, GAP, ty, Color.WHITE, 1);
                taken.add(new Rectangle2D.Double(GAP, ty - fm.getAscent(), fm.stringWidth(s), fm.getHeight()));
            }
        }
    }

    private double button(Graphics2D g, FontMetrics fm, String s, double right, double y, boolean on, List<Hit> found,
            List<Rectangle2D> taken, Runnable action) {
        int w = fm.stringWidth(s);
        Rectangle2D area = new Rectangle2D.Double(right - w - 12, y - fm.getAscent() - 3, w + 12, fm.getHeight() + 6);
        g.setColor(on ? fade(EdoUi.User.MAIN_TEXT, 0.3) : EdoUi.Internal.BLACK_ALPHA_80);
        g.fill(area);
        g.setColor(EdoUi.User.MAIN_TEXT);
        g.setStroke(new BasicStroke(1f));
        g.draw(area);
        text(g, s, area.getX() + 6, y, EdoUi.User.MAIN_TEXT, 1);
        found.add(new Hit(area, null, action));
        taken.add(area);
        return area.getX();
    }

    private static List<String> wrap(String s, FontMetrics fm, int width) {
        List<String> out = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String part : s.split("(?<=, )")) {
            if (line.length() > 0 && fm.stringWidth(line + part) > width) {
                out.add(line.toString());
                line.setLength(0);
            }
            line.append(part);
        }
        out.add(line.toString());
        return out;
    }

    static String describe(Node n) {
        List<String> parts = new ArrayList<>();
        parts.add(Orrery.label(n));
        BodyInfo b = n.name != null ? n.body : null;
        if (b != null) {
            if (n.star) {
                parts.add(b.getStarType() != null && !b.getStarType().isBlank() ? "class " + b.getStarType() + " star" : "star");
            } else if (b.getPlanetClass() != null && !b.getPlanetClass().isBlank()) {
                parts.add(b.getPlanetClass());
            }
        }
        if (n.up != null) {
            if (n.measured) {
                String host = n.up.name != null ? n.up.name : n.up.up == null ? "the system's centre" : "the centre of " + Orrery.label(n.up);
                parts.add("orbits " + host + " at " + distance(n.semiMajorLs));
                if (n.tiltDegrees() > 2) {
                    parts.add("tilted " + Math.round(n.tiltDegrees()) + "°");
                }
                if (n.eccentricity > 0.04) {
                    parts.add(String.format(Locale.US, "eccentricity %.2f", Double.valueOf(n.eccentricity)));
                }
            } else {
                parts.add("orbit not scanned yet");
            }
        }
        if (b != null && Double.isFinite(b.getDistanceLs()) && b.getDistanceLs() >= 1) {
            parts.add(String.format(Locale.US, "%,.0f Ls from arrival", Double.valueOf(b.getDistanceLs())));
        }
        if (b != null && !n.star) {
            Integer bio = b.getNumberOfBioSignals();
            if (bio != null && bio.intValue() > 0) {
                parts.add(bio + (bio.intValue() == 1 ? " biological signal" : " biological signals"));
            }
            if (b.isLandable()) {
                parts.add("landable");
            }
            if (FILTERS.get(3).shows().test(b)) {
                parts.add("terraformable");
            }
        }
        return String.join(", ", parts);
    }

    static String distance(double ls) {
        if (ls >= 10) {
            return String.format(Locale.US, "%,.0f Ls", Double.valueOf(ls));
        }
        if (ls >= 0.05) {
            return String.format(Locale.US, ls >= 1 ? "%.2f Ls" : "%.3f Ls", Double.valueOf(ls));
        }
        return String.format(Locale.US, "%,.0f km", Double.valueOf(ls * 299792.458));
    }

    private void paintRuler(Graphics2D g, FontMetrics fm, OrreryCamera camera) {
        double longest = Math.min(110, getWidth() / 4.0);
        double perLs = camera.scale() * view.focus().size;
        boolean km = longest / perLs < 0.02;
        double unit = km ? perLs / 299792.458 : perLs;
        double most = longest / unit;
        double ten = Math.pow(10, Math.floor(Math.log10(most)));
        double n = 5 * ten <= most ? 5 * ten : 2 * ten <= most ? 2 * ten : ten;
        double w = n * unit;
        double y = getHeight() - GAP;
        Path2D bar = new Path2D.Double();
        bar.moveTo(GAP, y - 5);
        bar.lineTo(GAP, y);
        bar.lineTo(GAP + w, y);
        bar.lineTo(GAP + w, y - 5);
        g.setColor(EdoUi.Internal.MENU_FG_LIGHT);
        g.setStroke(new BasicStroke(1.5f));
        g.draw(bar);
        String s = (n >= 1 ? String.format(Locale.US, "%,.0f", Double.valueOf(n)) : String.valueOf((float) n)) + (km ? " km" : " Ls")
                + switch (view.focus().gaps.size()) {
                case 0 -> "";
                case 1 -> " inside the dotted ring";
                default -> " inside the inner dotted ring";
                };
        text(g, s, GAP + w + 7, y, EdoUi.Internal.MENU_FG_LIGHT, 1);
        if (playFrom != null && epoch != null) {
            String t = elapsed(Duration.between(playFrom, epoch));
            text(g, t, getWidth() - GAP - fm.stringWidth(t), y, EdoUi.User.MAIN_TEXT, 1);
        }
    }

    static String elapsed(Duration d) {
        double days = Math.max(0, d.toMillis() / 86_400_000.0);
        return days >= 365 ? String.format(Locale.US, "T+%.1f years", Double.valueOf(days / 365.25))
                : String.format(Locale.US, days >= 10 ? "T+%.0f days" : "T+%.1f days", Double.valueOf(days));
    }

    /** The real place on the family's plane, in light seconds from its middle, of a point in the picture. */
    private double[] onPlane(Point p, OrreryCamera camera) {
        double flat = Math.max(0.15, Math.cos(Math.toRadians(view.leanDegrees())));
        double[] middle = camera.project(view.focus().shown, view.frame());
        double x = (p.x - middle[0]) / camera.scale();
        double y = (p.y - middle[1]) / flat / camera.scale();
        double drawn = Math.hypot(x, y);
        double k = drawn > 0 ? view.focus().realLs(drawn) / drawn : 1;
        return new double[] { x * k, y * k };
    }

    /** Right drag: distance along the family's plane. */
    private void paintMeasure(Graphics2D g, OrreryCamera camera) {
        double[] a = onPlane(press, camera);
        double[] b = onPlane(measureTo, camera);
        double ls = Math.hypot(a[0] - b[0], a[1] - b[1]);
        g.setColor(Color.WHITE);
        g.setStroke(new BasicStroke(1.5f));
        g.draw(new Line2D.Double(press, measureTo));
        text(g, distance(ls), measureTo.x + 10, measureTo.y - 6, Color.WHITE, 1);
    }

    private static Ellipse2D circle(double x, double y, double r) {
        return new Ellipse2D.Double(x - r, y - r, 2 * r, 2 * r);
    }

    private static Color fade(Color c, double alpha) {
        return EdoUi.withAlpha(c, (int) Math.round(255 * Math.max(0, Math.min(1, alpha))));
    }

    private static void text(Graphics2D g, String s, double x, double y, Color c, double alpha) {
        g.setColor(fade(Color.BLACK, alpha * 0.65));
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                if (dx != 0 || dy != 0) {
                    g.drawString(s, (float) x + dx, (float) y + dy);
                }
            }
        }
        g.setColor(fade(c, alpha));
        g.drawString(s, (float) x, (float) y);
    }

    OrreryView viewForTests() {
        return view;
    }

    List<String> namesForTests() {
        return hits.stream().filter(h -> h.node() != null && h.action() == null && h.area() instanceof Rectangle2D)
                .map(h -> Orrery.label(h.node())).toList();
    }

    Point placeForTests(int id) {
        Spot s = spots.get(view.orrery().node(id));
        return new Point((int) Math.round(s.x), (int) Math.round(s.y));
    }
}
