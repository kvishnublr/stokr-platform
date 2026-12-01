package com.stokr.core.backtest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Cartesian product of parameter values, capped so a sweep cannot run forever. */
public final class ParamGrid {

    public static final int MAX_COMBINATIONS = 120;

    private ParamGrid() {}

    public static List<Map<String, Object>> expand(Map<String, Object> base, Map<String, List<Object>> grid) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(new LinkedHashMap<>(base == null ? Map.of() : base));
        if (grid == null) return out;
        for (var e : grid.entrySet()) {
            List<Map<String, Object>> next = new ArrayList<>();
            for (Map<String, Object> m : out) {
                for (Object v : e.getValue()) {
                    Map<String, Object> c = new LinkedHashMap<>(m);
                    c.put(e.getKey(), v);
                    next.add(c);
                }
            }
            out = next;
            if (out.size() > MAX_COMBINATIONS) {
                throw new IllegalArgumentException("Parameter grid has more than " + MAX_COMBINATIONS + " combinations");
            }
        }
        return out;
    }
}
