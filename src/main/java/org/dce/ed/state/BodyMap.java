package org.dce.ed.state;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Body ID to {@link BodyInfo} map for {@link SystemState}.
 * <p>
 * The journal thread, the Status.json thread and the EDSM enrichment thread write bodies while the
 * Swing thread iterates them to paint, so this must be safe to iterate during writes (a plain
 * {@code HashMap} throws {@code ConcurrentModificationException}). Callers were written against
 * {@code HashMap}, which tolerates null keys and values; {@link ConcurrentHashMap} throws on them,
 * so lookups with a null key return "absent" here instead of throwing, and putting a null value
 * removes the entry (a later {@code get} returns null either way).
 */
final class BodyMap extends ConcurrentHashMap<Integer, BodyInfo> {

    private static final long serialVersionUID = 1L;

    @Override
    public BodyInfo get(Object key) {
        return key == null ? null : super.get(key);
    }

    @Override
    public BodyInfo getOrDefault(Object key, BodyInfo defaultValue) {
        return key == null ? defaultValue : super.getOrDefault(key, defaultValue);
    }

    @Override
    public boolean containsKey(Object key) {
        return key != null && super.containsKey(key);
    }

    @Override
    public boolean containsValue(Object value) {
        return value != null && super.containsValue(value);
    }

    @Override
    public BodyInfo remove(Object key) {
        return key == null ? null : super.remove(key);
    }

    @Override
    public BodyInfo put(Integer key, BodyInfo value) {
        if (key == null) {
            return null;
        }
        if (value == null) {
            return super.remove(key);
        }
        return super.put(key, value);
    }

    @Override
    public BodyInfo putIfAbsent(Integer key, BodyInfo value) {
        if (key == null || value == null) {
            return get(key);
        }
        return super.putIfAbsent(key, value);
    }
}
