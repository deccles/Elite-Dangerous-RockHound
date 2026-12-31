package org.dce.ed.systemmap.orrery;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.dce.ed.systemmap.orrery.Orrery.Node;

/**
 * Which family of bodies the map shows, and how the camera gets there. There is no zoom level to manage: the camera
 * always rests on one whole family.
 * <ul>
 * <li>New scans never move it, except to widen when something farther out turns up.</li>
 * <li>A new target or approach always moves it, even after the player has looked elsewhere.</li>
 * </ul>
 * Times are {@link System#nanoTime()}. Use from the event thread only.
 */
final class OrreryView {

    private static final double FLY_MS = 1300;
    private static final double PASS_THROUGH_MS = 900;
    private static final double ADJUST_MS = 500;
    private static final double FADE_MS = 500;

    private record Hop(OrreryCamera from, int toNode, long start, double ms) {
    }

    private Orrery orrery;
    private Object system;
    private int focus;
    private double leanDegrees = 55;
    private double yaw;
    private OrreryCamera.Frame frame = new OrreryCamera.Frame(200, 150, 180, 120);
    private OrreryCamera camera;
    private Hop hop;
    private final Deque<Integer> stops = new ArrayDeque<>();
    private final Map<Integer, Long> born = new HashMap<>();
    private boolean following = true;
    private boolean animate = true;
    private Integer ship;
    private Integer target;
    /** A target or approach that is not on the map yet; the camera goes there once it is. */
    private Integer awaited;
    private boolean awaitedIsApproach;

    Orrery orrery() {
        return orrery;
    }

    Node focus() {
        Node n = orrery != null ? orrery.node(focus) : null;
        return n != null || orrery == null ? n : orrery.root();
    }

    Integer ship() {
        return ship;
    }

    Integer target() {
        return target;
    }

    double leanDegrees() {
        return leanDegrees;
    }

    boolean following() {
        return following;
    }

    /** Off while nobody can see the map, so it is already in place when it is opened. */
    void setAnimated(boolean on) {
        animate = on;
    }

    void clear() {
        orrery = null;
        system = null;
        hop = null;
        stops.clear();
        born.clear();
        ship = null;
        target = null;
        awaited = null;
        following = true;
    }

    /** Fresh data. Stays on the same family, at the same angle. */
    void setOrrery(Orrery next, Object systemKey, Integer shipAt, Integer targetAt, long now) {
        boolean newSystem = orrery == null || !systemKey.equals(system);
        Orrery before = orrery;
        orrery = next;
        ship = shipAt;
        target = targetAt;
        if (newSystem) {
            system = systemKey;
            hop = null;
            stops.clear();
            born.clear();
            awaited = null;
            following = true;
            focus = next.root().id;
            yaw = 0;
            yaw = OrreryCamera.bestYaw(next.root(), lean(), 0, OrreryCamera.look(next.root(), lean(), 0));
            camera = resting();
            return;
        }
        for (Node n : next.nodes()) {
            if (before.node(n.id) == null) {
                born.put(Integer.valueOf(n.id), Long.valueOf(now));
            }
        }
        if (next.node(focus) == null) {
            /* The centre can turn into its lone star, or the other way round, as scans arrive. */
            Node old = before.node(focus);
            Node host = old != null && old.name != null ? nodeNamed(old.name) : null;
            focus = host != null ? host.id : next.root().id;
        }
        stops.removeIf(id -> next.node(id.intValue()) == null);
        if (hop == null) {
            settleOn(now);
        }
        if (awaited != null && next.node(awaited.intValue()) != null) {
            int id = awaited.intValue();
            boolean approach = awaitedIsApproach;
            awaited = null;
            goTo(approach ? closeUp(next.node(id)) : holder(next.node(id)), now);
        }
    }

    private Node nodeNamed(String name) {
        return orrery.nodes().stream().filter(n -> name.equals(n.name)).findFirst().orElse(null);
    }

    void setFrame(OrreryCamera.Frame f) {
        if (f.equals(frame)) {
            return;
        }
        frame = f;
        if (orrery != null && hop == null) {
            camera = resting();
        }
    }

    OrreryCamera.Frame frame() {
        return frame;
    }

    private double lean() {
        return Math.toRadians(Math.max(0, Math.min(88, leanDegrees)));
    }

    private OrreryCamera resting() {
        return OrreryCamera.fit(focus(), lean(), yaw, frame);
    }

    /** Follows a family as it drifts along its own orbit, and widens gently when it has grown. */
    private void settleOn(long now) {
        OrreryCamera rest = resting();
        OrreryCamera carried = new OrreryCamera(rest.at(), camera.scale(), camera.turn());
        if (!animate || carried.looksLike(rest)) {
            camera = rest;
        } else {
            camera = carried;
            hop = new Hop(camera, focus, now, ADJUST_MS);
        }
    }

    /** The player leans the view or turns it by hand. */
    void setAngle(double degrees, double yawRad) {
        leanDegrees = degrees;
        yaw = yawRad;
        if (orrery != null) {
            hop = null;
            stops.clear();
            camera = resting();
        }
    }

    double yaw() {
        return yaw;
    }

    /** The player picked a family to look at. */
    void open(Node family, long now) {
        following = false;
        goTo(family, now);
    }

    /** Back out to the family this one belongs to. */
    boolean out(long now) {
        Node n = focus();
        if (n == null || n.up == null) {
            return false;
        }
        open(n.up, now);
        return true;
    }

    void targeted(int bodyId, long now) {
        moveFor(bodyId, false, now);
    }

    void approached(int bodyId, long now) {
        moveFor(bodyId, true, now);
    }

    private void moveFor(int bodyId, boolean approach, long now) {
        if (orrery == null) {
            return;
        }
        following = true;
        Node n = orrery.node(bodyId);
        if (n == null) {
            awaited = Integer.valueOf(bodyId);
            awaitedIsApproach = approach;
            return;
        }
        awaited = null;
        goTo(approach ? closeUp(n) : holder(n), now);
    }

    /** Where the map would be if the player had not looked elsewhere. */
    Node followed() {
        if (orrery == null) {
            return null;
        }
        Node to = target != null ? orrery.node(target.intValue()) : null;
        if (to != null && !target.equals(ship)) {
            return holder(to);
        }
        Node at = ship != null ? orrery.node(ship.intValue()) : null;
        return at == null || at.star && to == null ? orrery.root() : closeUp(at);
    }

    void follow(long now) {
        following = true;
        goTo(followed(), now);
    }

    private static Node closeUp(Node n) {
        return n.kids.isEmpty() ? holder(n) : n;
    }

    private static Node holder(Node n) {
        return n.up != null ? n.up : n;
    }

    private void goTo(Node to, long now) {
        if (to == null) {
            return;
        }
        Node from = focus();
        if (to.id == from.id && stops.isEmpty()) {
            focus = to.id;
            return;
        }
        List<Node> a = chain(from);
        List<Node> b = chain(to);
        int n = 0;
        while (n < a.size() && n < b.size() && a.get(n) == b.get(n)) {
            n++;
        }
        focus = to.id;
        stops.clear();
        if (!animate) {
            hop = null;
            yaw = OrreryCamera.bestYaw(to, lean(), yaw, camera.turn());
            camera = resting();
            return;
        }
        if (n > 0 && a.get(n - 1) != from && a.get(n - 1) != to) {
            stops.add(Integer.valueOf(a.get(n - 1).id));
        }
        stops.add(Integer.valueOf(to.id));
        nextStop(now);
    }

    static List<Node> chain(Node n) {
        List<Node> out = new ArrayList<>();
        for (Node q = n; q != null; q = q.up) {
            out.add(0, q);
        }
        return out;
    }

    private void nextStop(long now) {
        Integer id = stops.poll();
        if (id == null) {
            hop = null;
            return;
        }
        yaw = OrreryCamera.bestYaw(orrery.node(id.intValue()), lean(), yaw, camera.turn());
        hop = new Hop(camera, id.intValue(), now, stops.isEmpty() ? FLY_MS : PASS_THROUGH_MS);
    }

    /** The camera at this moment. */
    OrreryCamera camera(long now) {
        born.values().removeIf(t -> (now - t.longValue()) / 1e6 >= FADE_MS);
        if (hop != null) {
            Node to = orrery.node(hop.toNode());
            if (to == null) {
                hop = null;
                settleOn(now);
                return camera;
            }
            double u = Math.max(0, Math.min(1, (now - hop.start()) / 1e6 / hop.ms()));
            OrreryCamera end = OrreryCamera.fit(to, lean(), yaw, frame);
            camera = u >= 1 ? end : hop.from().towards(end, u);
            if (u >= 1) {
                nextStop(now);
            }
        }
        return camera;
    }

    /** 0 while flying, rising to 1 as the camera arrives: names would only be a blur before that. */
    double namesVisible(long now) {
        if (hop == null) {
            return 1;
        }
        if (hop.ms() == ADJUST_MS) {
            return 1;
        }
        return stops.isEmpty() ? smooth((now - hop.start()) / 1e6 / hop.ms(), 0.75, 1) : 0;
    }

    /** 0 to 1 while a newly scanned body appears. */
    double age(Node n, long now) {
        Long t = born.get(Integer.valueOf(n.id));
        if (t == null || !animate) {
            return 1;
        }
        double u = Math.min(1, (now - t.longValue()) / 1e6 / FADE_MS);
        return Math.max(0, u);
    }

    boolean moving() {
        return hop != null || !born.isEmpty() && animate;
    }

    static double smooth(double x, double a, double b) {
        double t = Math.max(0, Math.min(1, (x - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }
}
