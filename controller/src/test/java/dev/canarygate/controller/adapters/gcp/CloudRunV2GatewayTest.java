package dev.canarygate.controller.adapters.gcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.cloud.run.v2.Condition;
import com.google.cloud.run.v2.EnvVar;
import com.google.cloud.run.v2.Service;
import com.google.cloud.run.v2.TrafficTarget;
import com.google.cloud.run.v2.TrafficTargetAllocationType;
import dev.canarygate.controller.ports.CloudRunGateway.CanarySpec;
import dev.canarygate.controller.ports.CloudRunGateway.RevisionStatus;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CloudRunV2GatewayTest {

  static final String SERVICE = FakeCloudRunApi.SERVICE;
  static final String STABLE = FakeCloudRunApi.STABLE;
  static final String CANARY = "demo-target-r-1a2b3c4d";

  FakeCloudRunApi api;
  CloudRunV2Gateway gateway;

  @BeforeEach
  void setUp() {
    api = new FakeCloudRunApi();
    gateway = new CloudRunV2Gateway("p", "l", api);
  }

  CanarySpec spec(Map<String, String> env) {
    return new CanarySpec(CANARY, "img:candidate", env, STABLE);
  }

  static Map<String, String> env(Service s) {
    Map<String, String> out = new LinkedHashMap<>();
    for (EnvVar v : s.getTemplate().getContainers(0).getEnvList()) {
      out.put(v.getName(), v.getValue());
    }
    return out;
  }

  // ----------------------------------------------------------------------------- describe

  @Test
  void aLatestRevisionTargetIsResolvedToItsName() {
    assertThat(gateway.describe(SERVICE).traffic()).containsExactly(Map.entry(STABLE, 100));
  }

  @Test
  void anExplicitSplitIsReadAsConfigured() {
    api.service =
        api.service.toBuilder()
            .clearTraffic()
            .addTraffic(revisionTarget(STABLE, 95))
            .addTraffic(revisionTarget(CANARY, 5))
            .addTraffic(revisionTarget("demo-target-old", 0))
            .build();
    assertThat(gateway.describe(SERVICE).traffic())
        .containsExactly(Map.entry(STABLE, 95), Map.entry(CANARY, 5));
  }

  // -------------------------------------------------------------------------- revisionStatus

  @Test
  void revisionStatusFollowsTheReadyCondition() {
    assertThat(gateway.revisionStatus(SERVICE, "demo-target-nope"))
        .isEqualTo(RevisionStatus.ABSENT);
    assertThat(gateway.revisionStatus(SERVICE, STABLE)).isEqualTo(RevisionStatus.READY);
    api.revisionBecomes("a", Condition.State.CONDITION_RECONCILING);
    api.revisionBecomes("b", Condition.State.CONDITION_PENDING);
    api.revisionBecomes("c", Condition.State.CONDITION_FAILED);
    assertThat(gateway.revisionStatus(SERVICE, "a")).isEqualTo(RevisionStatus.PENDING);
    assertThat(gateway.revisionStatus(SERVICE, "b")).isEqualTo(RevisionStatus.PENDING);
    assertThat(gateway.revisionStatus(SERVICE, "c")).isEqualTo(RevisionStatus.FAILED);
  }

  // ---------------------------------------------------------------------------- deployCanary

  @Test
  void deployingCreatesTheNamedRevisionAndKeepsAllTrafficOnStable() {
    gateway.deployCanary(SERVICE, spec(Map.of("FAULT_ERROR_RATE", "0.05")));

    Service s = api.service;
    assertThat(s.getTemplate().getRevision()).isEqualTo(CANARY);
    assertThat(s.getTemplate().getContainers(0).getImage()).isEqualTo("img:candidate");
    // traffic is pinned to the stable revision by name, in the same update
    assertThat(s.getTrafficList()).hasSize(1);
    assertThat(s.getTraffic(0).getType())
        .isEqualTo(TrafficTargetAllocationType.TRAFFIC_TARGET_ALLOCATION_TYPE_REVISION);
    assertThat(s.getTraffic(0).getRevision()).isEqualTo(STABLE);
    assertThat(s.getTraffic(0).getPercent()).isEqualTo(100);
    assertThat(api.updates).isEqualTo(1);
  }

  @Test
  void deployingMergesEnvironmentAndKeepsEverythingElse() {
    gateway.deployCanary(SERVICE, spec(Map.of("FAULT_ERROR_RATE", "0.05", "NEW_FLAG", "on")));

    assertThat(env(api.service))
        .containsExactly(
            Map.entry("APP_VERSION", "1"),
            Map.entry("FAULT_ERROR_RATE", "0.05"),
            Map.entry("NEW_FLAG", "on"));
    assertThat(api.service.getTemplate().getServiceAccount())
        .isEqualTo("target-runtime@p.iam.gserviceaccount.com");
  }

  @Test
  void deployingTwiceSubmitsOnlyOneUpdate() {
    gateway.deployCanary(SERVICE, spec(Map.of()));
    gateway.deployCanary(SERVICE, spec(Map.of())); // the revision is still being created
    assertThat(api.updates).isEqualTo(1);

    api.reconcile();
    api.revisionBecomes(CANARY, Condition.State.CONDITION_SUCCEEDED);
    gateway.deployCanary(SERVICE, spec(Map.of())); // and once it exists
    assertThat(api.updates).isEqualTo(1);
  }

  @Test
  void aChangeMadeBehindOurBackIsNotOverwritten() {
    // read happens inside deployCanary; simulate the race by making the fake's etag move on after
    // it
    var racing =
        new CloudRunV2Gateway(
            "p",
            "l",
            new CloudRunV2Gateway.Api() {
              @Override
              public Service getService(String p, String l, String s) {
                Service seen = api.getService(p, l, s);
                api.externalChange(); // somebody else updates right after we read
                return seen;
              }

              @Override
              public com.google.cloud.run.v2.Revision getRevision(
                  String p, String l, String s, String r) {
                return api.getRevision(p, l, s, r);
              }

              @Override
              public void updateService(Service service) {
                api.updateService(service);
              }
            });
    assertThatThrownBy(() -> racing.deployCanary(SERVICE, spec(Map.of())))
        .hasMessageContaining("etag");
    assertThat(api.service.getTemplate().getRevision()).isEqualTo(STABLE);
  }

  // ------------------------------------------------------------------------------ setTraffic

  @Test
  void aNewSplitIsSubmittedThenConfirmedOnceCloudRunHasApplied() {
    gateway.deployCanary(SERVICE, spec(Map.of()));
    api.reconcile();
    api.revisionBecomes(CANARY, Condition.State.CONDITION_SUCCEEDED);

    Map<String, Integer> split = Map.of(STABLE, 95, CANARY, 5);
    assertThat(gateway.setTraffic(SERVICE, split)).as("submitted, not yet applied").isFalse();
    assertThat(gateway.describe(SERVICE).traffic()).isEqualTo(split);
    assertThat(gateway.setTraffic(SERVICE, split)).as("configured but still reconciling").isFalse();

    api.reconcile();
    assertThat(gateway.setTraffic(SERVICE, split)).isTrue();
  }

  @Test
  void assertingTheSameSplitAgainDoesNotWriteAgain() {
    gateway.deployCanary(SERVICE, spec(Map.of()));
    api.reconcile();
    Map<String, Integer> split = Map.of(STABLE, 75, CANARY, 25);
    gateway.setTraffic(SERVICE, split);
    api.reconcile();
    int updates = api.updates;

    for (int i = 0; i < 3; i++) {
      assertThat(gateway.setTraffic(SERVICE, split)).isTrue();
    }
    assertThat(api.updates).isEqualTo(updates);
  }

  @Test
  void zeroPercentEntriesAreIgnoredWhenComparingAndWriting() {
    gateway.deployCanary(SERVICE, spec(Map.of()));
    api.reconcile();
    Map<String, Integer> rollback = new LinkedHashMap<>();
    rollback.put(STABLE, 100);
    rollback.put(CANARY, 0);
    gateway.setTraffic(SERVICE, rollback);
    api.reconcile();

    assertThat(api.service.getTrafficList())
        .extracting(TrafficTarget::getRevision)
        .containsExactly(STABLE);
    assertThat(gateway.setTraffic(SERVICE, rollback)).isTrue();
  }

  @Test
  void aServiceChangedByAnotherPartyIsPulledBackToTheWantedSplit() {
    gateway.deployCanary(SERVICE, spec(Map.of()));
    api.reconcile();
    Map<String, Integer> split = Map.of(STABLE, 50, CANARY, 50);
    gateway.setTraffic(SERVICE, split);
    api.reconcile();
    assertThat(gateway.setTraffic(SERVICE, split)).isTrue();

    // someone shifts everything to the canary by hand
    api.service =
        api.service.toBuilder().clearTraffic().addTraffic(revisionTarget(CANARY, 100)).build();
    assertThat(gateway.setTraffic(SERVICE, split)).isFalse();
    assertThat(gateway.describe(SERVICE).traffic()).isEqualTo(split);
  }

  static TrafficTarget revisionTarget(String revision, int percent) {
    return TrafficTarget.newBuilder()
        .setType(TrafficTargetAllocationType.TRAFFIC_TARGET_ALLOCATION_TYPE_REVISION)
        .setRevision(revision)
        .setPercent(percent)
        .build();
  }
}
