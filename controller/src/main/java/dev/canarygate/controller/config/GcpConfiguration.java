package dev.canarygate.controller.config;

import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.FirestoreOptions;
import com.google.cloud.monitoring.v3.MetricServiceClient;
import com.google.cloud.run.v2.RevisionsClient;
import com.google.cloud.run.v2.ServicesClient;
import com.google.cloud.tasks.v2.CloudTasksClient;
import dev.canarygate.controller.adapters.firestore.FirestoreRolloutStore;
import dev.canarygate.controller.adapters.gcp.CloudRunV2Gateway;
import dev.canarygate.controller.adapters.gcp.CloudTasksScheduler;
import dev.canarygate.controller.adapters.gcp.GoogleCloudRunApi;
import dev.canarygate.controller.adapters.gcp.MonitoringGateway;
import dev.canarygate.controller.ports.CloudRunGateway;
import dev.canarygate.controller.ports.MetricsGateway;
import dev.canarygate.controller.ports.RolloutStore;
import dev.canarygate.controller.ports.TaskScheduler;
import java.io.IOException;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Real Google Cloud adapters. Authentication is Application Default Credentials: on Cloud Run that
 * is the controller's service account, locally it is the developer's own login. There are no key
 * files.
 */
@Configuration(proxyBeanMethods = false)
@Profile("gcp")
class GcpConfiguration {

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean(destroyMethod = "close")
  Firestore firestore(CanaryGateProperties p) {
    return FirestoreOptions.newBuilder().setProjectId(p.project()).build().getService();
  }

  @Bean(destroyMethod = "close")
  ServicesClient servicesClient() throws IOException {
    return ServicesClient.create();
  }

  @Bean(destroyMethod = "close")
  RevisionsClient revisionsClient() throws IOException {
    return RevisionsClient.create();
  }

  @Bean(destroyMethod = "close")
  MetricServiceClient metricServiceClient() throws IOException {
    return MetricServiceClient.create();
  }

  @Bean(destroyMethod = "close")
  CloudTasksClient cloudTasksClient() throws IOException {
    return CloudTasksClient.create();
  }

  @Bean
  RolloutStore rolloutStore(Firestore firestore) {
    return new FirestoreRolloutStore(firestore);
  }

  @Bean
  CloudRunGateway cloudRunGateway(
      CanaryGateProperties p, ServicesClient services, RevisionsClient revisions) {
    return new CloudRunV2Gateway(
        p.project(), p.location(), new GoogleCloudRunApi(services, revisions));
  }

  @Bean
  MetricsGateway metricsGateway(CanaryGateProperties p, MetricServiceClient client) {
    return new MonitoringGateway(
        p.project(), request -> client.listTimeSeries(request).iterateAll());
  }

  @Bean
  TaskScheduler taskScheduler(CanaryGateProperties p, CloudTasksClient client) {
    CanaryGateProperties.Tasks t = p.tasks();
    return new CloudTasksScheduler(
        client::createTask,
        p.project(),
        p.location(),
        t.queue(),
        t.targetUrl(),
        t.invokerServiceAccount(),
        t.audience(),
        t.dispatchDeadlineSeconds());
  }
}
