package com.stokr.core.strategy;

import java.util.Map;

/** A strategy that can say what it decided on its latest bar, and why (for the live cockpit). */
public interface Explainable {

    /** Latest decision per underlying; empty before the first bar. */
    Map<String, Map<String, Object>> decisions();
}
