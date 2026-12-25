package org.dce.ed.util;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import org.dce.ed.state.BodyInfo;

/**
 * Remembers answers {@link SystemOrbitGeometry} derives from a whole body map (for example "is this a hierarchical
 * wide binary?"), which one map refresh asks for many thousands of times.
 * <p>
 * An instance belongs to one thread and one exact state of one body map. {@link #forBodies} returns a new, empty
 * instance as soon as a body is added, removed or replaced, or any {@link BodyInfo} field the geometry reads changes
 * ({@link BodyInfo#layoutRevision()}), so an answer is never older than the data it came from.
 */
final class BodyTopologyMemo {

    /** The map panel alternates between the live body map and its model's copy, so more than one is kept. */
    private static final int KEPT = 4;

    private static final ThreadLocal<BodyTopologyMemo[]> RECENT =
            ThreadLocal.withInitial(() -> new BodyTopologyMemo[KEPT]);

    private final WeakReference<Map<Integer, BodyInfo>> bodies;
    private final long revision;
    private final long membership;
    private final Map<Object, Object> answers = new HashMap<>();

    private BodyTopologyMemo(Map<Integer, BodyInfo> bodies, long revision, long membership) {
        this.bodies = new WeakReference<>(bodies);
        this.revision = revision;
        this.membership = membership;
    }

    static BodyTopologyMemo forBodies(Map<Integer, BodyInfo> bodies) {
        /* Revision first: a write that lands while an answer is being worked out must outdate that answer. */
        long revision = BodyInfo.layoutRevision();
        long membership = membershipOf(bodies);
        BodyTopologyMemo[] recent = RECENT.get();
        int slot = 0;
        while (slot < KEPT - 1 && recent[slot] != null && recent[slot].bodies.get() != bodies) {
            slot++;
        }
        BodyTopologyMemo memo = recent[slot];
        if (memo == null || memo.revision != revision || memo.membership != membership
                || memo.bodies.get() != bodies) {
            memo = new BodyTopologyMemo(bodies, revision, membership);
        }
        /* Most recently used first; the least recently used falls off the end. */
        System.arraycopy(recent, 0, recent, 1, slot);
        recent[0] = memo;
        return memo;
    }

    private static long membershipOf(Map<Integer, BodyInfo> bodies) {
        long h = bodies.size();
        for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
            Integer key = e.getKey();
            long pair = ((key != null ? key.longValue() : -1L) << 32) ^ System.identityHashCode(e.getValue());
            h = h * 31L + pair * 0x9E3779B97F4A7C15L;
        }
        return h;
    }

    /** The remembered answer for {@code question}, or the one {@code compute} works out now ({@code null} allowed). */
    @SuppressWarnings("unchecked")
    <T> T answer(Object question, Supplier<T> compute) {
        if (answers.containsKey(question)) {
            return (T) answers.get(question);
        }
        T value = compute.get();
        answers.put(question, value);
        return value;
    }
}
