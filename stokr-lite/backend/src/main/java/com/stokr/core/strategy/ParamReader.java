package com.stokr.core.strategy;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Reads strategy parameters from a user-supplied map, falling back to defaults. */
public final class ParamReader {

    private final Map<String, Object> values;

    public ParamReader(Map<String, Object> values) {
        this.values = values == null ? Map.of() : values;
    }

    public double num(String key, double def) {
        Object v = values.get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s && !s.isBlank()) return Double.parseDouble(s.trim());
        return def;
    }

    public int integer(String key, int def) {
        return (int) Math.round(num(key, def));
    }

    public boolean bool(String key, boolean def) {
        Object v = values.get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof String s && !s.isBlank()) return Boolean.parseBoolean(s.trim());
        return def;
    }

    public LocalTime time(String key, LocalTime def) {
        Object v = values.get(key);
        return v instanceof String s && !s.isBlank() ? LocalTime.parse(s.trim()) : def;
    }

    public String str(String key, String def) {
        Object v = values.get(key);
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    @SuppressWarnings("unchecked")
    public List<String> list(String key, List<String> def) {
        Object v = values.get(key);
        if (v instanceof List<?> l) return ((List<Object>) l).stream().map(String::valueOf).map(String::trim).toList();
        if (v instanceof String s && !s.isBlank()) return Arrays.stream(s.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
        return def;
    }
}
