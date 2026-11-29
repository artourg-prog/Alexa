package com.tailorshop.counter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Bounded request-local bridge-to-frame evidence. IDs are in-memory routing only, never exported. */
public final class VisibleReplyTracker {
    public static final long LIMIT_MS = 120_000;
    private static final int MAX_PENDING = 64;
    public interface Sink { void record(String ref, String outcome, long totalMs, long afterReplyMs); }
    private static final class Entry {
        final String ref = UUID.randomUUID().toString();
        final long asked;
        long prepared = -1;
        Entry(long asked) { this.asked = asked; }
    }
    private final LongSupplier clock;
    private final Sink sink;
    private final Map<String, Entry> pending = new LinkedHashMap<>();
    public VisibleReplyTracker(LongSupplier clock, Sink sink) { this.clock = clock; this.sink = sink; }
    public synchronized void asked(String id, long at) {
        expire();
        if (pending.containsKey(id)) return;
        if (pending.size() >= MAX_PENDING) {
            String first = pending.keySet().iterator().next();
            emit(pending.remove(first), "tracking_limit");
        }
        pending.put(id, new Entry(at));
    }
    public synchronized void prepared(String id) {
        Entry e = pending.get(id);
        if (e != null && e.prepared < 0) e.prepared = clock.getAsLong();
    }
    public synchronized void displayed(String id) {
        Entry e = pending.get(id);
        if (e == null || e.prepared < 0) return;
        pending.remove(id);
        emit(e, "frame_acknowledged");
    }
    public synchronized void expire() {
        long now = clock.getAsLong();
        java.util.Iterator<Entry> iterator = pending.values().iterator();
        while (iterator.hasNext()) {
            Entry e = iterator.next();
            if (now - e.asked >= LIMIT_MS) {
                iterator.remove();
                emit(e, e.prepared >= 0 ? "display_unconfirmed" : "reply_unprepared");
            }
        }
    }
    public synchronized void close() {
        for (Entry e : pending.values()) emit(e, "screen_closed");
        pending.clear();
    }
    private void emit(Entry e, String outcome) {
        long now = clock.getAsLong();
        try { sink.record(e.ref, outcome, Math.max(0, now - e.asked), e.prepared < 0 ? -1 : Math.max(0, now - e.prepared)); }
        catch (RuntimeException ignored) { /* Diagnostics must not refuse a search or screen close. */ }
    }
}
