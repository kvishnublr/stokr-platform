package com.stokr.mispricing;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns per-snapshot detections into events: an event starts when a key first shows a positive net and ends at the
 * first snapshot without it. Duration = last seen - first seen; the number of snapshots it lasted is what says
 * whether a person or a 2-second loop could have caught it.
 */
public class EventTracker {

    public static final class Event {
        public final Detection first;
        public final LocalDateTime firstAt;
        public LocalDateTime lastAt;
        public Detection best, last;
        public int snapshots;

        Event(Detection d, LocalDateTime at) {
            first = best = last = d;
            firstAt = lastAt = at;
            snapshots = 1;
        }

        public long seconds() {
            return java.time.Duration.between(firstAt, lastAt).toSeconds();
        }
    }

    private final Map<String, Event> open = new HashMap<>();

    /** Updates open events with this snapshot's detections; returns the events that ended. */
    public List<Event> update(List<Detection> now, LocalDateTime at) {
        Set<String> seen = new HashSet<>();
        for (Detection d : now) {
            seen.add(d.key());
            Event e = open.get(d.key());
            if (e == null) {
                open.put(d.key(), new Event(d, at));
            } else {
                e.lastAt = at;
                e.last = d;
                e.snapshots++;
                if (d.netTotal() > e.best.netTotal()) e.best = d;
            }
        }
        List<Event> ended = new ArrayList<>();
        for (Iterator<Event> it = open.values().iterator(); it.hasNext(); ) {
            Event e = it.next();
            if (!seen.contains(e.first.key())) {
                ended.add(e);
                it.remove();
            }
        }
        return ended;
    }

    /** Ends everything (end of session). */
    public List<Event> closeAll() {
        List<Event> all = new ArrayList<>(open.values());
        open.clear();
        return all;
    }

    public boolean isOpen(String key) {
        return open.containsKey(key);
    }

    public LocalDateTime openedAt(String key) {
        Event e = open.get(key);
        return e == null ? null : e.firstAt;
    }

    public int openCount() {
        return open.size();
    }
}
