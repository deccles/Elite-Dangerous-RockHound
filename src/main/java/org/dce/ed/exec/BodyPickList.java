package org.dce.ed.exec;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.dce.ed.exec.SystemStations.Station;
import org.dce.ed.state.BodyInfo;

/** The stars, planets and moons of a system, as offered by the list beside a script's button. */
public final class BodyPickList {

    private static final Pattern MOON_SUFFIX = Pattern.compile("( [a-z])+$");
    private static final Pattern NOT_A_DESTINATION =
            Pattern.compile("\\bBelt\\b|\\bRing$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PART = Pattern.compile("\\d+|\\D+");

    /** A station is this close to its body in distance from the star: bodies move between the two being measured. */
    private static final double NEAR_LS = 1;
    private static final double NEAR_PART = 0.005;

    private BodyPickList() {
    }

    public static List<PickItem> of(String system, Collection<BodyInfo> bodies) {
        return of(system, bodies, List.of());
    }

    /**
     * The stations, those without a body put at the only one as far from the star as they are. Where more are, such
     * as a planet and its moon, the station only tells which: the distance cannot.
     */
    static List<Station> place(String system, Collection<BodyInfo> bodies, List<Station> stations) {
        if (stations.stream().allMatch(s -> !s.body().isEmpty())) {
            return stations;
        }
        List<PickItem> list = of(system, bodies);
        Map<String, Double> distances = new HashMap<>();
        for (BodyInfo b : bodies) {
            // An unknown distance is NaN or 0; only a star can be at 0.
            if (b != null && b.getBodyName() != null && (b.getDistanceLs() > 0 || b.getDistanceLs() == 0
                    && b.getStarType() != null && !b.getStarType().isBlank())) {
                distances.putIfAbsent(b.getBodyName().trim().toLowerCase(Locale.ROOT), b.getDistanceLs());
            }
        }
        return stations.stream().map(s -> s.body().isEmpty() ? place(s, list, distances) : s).toList();
    }

    private static Station place(Station s, List<PickItem> list, Map<String, Double> distances) {
        if (s.distanceLs() == null) {
            return s;
        }
        double near = Math.max(NEAR_LS, s.distanceLs() * NEAR_PART);
        List<PickItem> at = new ArrayList<>();
        List<String> planets = new ArrayList<>();
        String planet = "";
        for (PickItem top : list) {
            List<PickItem> here = new ArrayList<>(List.of(top));
            here.addAll(top.more());
            here.removeIf(i -> {
                Double d = distances.get(i.value().toLowerCase(Locale.ROOT));
                return d == null || Math.abs(d - s.distanceLs()) > near;
            });
            if (!here.isEmpty()) {
                at.addAll(here);
                planet = top.label();
                planets.add(top.value());
            }
        }
        return switch (at.size()) {
            case 0 -> s;
            case 1 -> s.at(at.get(0).value());
            case 2 -> s.maybeAt(at.get(0).label() + " or " + at.get(1).label(), planets);
            default -> planets.size() == 1 ? s.maybeAt(planet + " or its moons", planets) : s;
        };
    }

    /** The stations whose body is not known, or not listed. */
    static List<Station> unplaced(List<PickItem> list, List<Station> stations) {
        return stations.stream().filter(s -> s.near().isEmpty() && PickItem.find(list, s.body()) == null).toList();
    }

    /** As above, each body with its stations; below a planet's moons the stations that can be at one or another. */
    public static List<PickItem> of(String system, Collection<BodyInfo> bodies, List<Station> stations) {
        List<Item> items = new ArrayList<>();
        Map<Integer, Item> byId = new HashMap<>();
        Map<String, Item> byLabel = new HashMap<>();
        for (BodyInfo body : bodies) {
            String name = body == null || body.getBodyName() == null ? "" : body.getBodyName().trim();
            if (name.isEmpty() || body.isScanBarycentreRow() || NOT_A_DESTINATION.matcher(name).find()) {
                continue;
            }
            Item item = new Item(body, name, system == null ? "" : system.trim());
            if (byLabel.putIfAbsent(item.label, item) != null) {
                continue;
            }
            items.add(item);
            byId.putIfAbsent(body.getBodyId(), item);
        }
        List<Item> top = new ArrayList<>();
        for (Item item : items) {
            Item planet = planetOf(item, byId, byLabel);
            (planet == null ? top : planet.moons).add(item);
        }
        return entries(top, stations);
    }

    /** The planet that {@code item} is a moon of, when that planet is known too. */
    private static Item planetOf(Item item, Map<Integer, Item> byId, Map<String, Item> byLabel) {
        if (item.numbered) {
            String planet = MOON_SUFFIX.matcher(item.label).replaceFirst("");
            return planet.equals(item.label) ? null : byLabel.get(planet);
        }
        Item found = null;
        Item at = item;
        for (int i = 0; i < 4; i++) { // a moon of a moon belongs to the planet as well
            at = byId.get(at.body.getImmediateParentBodyId());
            if (at == null || at == item || at.star()) {
                break;
            }
            found = at;
        }
        return found;
    }

    private static List<PickItem> entries(List<Item> items, List<Station> stations) {
        // Names such as Earth and Mars say nothing about the order; the distance does.
        boolean named = items.stream().anyMatch(i -> !i.numbered);
        items.sort(named ? Comparator.comparingDouble(i -> i.body.getDistanceLs())
                : (a, b) -> compareNames(a.label, b.label));
        return items.stream().map(i -> {
            List<PickItem> more = new ArrayList<>(entries(i.moons, stations));
            stations.stream().filter(s -> s.near().contains(i.name))
                    .forEach(s -> more.add(new PickItem(s.maybe(), s.toFind(), List.of(), List.of(s))));
            return new PickItem(i.label, i.name, List.copyOf(more),
                    stations.stream().filter(s -> s.body().equalsIgnoreCase(i.name)).toList());
        }).toList();
    }

    /** A 2 before A 10. */
    static int compareNames(String a, String b) {
        Matcher ma = PART.matcher(a);
        Matcher mb = PART.matcher(b);
        while (true) {
            boolean moreA = ma.find();
            boolean moreB = mb.find();
            if (!moreA || !moreB) {
                return Boolean.compare(moreA, moreB);
            }
            String pa = ma.group();
            String pb = mb.group();
            boolean numbers = Character.isDigit(pa.charAt(0)) && Character.isDigit(pb.charAt(0));
            int c = numbers && pa.length() != pb.length() ? Integer.compare(pa.length(), pb.length())
                    : pa.compareTo(pb);
            if (c != 0) {
                return c;
            }
        }
    }

    private static final class Item {
        final BodyInfo body;
        final String name;
        final String label;
        /** Named after the system (A 4 a), not by itself (Earth). */
        final boolean numbered;
        final List<Item> moons = new ArrayList<>();

        Item(BodyInfo body, String name, String system) {
            this.body = body;
            this.name = name;
            boolean sole = !system.isEmpty() && name.equalsIgnoreCase(system);
            String prefix = system.toLowerCase(Locale.ROOT) + " ";
            boolean prefixed = !system.isEmpty() && name.toLowerCase(Locale.ROOT).startsWith(prefix);
            this.numbered = sole || prefixed;
            this.label = sole ? "Star" : prefixed ? name.substring(prefix.length()).trim() : name;
        }

        boolean star() {
            return body.getStarType() != null && !body.getStarType().isBlank();
        }
    }
}
