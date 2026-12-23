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
import dev.canarygate.controller.ports.CloudRunGateway;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cloud Run Admin API (v2) behind the {@link CloudRunGateway} port.
 *
 * <p>Every call reads the live service first and writes only if it differs, so a retried or
 * duplicated call converges instead of repeating. Writes are read-modify-write: the service read
 * carries its {@code etag}, and Cloud Run rejects an update whose etag is stale, so a concurrent
 * change by someone else surfaces as an error (the task is retried) rather than being overwritten.
 *
 * <p>The canary revision is created with an explicit {@code traffic} list that pins 100% to the
 * stable revision in the same update. A new revision therefore never receives requests until the
 * controller says so.
 */
public class CloudRunV2Gateway implements CloudRunGateway {

  /** The few Admin API calls used; the real one wraps the Google client, tests fake it. */
  public interface Api {
    Service getService(String project, String location, String service);

    /**
     * @return null if the revision does not exist
     */
    Revision getRevision(String project, String location, String service, String revision);

    /** Submits the update and returns without waiting for the long-running operation. */
    void updateService(Service service);
  }

  private final String project;
  private final String location;
  private final Api api;

  public CloudRunV2Gateway(String project, String location, Api api) {
    this.project = project;
    this.location = location;
    this.api = api;
  }

  @Override
  public ServiceView describe(String service) {
    Service s = api.getService(project, location, service);
    return new ServiceView(specTraffic(s));
  }

  @Override
  public RevisionStatus revisionStatus(String service, String revision) {
    Revision r = api.getRevision(project, location, service, revision);
    if (r == null) {
      return RevisionStatus.ABSENT;
    }
    for (Condition c : r.getConditionsList()) {
      if ("Ready".equals(c.getType())) {
        return switch (c.getState()) {
          case CONDITION_SUCCEEDED -> RevisionStatus.READY;
          case CONDITION_FAILED -> RevisionStatus.FAILED;
          default -> RevisionStatus.PENDING;
        };
      }
    }
    return RevisionStatus.PENDING;
  }

  @Override
  public void deployCanary(String service, CanarySpec spec) {
    if (api.getRevision(project, location, service, spec.revisionName()) != null) {
      return; // the revision exists already: a previous attempt got through
    }
    Service current = api.getService(project, location, service);
    if (spec.revisionName().equals(current.getTemplate().getRevision())) {
      return; // the update naming this revision was accepted; it is still being created
    }
    Service.Builder next = current.toBuilder();
    RevisionTemplate.Builder template = next.getTemplateBuilder();
    template.setRevision(spec.revisionName());
    Container.Builder container = template.getContainersBuilder(0);
    container.setImage(spec.image());
    container.clearEnv().addAllEnv(mergeEnv(current.getTemplate().getContainers(0), spec.env()));
    next.clearTraffic().addTraffic(target(spec.stableRevision(), 100));
    api.updateService(next.build());
  }

  @Override
  public boolean setTraffic(String service, Map<String, Integer> desired) {
    Map<String, Integer> want = positive(desired);
    Service current = api.getService(project, location, service);
    if (!specTraffic(current).equals(want)) {
      Service.Builder next = current.toBuilder().clearTraffic();
      want.forEach((revision, percent) -> next.addTraffic(target(revision, percent)));
      api.updateService(next.build());
      return false; // submitted; the next poll confirms it was applied
    }
    // Configured as wanted. Applied only when Cloud Run has reconciled it and reports the same
    // split.
    boolean reconciled =
        !current.getReconciling() && current.getObservedGeneration() == current.getGeneration();
    return reconciled && observedTraffic(current).equals(want);
  }

  // ------------------------------------------------------------------------------- helpers

  private static TrafficTarget target(String revision, int percent) {
    return TrafficTarget.newBuilder()
        .setType(TrafficTargetAllocationType.TRAFFIC_TARGET_ALLOCATION_TYPE_REVISION)
        .setRevision(revision)
        .setPercent(percent)
        .build();
  }

  /** Env of the current container with the rollout's values applied on top, order preserved. */
  private static Iterable<EnvVar> mergeEnv(Container current, Map<String, String> overrides) {
    Map<String, EnvVar> merged = new LinkedHashMap<>();
    for (EnvVar v : current.getEnvList()) {
      merged.put(v.getName(), v);
    }
    overrides.forEach((name, value) ->
        merged.put(name, EnvVar.newBuilder().setName(name).setValue(value).build()));
    return merged.values();
  }

  /** Traffic as configured; a "latest revision" target is resolved to the revision's name. */
  private static Map<String, Integer> specTraffic(Service s) {
    Map<String, Integer> out = new LinkedHashMap<>();
    if (s.getTrafficCount() == 0) {
      out.put(shortName(s.getLatestReadyRevision()), 100); // Cloud Run's default
      return out;
    }
    for (TrafficTarget t : s.getTrafficList()) {
      String revision =
          t.getType() == TrafficTargetAllocationType.TRAFFIC_TARGET_ALLOCATION_TYPE_LATEST
              ? shortName(s.getLatestReadyRevision())
              : shortName(t.getRevision());
      if (t.getPercent() > 0) {
        out.merge(revision, t.getPercent(), Integer::sum);
      }
    }
    return out;
  }

  private static Map<String, Integer> observedTraffic(Service s) {
    Map<String, Integer> out = new LinkedHashMap<>();
    for (TrafficTargetStatus t : s.getTrafficStatusesList()) {
      if (t.getPercent() > 0) {
        out.merge(shortName(t.getRevision()), t.getPercent(), Integer::sum);
      }
    }
    return out;
  }

  private static Map<String, Integer> positive(Map<String, Integer> in) {
    Map<String, Integer> out = new LinkedHashMap<>();
    in.forEach((k, v) -> {
      if (v > 0) {
        out.put(k, v);
      }
    });
    return out;
  }

  /** "projects/p/locations/l/services/s/revisions/r" and "r" both become "r". */
  static String shortName(String revision) {
    int slash = revision.lastIndexOf('/');
    return slash < 0 ? revision : revision.substring(slash + 1);
  }
}
