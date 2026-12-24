package dev.canarygate.controller.adapters.gcp;

import com.google.api.Distribution;
import com.google.monitoring.v3.Aggregation;
import com.google.monitoring.v3.ListTimeSeriesRequest;
import com.google.monitoring.v3.Point;
import com.google.monitoring.v3.TimeInterval;
import com.google.monitoring.v3.TimeSeries;
import com.google.monitoring.v3.TypedValue;
import com.google.protobuf.Duration;
import com.google.protobuf.Timestamp;
import dev.canarygate.controller.decision.Histogram;
import dev.canarygate.controller.decision.MetricsSnapshot;
import dev.canarygate.controller.decision.WindowStats;
import dev.canarygate.controller.ports.MetricsGateway;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Cloud Monitoring behind the {@link MetricsGateway} port.
 *
 * <p>Reads Cloud Run's {@code request_count} (split by {@code response_code_class}) and {@code
 * request_latencies} (a distribution) for the canary and stable revisions over the same window,
 * aligned to whole minutes with {@code ALIGN_DELTA}. Series are merged here, not by the API, so the
 * merge rules are explicit: counts are summed per revision, distributions are summed bucket by
 * bucket and only when their bucket layouts are identical.
 *
 * <p>Fail safe: anything unexpected (a missing label, a value of the wrong type, mismatched bucket
 * layouts, a point outside the window, any API error) is a {@link MetricsUnavailableException},
 * never a number. The caller treats that as "unknown", which cannot promote.
 */
public class MonitoringGateway implements MetricsGateway {

  /** The one call used; the real one wraps {@code MetricServiceClient.listTimeSeries}. */
  public interface TimeSeriesSource {
    Iterable<TimeSeries> list(ListTimeSeriesRequest request);
  }

  static final String COUNT_METRIC = "run.googleapis.com/request_count";
  static final String LATENCY_METRIC = "run.googleapis.com/request_latencies";
  static final String ERROR_CLASS = "5xx";

  /** Only characters that are safe inside a Monitoring filter string. */
  private static final Pattern SAFE_NAME = Pattern.compile("[a-z0-9-]{1,63}");

  /** Used for a revision that served nothing, so it still has a valid (empty) histogram. */
  private static final double[] DEFAULT_BOUNDS = exponentialBounds(1.0, 1.4, 40);

  private final String project;
  private final TimeSeriesSource source;

  public MonitoringGateway(String project, TimeSeriesSource source) {
    this.project = project;
    this.source = source;
  }

  @Override
  public MetricsSnapshot read(
      String service, String canaryRevision, String stableRevision, Instant start, Instant end) {
    requireSafe(service);
    requireSafe(canaryRevision);
    requireSafe(stableRevision);
    if (!end.isAfter(start) || start.getEpochSecond() % 60 != 0 || end.getEpochSecond() % 60 != 0) {
      throw new IllegalArgumentException(
          "window must be whole minutes and non-empty: " + start + ".." + end);
    }
    try {
      Map<String, Count> counts = readCounts(service, canaryRevision, stableRevision, start, end);
      Map<String, Latency> latencies =
          readLatencies(service, canaryRevision, stableRevision, start, end);
      Count canary = counts.getOrDefault(canaryRevision, new Count());
      Count stable = counts.getOrDefault(stableRevision, new Count());
      return new MetricsSnapshot(
          start,
          end,
          new WindowStats(
              canaryRevision, canary.requests, canary.errors, histogram(latencies, canaryRevision)),
          new WindowStats(
              stableRevision, stable.requests, stable.errors, histogram(latencies, stableRevision)),
          stable.lastPoint);
    } catch (MetricsUnavailableException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new MetricsUnavailableException("could not read Cloud Monitoring: " + e, e);
    }
  }

  // -------------------------------------------------------------------------------- queries

  ListTimeSeriesRequest request(
      String metric, String service, String canary, String stable, Instant start, Instant end) {
    // one_of(), not (a OR b): the live API rejects AND mixed with OR on resource labels with
    // INVALID_ARGUMENT (docs/measurements.md).
    String filter =
        ("metric.type=\"%s\" AND resource.type=\"cloud_run_revision\""
                + " AND resource.labels.service_name=\"%s\""
                + " AND resource.labels.revision_name=one_of(\"%s\",\"%s\")")
            .formatted(metric, service, canary, stable);
    return ListTimeSeriesRequest.newBuilder()
        .setName("projects/" + project)
        .setFilter(filter)
        .setInterval(TimeInterval.newBuilder().setStartTime(ts(start)).setEndTime(ts(end)))
        .setAggregation(
            Aggregation.newBuilder()
                .setAlignmentPeriod(Duration.newBuilder().setSeconds(60))
                .setPerSeriesAligner(Aggregation.Aligner.ALIGN_DELTA))
        .setView(ListTimeSeriesRequest.TimeSeriesView.FULL)
        .build();
  }

  private static final class Count {
    long requests;
    long errors;
    Instant lastPoint;
  }

  private Map<String, Count> readCounts(
      String service, String canary, String stable, Instant start, Instant end) {
    Map<String, Count> out = new LinkedHashMap<>();
    for (TimeSeries series :
        source.list(request(COUNT_METRIC, service, canary, stable, start, end))) {
      String revision = series.getResource().getLabelsOrDefault("revision_name", "");
      String responseClass = series.getMetric().getLabelsOrDefault("response_code_class", "");
      if (revision.isEmpty() || responseClass.isEmpty()) {
        throw new MetricsUnavailableException(
            "request_count series without revision_name or response_code_class label");
      }
      Count c = out.computeIfAbsent(revision, k -> new Count());
      for (Point p : series.getPointsList()) {
        if (p.getValue().getValueCase() != TypedValue.ValueCase.INT64_VALUE) {
          throw new MetricsUnavailableException("request_count point is not an int64");
        }
        Instant pointEnd = inWindow(p, start, end);
        long n = p.getValue().getInt64Value();
        c.requests += n;
        if (ERROR_CLASS.equals(responseClass)) {
          c.errors += n;
        }
        if (c.lastPoint == null || pointEnd.isAfter(c.lastPoint)) {
          c.lastPoint = pointEnd;
        }
      }
    }
    return out;
  }

  private static final class Latency {
    double[] bounds;
    long[] counts;
  }

  private Map<String, Latency> readLatencies(
      String service, String canary, String stable, Instant start, Instant end) {
    Map<String, Latency> out = new LinkedHashMap<>();
    for (TimeSeries series :
        source.list(request(LATENCY_METRIC, service, canary, stable, start, end))) {
      String revision = series.getResource().getLabelsOrDefault("revision_name", "");
      if (revision.isEmpty()) {
        throw new MetricsUnavailableException("request_latencies series without revision_name");
      }
      Latency l = out.computeIfAbsent(revision, k -> new Latency());
      for (Point p : series.getPointsList()) {
        if (p.getValue().getValueCase() != TypedValue.ValueCase.DISTRIBUTION_VALUE) {
          throw new MetricsUnavailableException("request_latencies point is not a distribution");
        }
        inWindow(p, start, end);
        Distribution d = p.getValue().getDistributionValue();
        int given = d.getBucketCountsCount();
        if (given == 0) {
          continue; // an empty distribution carries no information
        }
        double[] bounds = bounds(d);
        // Cloud Monitoring leaves out trailing buckets that are zero: measured on the live service,
        // 339 fast requests came back as one count, not one per bucket (docs/measurements.md). A
        // shorter array is therefore normal and the missing counts are zero. A longer one is not.
        if (given > bounds.length + 1) {
          throw new MetricsUnavailableException(
              "distribution has %d bucket counts for %d bounds".formatted(given, bounds.length));
        }
        if (l.bounds == null) {
          l.bounds = bounds;
          l.counts = new long[bounds.length + 1];
        } else if (!Arrays.equals(l.bounds, bounds)) {
          throw new MetricsUnavailableException(
              "latency distributions have different bucket layouts");
        }
        for (int i = 0; i < given; i++) {
          l.counts[i] += d.getBucketCounts(i);
        }
      }
    }
    return out;
  }

  private static Histogram histogram(Map<String, Latency> latencies, String revision) {
    Latency l = latencies.get(revision);
    if (l == null || l.bounds == null) {
      return Histogram.empty(DEFAULT_BOUNDS);
    }
    return Histogram.of(l.bounds, l.counts);
  }

  // ------------------------------------------------------------------------------- helpers

  /** Bucket boundaries b0..bm of a distribution; m + 2 bucket counts belong to them. */
  static double[] bounds(Distribution d) {
    Distribution.BucketOptions o = d.getBucketOptions();
    switch (o.getOptionsCase()) {
      case EXPONENTIAL_BUCKETS -> {
        var e = o.getExponentialBuckets();
        if (e.getNumFiniteBuckets() < 1 || e.getGrowthFactor() <= 1.0 || e.getScale() <= 0.0) {
          throw new MetricsUnavailableException("invalid exponential bucket options");
        }
        return exponentialBounds(e.getScale(), e.getGrowthFactor(), e.getNumFiniteBuckets());
      }
      case LINEAR_BUCKETS -> {
        var l = o.getLinearBuckets();
        if (l.getNumFiniteBuckets() < 1 || l.getWidth() <= 0.0) {
          throw new MetricsUnavailableException("invalid linear bucket options");
        }
        double[] b = new double[l.getNumFiniteBuckets() + 1];
        for (int i = 0; i < b.length; i++) {
          b[i] = l.getOffset() + l.getWidth() * i;
        }
        return b;
      }
      case EXPLICIT_BUCKETS -> {
        var x = o.getExplicitBuckets();
        double[] b = new double[x.getBoundsCount()];
        for (int i = 0; i < b.length; i++) {
          b[i] = x.getBounds(i);
        }
        if (b.length == 0) {
          throw new MetricsUnavailableException("explicit buckets without bounds");
        }
        return b;
      }
      default -> throw new MetricsUnavailableException("distribution without bucket options");
    }
  }

  static double[] exponentialBounds(double scale, double growth, int finiteBuckets) {
    double[] b = new double[finiteBuckets + 1];
    for (int i = 0; i < b.length; i++) {
      b[i] = scale * Math.pow(growth, i);
    }
    return b;
  }

  /** The end of a point's interval, checked to lie in (start, end]. */
  private static Instant inWindow(Point p, Instant start, Instant end) {
    Timestamp t = p.getInterval().getEndTime();
    Instant pointEnd = Instant.ofEpochSecond(t.getSeconds(), t.getNanos());
    if (!pointEnd.isAfter(start) || pointEnd.isAfter(end)) {
      throw new MetricsUnavailableException(
          "point ending " + pointEnd + " is outside the window " + start + ".." + end);
    }
    return pointEnd;
  }

  private static Timestamp ts(Instant t) {
    return Timestamp.newBuilder().setSeconds(t.getEpochSecond()).setNanos(t.getNano()).build();
  }

  private static void requireSafe(String name) {
    if (!SAFE_NAME.matcher(name).matches()) {
      throw new IllegalArgumentException("unsafe name for a monitoring filter: " + name);
    }
  }
}
