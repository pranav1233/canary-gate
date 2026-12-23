package dev.canarygate.controller.adapters.gcp;

import com.google.cloud.run.v2.Condition;
import com.google.cloud.run.v2.Container;
import com.google.cloud.run.v2.EnvVar;
import com.google.cloud.run.v2.Revision;
import com.google.cloud.run.v2.RevisionTemplate;
import com.google.cloud.run.v2.Service;
import com.google.cloud.run.v2.TrafficTarget;
import com.google.cloud.run.v2.TrafficTargetAllocationType;
import com.google.cloud.run.v2.TrafficTargetStatus;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A stand-in for the Cloud Run Admin API with the behaviours the gateway relies on: an etag that
 * must match on update, a new revision created when the template names one, and a split that only
 * becomes "observed" once {@link #reconcile()} runs (Cloud Run applies updates asynchronously).
 */
final class FakeCloudRunApi implements CloudRunV2Gateway.Api {

  static final String SERVICE = "demo-target";
  static final String STABLE = "demo-target-stable-0001";

  Service service;
  final Map<String, Revision> revisions = new LinkedHashMap<>();
  int updates;
  int etagCounter = 1;

  FakeCloudRunApi() {
    service =
        Service.newBuilder()
            .setName("projects/p/locations/l/services/" + SERVICE)
            .setEtag("etag-1")
            .setGeneration(1)
            .setObservedGeneration(1)
            .setLatestReadyRevision(
                "projects/p/locations/l/services/" + SERVICE + "/revisions/" + STABLE)
            .setTemplate(
                RevisionTemplate.newBuilder()
                    .setRevision(STABLE)
                    .setServiceAccount("target-runtime@p.iam.gserviceaccount.com")
                    .addContainers(
                        Container.newBuilder()
                            .setImage("img:stable")
                            .addEnv(EnvVar.newBuilder().setName("APP_VERSION").setValue("1"))
                            .addEnv(EnvVar.newBuilder().setName("FAULT_ERROR_RATE").setValue("0"))))
            .addTraffic(
                TrafficTarget.newBuilder()
                    .setType(TrafficTargetAllocationType.TRAFFIC_TARGET_ALLOCATION_TYPE_LATEST)
                    .setPercent(100))
            .addTrafficStatuses(
                TrafficTargetStatus.newBuilder()
                    .setType(TrafficTargetAllocationType.TRAFFIC_TARGET_ALLOCATION_TYPE_LATEST)
                    .setRevision(STABLE)
                    .setPercent(100))
            .build();
    revisions.put(STABLE, revision(Condition.State.CONDITION_SUCCEEDED));
  }

  static Revision revision(Condition.State ready) {
    return Revision.newBuilder()
        .addConditions(
            Condition.newBuilder().setType("Active").setState(Condition.State.CONDITION_SUCCEEDED))
        .addConditions(Condition.newBuilder().setType("Ready").setState(ready))
        .build();
  }

  @Override
  public Service getService(String project, String location, String name) {
    return service;
  }

  @Override
  public Revision getRevision(String project, String location, String name, String revision) {
    return revisions.get(revision);
  }

  @Override
  public void updateService(Service update) {
    if (!update.getEtag().equals(service.getEtag())) {
      throw new IllegalStateException("ABORTED: the service was modified (etag mismatch)");
    }
    updates++;
    String newRevision = update.getTemplate().getRevision();
    if (!newRevision.equals(service.getTemplate().getRevision())) {
      revisions.put(newRevision, revision(Condition.State.CONDITION_RECONCILING));
    }
    service =
        update.toBuilder()
            .setGeneration(service.getGeneration() + 1)
            .setReconciling(true)
            .setEtag("etag-" + (++etagCounter))
            .build();
  }

  /** Cloud Run finishes applying the last update. */
  void reconcile() {
    Service.Builder b =
        service.toBuilder().setReconciling(false).setObservedGeneration(service.getGeneration());
    b.clearTrafficStatuses();
    for (TrafficTarget t : service.getTrafficList()) {
      b.addTrafficStatuses(
          TrafficTargetStatus.newBuilder()
              .setType(t.getType())
              .setRevision(
                  t.getType() == TrafficTargetAllocationType.TRAFFIC_TARGET_ALLOCATION_TYPE_LATEST
                      ? service.getTemplate().getRevision()
                      : t.getRevision())
              .setPercent(t.getPercent()));
    }
    service = b.build();
  }

  void revisionBecomes(String name, Condition.State ready) {
    revisions.put(name, revision(ready));
  }

  /** Someone else (a person, Terraform) changes the service behind the controller's back. */
  void externalChange() {
    service = service.toBuilder().setEtag("etag-" + (++etagCounter)).build();
  }
}
