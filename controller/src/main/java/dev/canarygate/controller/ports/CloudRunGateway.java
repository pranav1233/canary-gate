package dev.canarygate.controller.ports;

import java.util.Map;

/**
 * The slice of the Cloud Run Admin API the controller needs. Every method is idempotent: calling it
 * again with the same arguments converges to the same state, so retries and duplicates are safe.
 */
public interface CloudRunGateway {

  /** Traffic as configured on the service. A "latest revision" target is resolved to its name. */
  record ServiceView(Map<String, Integer> traffic) {}

  enum RevisionStatus {
    ABSENT,
    PENDING,
    READY,
    FAILED
  }

  /** The revision to create: new image and environment, named deterministically. */
  record CanarySpec(
      String revisionName, String image, Map<String, String> env, String stableRevision) {}

  ServiceView describe(String service);

  RevisionStatus revisionStatus(String service, String revision);

  /**
   * Creates the canary revision with 0% traffic, pinning traffic to the stable revision in the same
   * update so the new revision can never receive requests by accident. A no-op if it exists.
   */
  void deployCanary(String service, CanarySpec spec);

  /**
   * Asserts an absolute traffic split (revision to percent, summing to 100).
   *
   * @return true once the split is applied and observed; false if still converging
   */
  boolean setTraffic(String service, Map<String, Integer> traffic);
}
