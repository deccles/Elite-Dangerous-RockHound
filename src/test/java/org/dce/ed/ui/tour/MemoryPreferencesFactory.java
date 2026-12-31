package org.dce.ed.ui.tour;

import java.util.Map;
import java.util.TreeMap;
import java.util.prefs.AbstractPreferences;
import java.util.prefs.Preferences;
import java.util.prefs.PreferencesFactory;

/** Preferences that never reach the user's own. {@link #isActive()} tells whether this JVM uses them. */
public final class MemoryPreferencesFactory implements PreferencesFactory {

    private static final Node ROOT = new Node(null, "");

    /** Works only before the first use of {@link Preferences} in the JVM. */
    static boolean install() {
        System.setProperty("java.util.prefs.PreferencesFactory", MemoryPreferencesFactory.class.getName());
        return isActive();
    }

    static boolean isActive() {
        return Preferences.userRoot() instanceof Node;
    }

    /** Everything stored, by node and key. */
    static Map<String, String> contents() {
        Map<String, String> all = new TreeMap<>();
        ROOT.collect(all);
        return all;
    }

    @Override
    public Preferences userRoot() {
        return ROOT;
    }

    @Override
    public Preferences systemRoot() {
        return ROOT;
    }

    private static final class Node extends AbstractPreferences {
        private final Map<String, String> values = new TreeMap<>();
        private final Map<String, Node> children = new TreeMap<>();

        Node(Node parent, String name) {
            super(parent, name);
        }

        void collect(Map<String, String> all) {
            synchronized (lock) {
                values.forEach((k, v) -> all.put(absolutePath() + "/" + k, v));
                children.values().forEach(c -> c.collect(all));
            }
        }

        @Override
        protected void putSpi(String key, String value) {
            values.put(key, value);
        }

        @Override
        protected String getSpi(String key) {
            return values.get(key);
        }

        @Override
        protected void removeSpi(String key) {
            values.remove(key);
        }

        @Override
        protected void removeNodeSpi() {
            // Not needed here.
        }

        @Override
        protected String[] keysSpi() {
            return values.keySet().toArray(String[]::new);
        }

        @Override
        protected String[] childrenNamesSpi() {
            return children.keySet().toArray(String[]::new);
        }

        @Override
        protected AbstractPreferences childSpi(String name) {
            return children.computeIfAbsent(name, n -> new Node(this, n));
        }

        @Override
        protected void syncSpi() {
            // Memory only.
        }

        @Override
        protected void flushSpi() {
            // Memory only.
        }
    }
}
