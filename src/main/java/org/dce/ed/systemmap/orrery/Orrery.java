package org.dce.ed.systemmap.orrery;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.dce.ed.state.BodyInfo;
import org.dce.ed.util.SystemOrbitGeometry;

/**
 * Where every body of a system really is, as a tree of orbits. All lengths are light seconds.
 * <p>
 * How the journal's orbital elements nest was worked out by comparing computed distances with the
 * {@code DistanceFromArrivalLS} the game logs, which they reproduce to 0.02 Ls:
 * <ul>
 * <li>Each orbit's angles are measured in its parent's frame, not in one plane shared by the system.</li>
 * <li>Mean anomaly runs backwards relative to the other angles.</li>
 * <li>What circles a body starts from that body's orbit frame turned by its axial tilt, so moons follow the equator.</li>
 * <li>Around a shared centre, the two bodies that make it use the centre's own frame. Anything else circling it uses
 * the frame of the innermost one's orbit.</li>
 * </ul>
 */
public final class Orrery {

    static final int PATH_SEGMENTS = 128;

    /** A body, or the shared centre that two or more bodies circle. */
    public static final class Node {
        final int id;
        /** {@code null} for a shared centre and for a parent that is not scanned yet. */
        final BodyInfo body;
        final boolean star;
        final String name;
        Node up;
        final List<Node> kids = new ArrayList<>();
        /** For a shared centre: the bodies that stand for it when it is seen from afar. */
        List<Node> leads = List.of();

        double semiMajorLs;
        double eccentricity;
        double meanAnomalyRad;
        double periodSec = Double.NaN;
        /** False when part of the orbit had to be guessed because it is not scanned. */
        boolean measured;
        /** True when this body's place is known from scans all the way up to the system's centre. */
        boolean exact;

        /** Frame this orbit's angles are measured in, the orbit's own frame, and the frame its children use. */
        double[][] base = Rot.IDENTITY;
        double[][] orbit = Rot.IDENTITY;
        double[][] frame = Rot.IDENTITY;
        /** The plane this node's family is shown against. */
        double[][] familyPlane = Rot.IDENTITY;
        final double[] place = new double[3];
        /** Offset from the parent. */
        double[] offset = new double[3];
        private double[][] path;
        final double[] shown = new double[3];
        /** How much closer to its parent it is drawn than its sisters inside a shortened gap. */
        private double shrink = 1;
        /** How much smaller than life its orbit, itself and all that circles it are drawn. */
        double size = 1;
        /** Empty stretches of this family drawn shorter than life, from the inside out. */
        List<Gap> gaps = List.of();
        /** Pairs of drawn and real distance from this node, rising; between them distances are in proportion. */
        private double[][] ladder = { { 0, 0 } };

        Node(int id, BodyInfo body, boolean star, String name) {
            this.id = id;
            this.body = body;
            this.star = star;
            this.name = name;
        }

        double farLs() {
            return semiMajorLs * (1 + eccentricity);
        }

        double nearLs() {
            return semiMajorLs * (1 - eccentricity);
        }

        double radiusLs() {
            Double r = body != null ? body.getRadius() : null;
            return r != null && r.doubleValue() > 0 ? r.doubleValue() / SystemOrbitGeometry.LIGHT_SECOND_METRES : 0;
        }

        double axialTilt() {
            Double t = body != null ? body.getAxialTilt() : null;
            return t != null && Double.isFinite(t.doubleValue()) ? t.doubleValue() : 0;
        }

        /** The whole ellipse, relative to the parent. */
        double[][] path() {
            if (path == null) {
                double[][] p = new double[PATH_SEGMENTS + 1][];
                for (int i = 0; i <= PATH_SEGMENTS; i++) {
                    p[i] = Rot.times(orbit, inOrbit(Math.PI * 2 * i / PATH_SEGMENTS));
                }
                path = p;
            }
            return path;
        }

        double shownFarLs() {
            return farLs() * size;
        }

        double shownNearLs() {
            return nearLs() * size;
        }

        /** The real distance from this node of something drawn {@code shownLs} away from it. */
        double realLs(double drawnLs) {
            double shownLs = drawnLs / size;
            for (int i = 1; i < ladder.length; i++) {
                double[] a = ladder[i - 1];
                double[] b = ladder[i];
                if (shownLs <= b[0]) {
                    return b[0] > a[0] ? a[1] + (b[1] - a[1]) * (shownLs - a[0]) / (b[0] - a[0]) : a[1];
                }
            }
            double[] last = ladder[ladder.length - 1];
            return last[0] > 0 ? shownLs * last[1] / last[0] : shownLs;
        }

        /** Height above the parent's family plane. */
        double heightOf(double[] offsetFromParent) {
            return Rot.dot(offsetFromParent, Rot.up(up.familyPlane));
        }

        /** Tilt against the plane the parent's family is shown in, 0 to 90 degrees. */
        double tiltDegrees() {
            if (up == null) {
                return 0;
            }
            double c = Math.abs(Rot.dot(Rot.up(orbit), Rot.up(up.familyPlane)));
            return Math.toDegrees(Math.acos(Math.min(1, c)));
        }

        private double[] inOrbit(double eccentricAnomaly) {
            return new double[] { semiMajorLs * (Math.cos(eccentricAnomaly) - eccentricity),
                    semiMajorLs * Math.sqrt(1 - eccentricity * eccentricity) * Math.sin(eccentricAnomaly), 0 };
        }

        private double[] nowInOrbit() {
            double m = meanAnomalyRad;
            double e = m;
            for (int i = 0; i < 20; i++) {
                e -= (e - eccentricity * Math.sin(e) - m) / (1 - eccentricity * Math.cos(e));
            }
            return inOrbit(e);
        }

        @Override
        public String toString() {
            return name != null ? name : "#" + id;
        }
    }

    /**
     * An empty stretch between orbits that is drawn shorter than it is.
     *
     * @param markLs where to mark it, before the size of the whole family is applied
     */
    record Gap(double markLs) {
    }

    /** A family whose outermost orbit is more than this many times its innermost would lose the inner one to a dot. */
    private static final double WIDEST = 25;
    /** A shortened gap still leaves the next orbit this many times farther out. */
    private static final double LEAST_GAP = 1.6;

    private final Node root;
    private final Map<Integer, Node> nodes;

    private Orrery(Node root, Map<Integer, Node> nodes) {
        this.root = root;
        this.nodes = nodes;
    }

    /** The system's centre: the star itself when it stands alone. */
    Node root() {
        return root;
    }

    Node node(int id) {
        return nodes.get(Integer.valueOf(id));
    }

    Collection<Node> nodes() {
        return nodes.values();
    }

    /** Body centres in metres, only for bodies whose whole chain of orbits is scanned. */
    public Map<Integer, double[]> exactPlacesMetres() {
        Map<Integer, double[]> out = new HashMap<>();
        for (Node n : nodes.values()) {
            if (n.exact && n.id != Builder.CENTRE) {
                double k = SystemOrbitGeometry.LIGHT_SECOND_METRES;
                out.put(Integer.valueOf(n.id), new double[] { n.place[0] * k, n.place[1] * k, n.place[2] * k });
            }
        }
        return out;
    }

    /** @return {@code null} when there is nothing to show */
    public static Orrery build(Map<Integer, BodyInfo> bodies, Instant when) {
        return new Builder(bodies, when != null ? when : Instant.now()).build();
    }

    private static final class Builder {
        /** Stands for the system's centre when no single body does. No journal body has it. */
        private static final int CENTRE = Integer.MIN_VALUE;

        private final Map<Integer, BodyInfo> bodies;
        private final Instant when;
        private final Map<Integer, Node> nodes = new TreeMap<>();
        private final Map<Integer, Integer> parents = new HashMap<>();

        Builder(Map<Integer, BodyInfo> bodies, Instant when) {
            this.bodies = bodies != null ? bodies : Map.of();
            this.when = when;
        }

        Orrery build() {
            for (Map.Entry<Integer, BodyInfo> e : new ArrayList<>(bodies.entrySet())) {
                BodyInfo b = e.getValue();
                if (e.getKey() == null || b == null || SystemOrbitGeometry.isPlanetaryRingMapBody(b)) {
                    continue;
                }
                boolean centre = b.isScanBarycentreRow();
                nodes.put(e.getKey(), new Node(e.getKey().intValue(), b, !centre && SystemOrbitGeometry.isMapStellarBody(b),
                        centre ? null : shortName(b)));
            }
            if (nodes.values().stream().noneMatch(n -> n.name != null)) {
                return null;
            }
            for (Node n : List.copyOf(nodes.values())) {
                readParents(n);
            }
            for (Node n : List.copyOf(nodes.values())) {
                if (!parents.containsKey(Integer.valueOf(n.id)) && n.name != null && !n.star) {
                    Integer host = hostByName(n);
                    if (host != null) {
                        parents.put(Integer.valueOf(n.id), host);
                    }
                }
            }
            Node root = hang();
            readOrbits(root);
            Map<Integer, Node> kept = new TreeMap<>();
            prune(root, kept);
            root.exact = true;
            settle(root);
            shorten(root);
            show(root);
            nameCentres(root);
            return new Orrery(root, kept);
        }

        private static String shortName(BodyInfo b) {
            String full = b.getBodyName();
            if (full == null || full.isBlank()) {
                full = b.getShortName();
            }
            if (full == null || full.isBlank()) {
                return "?";
            }
            full = full.trim();
            String system = b.getStarSystem();
            if (system != null && !system.isBlank() && full.regionMatches(true, 0, system.trim(), 0, system.trim().length())) {
                String rest = full.substring(system.trim().length()).trim();
                return rest.isEmpty() ? "Star" : rest;
            }
            return full;
        }

        /** Parents run from the innermost outwards, so one body also tells where the centres above it belong. */
        private void readParents(Node n) {
            int child = n.id;
            for (String ref : n.body.getJournalParentRefs()) {
                int colon = ref != null ? ref.indexOf(':') : -1;
                if (colon < 0) {
                    return;
                }
                int parent;
                try {
                    parent = Integer.parseInt(ref.substring(colon + 1).trim());
                } catch (NumberFormatException e) {
                    return;
                }
                boolean centre = "null".equalsIgnoreCase(ref.substring(0, colon).trim());
                if (parent == child) {
                    return;
                }
                Node known = nodes.get(Integer.valueOf(parent));
                if (centre && (parent == 0 || known != null && known.name != null)) {
                    parents.putIfAbsent(Integer.valueOf(child), Integer.valueOf(CENTRE));
                    return;
                }
                if (known == null) {
                    nodes.put(Integer.valueOf(parent), new Node(parent, null,
                            "star".equalsIgnoreCase(ref.substring(0, colon).trim()), null));
                }
                parents.putIfAbsent(Integer.valueOf(child), Integer.valueOf(parent));
                child = parent;
            }
            if (n.body.getJournalParentRefs().isEmpty()) {
                int host = n.body.getImmediateParentBodyId();
                if (host >= 0 && host != n.id && nodes.containsKey(Integer.valueOf(host)) && !n.star) {
                    parents.put(Integer.valueOf(n.id), Integer.valueOf(host));
                }
            }
        }

        /** "A 3 b" circles "A 3", and "A 3" circles "A". */
        private Integer hostByName(Node n) {
            int cut = n.name.lastIndexOf(' ');
            String host = cut > 0 ? n.name.substring(0, cut) : "A";
            Node star = null;
            for (Node m : nodes.values()) {
                if (m != n && host.equalsIgnoreCase(m.name)) {
                    return Integer.valueOf(m.id);
                }
                if (m.star && m.name != null && (star == null || distance(m) < distance(star))) {
                    star = m;
                }
            }
            return star != null ? Integer.valueOf(star.id) : null;
        }

        private static double distance(Node n) {
            return n.body != null ? n.body.getDistanceLs() : Double.NaN;
        }

        private Node hang() {
            Node centre = new Node(CENTRE, null, false, null);
            for (Node n : nodes.values()) {
                Integer p = parents.get(Integer.valueOf(n.id));
                Node parent = p != null ? nodes.get(p) : null;
                for (Node q = parent; q != null; q = q.up) {
                    if (q == n) {
                        parent = null;
                        break;
                    }
                }
                n.up = parent != null ? parent : centre;
            }
            for (Node n : nodes.values()) {
                n.up.kids.add(n);
            }
            if (centre.kids.size() == 1 && centre.kids.get(0).name != null
                    && !hasElements(centre.kids.get(0))) {
                Node only = centre.kids.get(0);
                only.up = null;
                return only;
            }
            return centre;
        }

        /** Drops centres that nothing circles. */
        private static boolean prune(Node n, Map<Integer, Node> kept) {
            n.kids.removeIf(k -> !prune(k, kept));
            boolean keep = n.name != null || !n.kids.isEmpty() || n.up == null;
            if (keep) {
                kept.put(Integer.valueOf(n.id), n);
            }
            return keep;
        }

        private static boolean hasElements(Node n) {
            Double a = n.body != null ? n.body.getSemiMajorAxisM() : null;
            return a != null && a.doubleValue() > 0 && Double.isFinite(a.doubleValue());
        }

        private static double degrees(Double v) {
            return v != null && Double.isFinite(v.doubleValue()) ? Math.toRadians(v.doubleValue()) : 0;
        }

        private void readOrbits(Node parent) {
            for (Node n : parent.kids) {
                BodyInfo b = n.body;
                if (hasElements(n)) {
                    n.semiMajorLs = b.getSemiMajorAxisM().doubleValue() / SystemOrbitGeometry.LIGHT_SECOND_METRES;
                    Double e = b.getEccentricity();
                    n.eccentricity = e != null ? Math.max(0, Math.min(0.999, e.doubleValue())) : 0;
                    Double period = b.getOrbitalPeriod();
                    double m = degrees(b.getMeanAnomaly());
                    if (period != null && period.doubleValue() > 1) {
                        n.periodSec = period.doubleValue();
                        if (b.getOrbitalEpochMillis() != null) {
                            double dt = (when.toEpochMilli() - b.getOrbitalEpochMillis().longValue()) / 1000.0;
                            m += Math.PI * 2 * ((dt / n.periodSec) % 1);
                        }
                    }
                    n.meanAnomalyRad = Math.IEEEremainder(-m, Math.PI * 2);
                    n.measured = b.getOrbitalInclination() != null && b.getMeanAnomaly() != null
                            && b.getAscendingNode() != null && b.getPeriapsis() != null && e != null;
                } else {
                    guess(n, parent);
                }
                readOrbits(n);
            }
        }

        /** Something to draw until the orbit is scanned: the right distance where that is known, on a round, flat orbit. */
        private void guess(Node n, Node parent) {
            double from = arrival(parent);
            double at = arrival(n);
            double a = Math.abs(at - (Double.isFinite(from) ? from : 0));
            boolean moon = parent.name != null && !parent.star;
            if (!Double.isFinite(a) || moon || a < 1e-3) {
                int slot = parent.kids.indexOf(n) + 1;
                a = moon ? Math.max(parent.radiusLs() * 6, 0.5) * slot : parent.name == null && parent.up == null ? 0 : slot;
            }
            n.semiMajorLs = a;
            n.meanAnomalyRad = Math.floorMod(String.valueOf(n).hashCode(), 6283) / 1000.0;
        }

        private static double arrival(Node n) {
            double d = distance(n);
            if (n.name != null && Double.isFinite(d)) {
                return d;
            }
            return n.kids.stream().mapToDouble(Builder::arrival).filter(Double::isFinite).average().orElse(Double.NaN);
        }

        private static double[][] turn(Node n) {
            BodyInfo b = n.measured ? n.body : null;
            if (b == null) {
                return Rot.IDENTITY;
            }
            return Rot.times(Rot.times(Rot.aboutZ(degrees(b.getAscendingNode())), Rot.aboutX(degrees(b.getOrbitalInclination()))),
                    Rot.aboutZ(degrees(b.getPeriapsis())));
        }

        /** The two bodies that make a shared centre circle it in the same time. */
        private static List<Node> pairOf(Node centre) {
            List<Node> k = centre.kids;
            for (int i = 0; i + 1 < k.size(); i++) {
                for (int j = i + 1; j < k.size(); j++) {
                    double p = k.get(i).periodSec;
                    if (Math.abs(p - k.get(j).periodSec) <= p * 1e-4
                            && Math.abs(k.get(i).eccentricity - k.get(j).eccentricity) < 1e-3) {
                        return List.of(k.get(i), k.get(j));
                    }
                }
            }
            return List.of();
        }

        private static void settle(Node n) {
            n.kids.sort(Comparator.comparingDouble((Node k) -> k.semiMajorLs).thenComparingInt(k -> k.id));
            List<Node> pair = n.name == null ? pairOf(n) : List.of();
            double[][] around = n.frame;
            if (!pair.isEmpty() && n.kids.size() > pair.size()) {
                Node lead = pair.get(0);
                around = Rot.times(Rot.times(n.frame, turn(lead)), Rot.aboutX(lead.axialTilt()));
            }
            n.familyPlane = around;
            /* Never look at a family from underneath just because its star or planet spins backwards. */
            if (n.up != null && Rot.dot(Rot.up(around), Rot.up(n.up.familyPlane)) < 0) {
                n.familyPlane = Rot.times(around, Rot.aboutX(Math.PI));
            }
            for (Node k : n.kids) {
                k.base = pair.contains(k) ? n.frame : around;
                k.orbit = Rot.times(k.base, turn(k));
                k.frame = Rot.times(k.orbit, Rot.aboutX(k.axialTilt()));
                k.offset = Rot.times(k.orbit, k.nowInOrbit());
                for (int i = 0; i < 3; i++) {
                    k.place[i] = n.place[i] + k.offset[i];
                }
                /* Until both bodies of a pair are known, one cannot tell a member from something circling them. */
                k.exact = n.exact && k.measured && (n.name != null || !pair.isEmpty());
                settle(k);
            }
        }

        /** One orbit, or the two a pair shares. */
        private static final class Band {
            final List<Node> members = new ArrayList<>();
            double near = Double.MAX_VALUE;
            double far;

            void add(Node k) {
                members.add(k);
                near = Math.min(near, k.nearLs());
                far = Math.max(far, k.farLs());
            }
        }

        /**
         * Shortens the widest empty stretches of families that are too wide to show whole. Everything beyond a gap
         * moves in and shrinks by one factor, moons and all, so every family inside it stays true to scale.
         */
        private static void shorten(Node n) {
            n.kids.forEach(Builder::shorten);
            List<Node> pair = n.name == null ? pairOf(n) : List.of();
            List<Band> bands = new ArrayList<>();
            for (Node k : n.kids) {
                if (k.farLs() <= 0) {
                    continue;
                }
                Band last = bands.isEmpty() ? null : bands.get(bands.size() - 1);
                boolean together = last != null && (k.nearLs() <= last.far || pair.contains(k) && pair.containsAll(last.members));
                if (!together) {
                    last = new Band();
                    bands.add(last);
                }
                last.add(k);
            }
            if (bands.size() < 2) {
                return;
            }
            int count = bands.size();
            double[] gap = new double[count];
            double[] drawn = new double[count];
            double wide = bands.get(count - 1).far / bands.get(0).far;
            for (int i = 1; i < count; i++) {
                gap[i] = drawn[i] = bands.get(i).near / bands.get(i - 1).far;
            }
            for (int round = 1; round < count && wide > WIDEST; round++) {
                int most = 0;
                for (int i = 1; i < count; i++) {
                    if (drawn[i] == gap[i] && gap[i] > LEAST_GAP && (most == 0 || gap[i] > gap[most])) {
                        most = i;
                    }
                }
                if (most == 0) {
                    break;
                }
                double to = Math.max(LEAST_GAP, gap[most] * WIDEST / wide);
                wide *= to / gap[most];
                drawn[most] = to;
            }
            List<Gap> gaps = new ArrayList<>();
            List<double[]> ladder = new ArrayList<>(List.of(new double[] { 0, 0 }, new double[] { bands.get(0).far, bands.get(0).far }));
            double factor = 1;
            for (int i = 1; i < count; i++) {
                Band in = bands.get(i - 1);
                Band out = bands.get(i);
                double inner = in.far * factor;
                double was = factor;
                factor *= drawn[i] / gap[i];
                double outer = out.near * factor;
                if (factor < was * 0.999) {
                    gaps.add(new Gap(Math.sqrt(inner * outer)));
                }
                for (Node k : out.members) {
                    k.shrink = factor;
                }
                ladder.add(new double[] { outer, out.near });
                ladder.add(new double[] { out.far * factor, out.far });
            }
            n.gaps = List.copyOf(gaps);
            n.ladder = ladder.toArray(new double[0][]);
        }

        private static void show(Node n) {
            for (Node k : n.kids) {
                k.size = n.size * k.shrink;
                for (int i = 0; i < 3; i++) {
                    k.shown[i] = n.shown[i] + k.offset[i] * k.size;
                }
                show(k);
            }
        }

        /** A centre stands for its stars, or for its planets if it has none, however deeply the pairs nest. */
        private static void nameCentres(Node n) {
            n.kids.forEach(Builder::nameCentres);
            if (n.name == null) {
                List<Node> all = n.kids.stream().flatMap(k -> k.name != null ? Stream.of(k) : k.leads.stream()).toList();
                List<Node> stars = all.stream().filter(k -> k.star).toList();
                n.leads = !stars.isEmpty() ? stars : all;
            }
        }
    }

    /** What to call a node on screen. */
    static String label(Node n) {
        if (n.name != null) {
            return n.name;
        }
        if (n.up == null) {
            return "System";
        }
        if (!n.leads.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Node k : n.leads) {
                sb.append(sb.length() > 0 ? " + " : "").append(k.name);
            }
            return sb.toString();
        }
        return "?";
    }
}
