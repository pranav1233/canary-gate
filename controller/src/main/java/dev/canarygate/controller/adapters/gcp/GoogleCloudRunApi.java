package dev.canarygate.controller.adapters.gcp;

import com.google.api.gax.rpc.NotFoundException;
import com.google.cloud.run.v2.Revision;
import com.google.cloud.run.v2.RevisionsClient;
import com.google.cloud.run.v2.Service;
import com.google.cloud.run.v2.ServicesClient;
import com.google.cloud.run.v2.UpdateServiceRequest;

/** The real Cloud Run Admin API (v2) client. */
public class GoogleCloudRunApi implements CloudRunV2Gateway.Api {

  private final ServicesClient services;
  private final RevisionsClient revisions;

  public GoogleCloudRunApi(ServicesClient services, RevisionsClient revisions) {
    this.services = services;
    this.revisions = revisions;
  }

  @Override
  public Service getService(String project, String location, String service) {
    return services.getService(
        "projects/%s/locations/%s/services/%s".formatted(project, location, service));
  }

  @Override
  public Revision getRevision(String project, String location, String service, String revision) {
    try {
      return revisions.getRevision(
          "projects/%s/locations/%s/services/%s/revisions/%s"
              .formatted(project, location, service, revision));
    } catch (NotFoundException e) {
      return null;
    }
  }

  @Override
  public void updateService(Service service) {
    // The raw callable only submits the operation. The controller does not wait for it: it polls
    // the revision's readiness on its own schedule, so nothing here holds a thread or a timer.
    services
        .updateServiceCallable()
        .call(UpdateServiceRequest.newBuilder().setService(service).build());
  }
}
