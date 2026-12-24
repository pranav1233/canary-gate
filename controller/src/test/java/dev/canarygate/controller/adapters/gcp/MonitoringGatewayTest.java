package dev.canarygate.controller.adapters.gcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.api.Distribution;
import com.google.api.Metric;
import com.google.api.MonitoredResource;
import com.google.monitoring.v3.ListTimeSeriesRequest;
import com.google.monitoring.v3.Point;
import com.google.monitoring.v3.TimeInterval;
import com.google.monitoring.v3.TimeSeries;
import com.google.monitoring.v3.TypedValue;
import com.google.protobuf.Timestamp;
import dev.canarygate.controller.decision.MetricsSnapshot;
import dev.canarygate.controller.ports.MetricsGateway.MetricsUnavailableException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MonitoringGatewayTest {

  static final String SERVICE = "demo-target";
  static final String CANARY = "demo-target-r-1a2b3c4d";
  static final String STABLE = "demo-target-stable-0001";
  static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
  static final Instant END = START.plusSeconds(300);

  List<TimeSeries> counts;
  List<TimeSeries> latencies;
  List<ListTimeSeriesRequest> requests;
  MonitoringGateway gateway;

  @BeforeEach
  void setUp() {
    counts = new ArrayList<>();
    latencies = new ArrayList<>();
    requests = new ArrayList<>();
    gateway =
        new MonitoringGateway(
            "p",
            request -> {
              requests.add(request);
              return request.getFilter().contains(MonitoringGateway.COUNT_METRIC)
                  ? counts
                  : latencies;
            });
  }

  // ------------------------------------------------------------------------------ builders

  static Timestamp ts(Instant t) {
    return Timestamp.newBuilder().setSeconds(t.getEpochSecond()).setNanos(t.getNano()).build();
  }

  static TimeInterval minute(int endMinute) {
    Instant end = START.plusSeconds(60L * endMinute);
    return TimeInterval.newBuilder()
        .setStartTime(ts(end.minusSeconds(60)))
        .setEndTime(ts(end))
        .build();
  }

  static TimeSeries countSeries(String revision, String responseClass, long... perMinute) {
    TimeSeries.Builder b =
        TimeSeries.newBuilder()
            .setMetric(Metric.newBuilder().putLabels("response_code_class", responseClass))
            .setResource(MonitoredResource.newBuilder().putLabels("revision_name", revision));
    for (int i = 0; i < perMinute.length; i++) {
      b.addPoints(
          Point.newBuilder()
              .setInterval(minute(i + 1))
              .setValue(TypedValue.newBuilder().setInt64Value(perMinute[i])));
    }
    return b.build();
  }

  /** Exponential: scale 1, growth 2, 4 finite buckets, so bounds 1,2,4,8,16. */
  static Distribution.BucketOptions exponential() {
    return Distribution.BucketOptions.newBuilder()
        .setExponentialBuckets(
            Distribution.BucketOptions.Exponential.newBuilder()
                .setNumFiniteBuckets(4)
                .setGrowthFactor(2.0)
                .setScale(1.0))
        .build();
  }

  static TimeSeries latencySeries(
      String revision, Distribution.BucketOptions options, long[]... perMinute) {
    TimeSeries.Builder b =
        TimeSeries.newBuilder()
            .setResource(MonitoredResource.newBuilder().putLabels("revision_name", revision));
    for (int i = 0; i < perMinute.length; i++) {
      Distribution.Builder d = Distribution.newBuilder().setBucketOptions(options);
      long total = 0;
      for (long c : perMinute[i]) {
        d.addBucketCounts(c);
        total += c;
      }
      b.addPoints(
          Point.newBuilder()
              .setInterval(minute(i + 1))
              .setValue(TypedValue.newBuilder().setDistributionValue(d.setCount(total))));
    }
    return b.build();
  }

  MetricsSnapshot read() {
    return gateway.read(SERVICE, CANARY, STABLE, START, END);
  }

  // ---------------------------------------------------------------------------------- reads

  @Test
  void sumsCountsPerRevisionAndTreatsOnly5xxAsErrors() {
    counts.add(countSeries(CANARY, "2xx", 90, 95, 100, 98, 97));
    counts.add(countSeries(CANARY, "5xx", 2, 3, 5, 4, 1));
    counts.add(countSeries(CANARY, "4xx", 1, 1, 1, 1, 1)); // client errors are requests, not errors
    counts.add(countSeries(STABLE, "2xx", 900, 910, 905, 895, 900));
    counts.add(countSeries(STABLE, "5xx", 1, 0, 2, 1, 0));

    MetricsSnapshot s = read();
    assertThat(s.canary().requests()).isEqualTo(480 + 15 + 5);
    assertThat(s.canary().errors()).isEqualTo(15);
    assertThat(s.stable().requests()).isEqualTo(4510 + 4);
    assertThat(s.stable().errors()).isEqualTo(4);
    assertThat(s.windowStart()).isEqualTo(START);
    assertThat(s.windowEnd()).isEqualTo(END);
  }

  @Test
  void stableLastPointIsTheEndOfTheNewestStablePoint() {
    counts.add(countSeries(STABLE, "2xx", 100, 100, 100)); // data only up to minute 3
    counts.add(countSeries(CANARY, "2xx", 5, 5, 5, 5, 5));
    assertThat(read().stableLastPoint()).isEqualTo(START.plusSeconds(180));
  }

  @Test
  void noStableDataMeansNoLastPoint() {
    counts.add(countSeries(CANARY, "2xx", 5, 5, 5, 5, 5));
    MetricsSnapshot s = read();
    assertThat(s.stableLastPoint()).isNull();
    assertThat(s.stable().requests()).isZero();
  }

  @Test
  void mergesLatencyDistributionsBucketByBucket() {
    // 6 counts: underflow, [1,2), [2,4), [4,8), [8,16), overflow
    latencies.add(
        latencySeries(
            CANARY, exponential(), new long[] {0, 5, 10, 5, 0, 0}, new long[] {0, 5, 10, 5, 0, 1}));
    latencies.add(latencySeries(STABLE, exponential(), new long[] {0, 50, 100, 50, 0, 0}));

    MetricsSnapshot s = read();
    assertThat(s.canary().latency().counts()).containsExactly(0, 10, 20, 10, 0, 1);
    assertThat(s.canary().latency().bounds()).containsExactly(1.0, 2.0, 4.0, 8.0, 16.0);
    assertThat(s.stable().latency().total()).isEqualTo(200);
  }

  @Test
  void convertsLinearAndExplicitBuckets() {
    var linear =
        Distribution.BucketOptions.newBuilder()
            .setLinearBuckets(
                Distribution.BucketOptions.Linear.newBuilder()
                    .setNumFiniteBuckets(3)
                    .setWidth(10)
                    .setOffset(5))
            .build();
    var explicit =
        Distribution.BucketOptions.newBuilder()
            .setExplicitBuckets(
                Distribution.BucketOptions.Explicit.newBuilder()
                    .addBounds(0)
                    .addBounds(100)
                    .addBounds(500))
            .build();
    latencies.add(latencySeries(CANARY, linear, new long[] {1, 2, 3, 4, 5}));
    latencies.add(latencySeries(STABLE, explicit, new long[] {1, 2, 3, 4}));

    MetricsSnapshot s = read();
    assertThat(s.canary().latency().bounds()).containsExactly(5.0, 15.0, 25.0, 35.0);
    assertThat(s.stable().latency().bounds()).containsExactly(0.0, 100.0, 500.0);
    assertThat(s.stable().latency().total()).isEqualTo(10);
  }

  @Test
  void aRevisionWithNoLatencySeriesGetsAnEmptyHistogram() {
    counts.add(countSeries(STABLE, "2xx", 100, 100, 100, 100, 100));
    MetricsSnapshot s = read();
    assertThat(s.canary().latency().total()).isZero();
    assertThat(s.canary().requests()).isZero();
  }

  // ---------------------------------------------------------------------------------- request

  @Test
  void asksForAlignedDeltasOfBothRevisionsInOneWindow() {
    read();
    assertThat(requests).hasSize(2);
    for (ListTimeSeriesRequest r : requests) {
      assertThat(r.getName()).isEqualTo("projects/p");
      assertThat(r.getFilter())
          .contains("resource.type=\"cloud_run_revision\"")
          .contains("resource.labels.service_name=\"demo-target\"")
          .contains("resource.labels.revision_name=one_of(\"" + CANARY + "\",\"" + STABLE + "\")")
          // The live API answers INVALID_ARGUMENT to AND mixed with OR on resource labels.
          .doesNotContain(" OR ");
      assertThat(r.getInterval().getStartTime().getSeconds()).isEqualTo(START.getEpochSecond());
      assertThat(r.getInterval().getEndTime().getSeconds()).isEqualTo(END.getEpochSecond());
      assertThat(r.getAggregation().getAlignmentPeriod().getSeconds()).isEqualTo(60);
      assertThat(r.getAggregation().getPerSeriesAligner().name()).isEqualTo("ALIGN_DELTA");
    }
    assertThat(requests.get(0).getFilter()).contains("run.googleapis.com/request_count");
    assertThat(requests.get(1).getFilter()).contains("run.googleapis.com/request_latencies");
  }

  // ------------------------------------------------------------------------------ fail safe

  @Test
  void anApiErrorIsReportedAsUnavailableNeverAsEmptyData() {
    var failing =
        new MonitoringGateway(
            "p",
            r -> {
              throw new IllegalStateException("UNAVAILABLE: backend down");
            });
    assertThatThrownBy(() -> failing.read(SERVICE, CANARY, STABLE, START, END))
        .isInstanceOf(MetricsUnavailableException.class)
        .hasMessageContaining("UNAVAILABLE");
  }

  @Test
  void aCountSeriesWithoutItsClassLabelIsRefused() {
    counts.add(
        TimeSeries.newBuilder()
            .setResource(MonitoredResource.newBuilder().putLabels("revision_name", CANARY))
            .build());
    assertThatThrownBy(this::read).isInstanceOf(MetricsUnavailableException.class);
  }

  @Test
  void aPointOfTheWrongTypeIsRefused() {
    counts.add(
        TimeSeries.newBuilder()
            .setMetric(Metric.newBuilder().putLabels("response_code_class", "2xx"))
            .setResource(MonitoredResource.newBuilder().putLabels("revision_name", CANARY))
            .addPoints(
                Point.newBuilder()
                    .setInterval(minute(1))
                    .setValue(TypedValue.newBuilder().setDoubleValue(3.0)))
            .build());
    assertThatThrownBy(this::read).isInstanceOf(MetricsUnavailableException.class);
  }

  @Test
  void aPointOutsideTheWindowIsRefused() {
    counts.add(countSeries(CANARY, "2xx", 1, 1, 1, 1, 1, 1)); // a sixth minute, past END
    assertThatThrownBy(this::read)
        .isInstanceOf(MetricsUnavailableException.class)
        .hasMessageContaining("outside the window");
  }

  @Test
  void differentBucketLayoutsWithinOneRevisionAreRefused() {
    var other =
        Distribution.BucketOptions.newBuilder()
            .setExponentialBuckets(
                Distribution.BucketOptions.Exponential.newBuilder()
                    .setNumFiniteBuckets(4)
                    .setGrowthFactor(3.0)
                    .setScale(1.0))
            .build();
    latencies.add(latencySeries(CANARY, exponential(), new long[] {0, 1, 1, 1, 1, 0}));
    latencies.add(latencySeries(CANARY, other, new long[] {0, 1, 1, 1, 1, 0}));
    assertThatThrownBy(this::read)
        .isInstanceOf(MetricsUnavailableException.class)
        .hasMessageContaining("bucket layouts");
  }

  /**
   * What the live service really returns: scale 10, growth 1.1, 168 finite buckets, and for 339
   * fast requests a bucket_counts array of length one, because trailing zero buckets are left out.
   */
  @Test
  void trailingZeroBucketsOmittedByCloudMonitoringAreFilledInWithZeros() {
    Distribution.BucketOptions live =
        Distribution.BucketOptions.newBuilder()
            .setExponentialBuckets(
                Distribution.BucketOptions.Exponential.newBuilder()
                    .setNumFiniteBuckets(168)
                    .setGrowthFactor(1.1)
                    .setScale(10))
            .build();
    latencies.add(latencySeries(CANARY, live, new long[] {339}, new long[] {100, 0, 0, 4}));
    latencies.add(latencySeries(STABLE, live, new long[] {1000}));

    MetricsSnapshot s = read();

    assertThat(s.canary().latency().bounds()).hasSize(169);
    assertThat(s.canary().latency().counts()).hasSize(170);
    assertThat(s.canary().latency().total()).isEqualTo(443);
    assertThat(s.canary().latency().counts()[0]).isEqualTo(439);
    assertThat(s.canary().latency().counts()[3]).isEqualTo(4);
    assertThat(s.stable().latency().total()).isEqualTo(1000);
  }

  @Test
  void moreBucketCountsThanTheLayoutHasIsRefused() {
    latencies.add(latencySeries(CANARY, exponential(), new long[] {1, 2, 3, 4, 5, 6, 7}));
    assertThatThrownBy(this::read)
        .isInstanceOf(MetricsUnavailableException.class)
        .hasMessageContaining("bucket counts");
  }

  @Test
  void aDistributionWithoutBucketOptionsIsRefused() {
    latencies.add(
        latencySeries(
            CANARY, Distribution.BucketOptions.getDefaultInstance(), new long[] {1, 2, 3}));
    assertThatThrownBy(this::read).isInstanceOf(MetricsUnavailableException.class);
  }

  @Test
  void windowsThatAreNotWholeMinutesAreRejectedBeforeAnyCall() {
    assertThatThrownBy(() -> gateway.read(SERVICE, CANARY, STABLE, START.plusSeconds(5), END))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> gateway.read(SERVICE, CANARY, STABLE, END, START))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(requests).isEmpty();
  }

  @Test
  void namesThatCouldBreakOutOfTheFilterAreRejected() {
    assertThatThrownBy(() -> gateway.read(SERVICE, "x\" OR metric.type=\"y", STABLE, START, END))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(requests).isEmpty();
  }
}
