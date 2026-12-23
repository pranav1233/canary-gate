package dev.canarygate.controller.decision;

import java.time.Instant;

/**
 * Canary and stable measured over the same window. {@code stableLastPoint} is the end time of the
 * newest stable data point, used to tell "no requests" apart from "data not ingested yet".
 */
public record MetricsSnapshot(
    Instant windowStart,
    Instant windowEnd,
    WindowStats canary,
    WindowStats stable,
    Instant stableLastPoint) {}
