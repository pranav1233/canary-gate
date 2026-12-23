package dev.canarygate.controller.adapters.gcp;

import com.google.api.gax.rpc.AlreadyExistsException;
import com.google.cloud.tasks.v2.HttpMethod;
import com.google.cloud.tasks.v2.HttpRequest;
import com.google.cloud.tasks.v2.OidcToken;
import com.google.cloud.tasks.v2.Task;
import com.google.cloud.tasks.v2.TaskName;
import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.Timestamp;
import dev.canarygate.controller.ports.TaskScheduler;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * Cloud Tasks as the controller's only clock. Each wake-up is an HTTP task that calls the
 * controller back with {@code (rolloutId, seq)} and an OIDC token for the task invoker service
 * account.
 *
 * <p>The task name is deterministic, so enqueueing the same wake-up twice (a retry, or a crash
 * between enqueue and commit) is an {@code ALREADY_EXISTS} that is deliberately ignored.
 */
public class CloudTasksScheduler implements TaskScheduler {

  /** The one call used; the real one wraps {@code CloudTasksClient.createTask}. */
  public interface TaskSink {
    void create(String queuePath, Task task);
  }

  /** Cloud Tasks task ids allow letters, digits, hyphens and underscores. */
  private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_-]{1,100}");

  private final TaskSink sink;
  private final String project;
  private final String location;
  private final String queue;
  private final String targetUrl;
  private final String invokerServiceAccount;
  private final String audience;
  private final int dispatchDeadlineSeconds;

  public CloudTasksScheduler(
      TaskSink sink,
      String project,
      String location,
      String queue,
      String targetUrl,
      String invokerServiceAccount,
      String audience,
      int dispatchDeadlineSeconds) {
    this.sink = sink;
    this.project = project;
    this.location = location;
    this.queue = queue;
    this.targetUrl = targetUrl;
    this.invokerServiceAccount = invokerServiceAccount;
    this.audience = audience;
    this.dispatchDeadlineSeconds = dispatchDeadlineSeconds;
  }

  @Override
  public void enqueue(String rolloutId, long seq, String origin, Instant runAt) {
    if (!SAFE.matcher(rolloutId).matches() || !SAFE.matcher(origin).matches()) {
      throw new IllegalArgumentException("unsafe task name parts: " + rolloutId + " / " + origin);
    }
    String body = "{\"rolloutId\":\"%s\",\"seq\":%d}".formatted(rolloutId, seq);
    Task task =
        Task.newBuilder()
            .setName(
                TaskName.format(project, location, queue, rolloutId + "-" + seq + "-" + origin))
            .setScheduleTime(
                Timestamp.newBuilder().setSeconds(runAt.getEpochSecond()).setNanos(runAt.getNano()))
            .setDispatchDeadline(Duration.newBuilder().setSeconds(dispatchDeadlineSeconds))
            .setHttpRequest(
                HttpRequest.newBuilder()
                    .setUrl(targetUrl)
                    .setHttpMethod(HttpMethod.POST)
                    .putHeaders("Content-Type", "application/json")
                    .setBody(ByteString.copyFrom(body, StandardCharsets.UTF_8))
                    .setOidcToken(
                        OidcToken.newBuilder()
                            .setServiceAccountEmail(invokerServiceAccount)
                            .setAudience(audience)))
            .build();
    try {
      sink.create("projects/%s/locations/%s/queues/%s".formatted(project, location, queue), task);
    } catch (AlreadyExistsException alreadyScheduled) {
      // same name, same wake-up: exactly what a retry or a crash-and-redelivery produces
    }
  }
}
