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

    private BodyPickList() {
    }

    public static List<PickItem> of(String system, Collection<BodyInfo> bodies) {
        return of(system, bodies, List.of());
    }

    /** The stations whose body is not known, or not listed. */
    static List<Station> unplaced(List<PickItem> list, List<Station> stations) {
        return stations.stream().filter(s -> PickItem.find(list, s.body()) == null).toList();
    }

    /** As above, each body with its stations. */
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
        return items.stream().map(i -> new PickItem(i.label, i.name, entries(i.moons, stations),
                stations.stream().filter(s -> s.body().equalsIgnoreCase(i.name)).toList())).toList();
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
