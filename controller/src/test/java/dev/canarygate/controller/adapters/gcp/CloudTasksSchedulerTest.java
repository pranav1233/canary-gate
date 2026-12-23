package dev.canarygate.controller.adapters.gcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.api.gax.rpc.AlreadyExistsException;
import com.google.api.gax.rpc.StatusCode;
import com.google.cloud.tasks.v2.HttpMethod;
import com.google.cloud.tasks.v2.Task;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CloudTasksSchedulerTest {

  static final Instant WHEN = Instant.parse("2026-01-01T00:05:00Z");

  record Created(String queue, Task task) {}

  List<Created> created = new ArrayList<>();

  CloudTasksScheduler scheduler(CloudTasksScheduler.TaskSink sink) {
    return new CloudTasksScheduler(
        sink,
        "p",
        "europe-west1",
        "rollout-wakeups",
        "https://controller-abc.a.run.app/internal/tasks/advance",
        "task-invoker@p.iam.gserviceaccount.com",
        "https://controller-abc.a.run.app",
        300);
  }

  static AlreadyExistsException alreadyExists() {
    StatusCode code =
        new StatusCode() {
          @Override
          public Code getCode() {
            return Code.ALREADY_EXISTS;
          }

          @Override
          public Object getTransportCode() {
            return null;
          }
        };
    return new AlreadyExistsException(new RuntimeException("exists"), code, false);
  }

  @Test
  void createsAnAuthenticatedHttpTaskAtTheRequestedTime() {
    scheduler((queue, task) -> created.add(new Created(queue, task)))
        .enqueue("r-1a2b3c4d", 12, "next", WHEN);

    assertThat(created).hasSize(1);
    Created c = created.get(0);
    assertThat(c.queue()).isEqualTo("projects/p/locations/europe-west1/queues/rollout-wakeups");
    Task t = c.task();
    assertThat(t.getName())
        .isEqualTo(
            "projects/p/locations/europe-west1/queues/rollout-wakeups/tasks/r-1a2b3c4d-12-next");
    assertThat(t.getScheduleTime().getSeconds()).isEqualTo(WHEN.getEpochSecond());
    assertThat(t.getDispatchDeadline().getSeconds()).isEqualTo(300);
    assertThat(t.getHttpRequest().getHttpMethod()).isEqualTo(HttpMethod.POST);
    assertThat(t.getHttpRequest().getUrl())
        .isEqualTo("https://controller-abc.a.run.app/internal/tasks/advance");
    assertThat(t.getHttpRequest().getBody().toStringUtf8())
        .isEqualTo("{\"rolloutId\":\"r-1a2b3c4d\",\"seq\":12}");
    assertThat(t.getHttpRequest().getOidcToken().getServiceAccountEmail())
        .isEqualTo("task-invoker@p.iam.gserviceaccount.com");
    assertThat(t.getHttpRequest().getOidcToken().getAudience())
        .isEqualTo("https://controller-abc.a.run.app");
  }

  @Test
  void enqueueingTheSameWakeupTwiceIsNotAnError() {
    var scheduler =
        scheduler((queue, task) -> {
          if (!created.isEmpty()) {
            throw alreadyExists();
          }
          created.add(new Created(queue, task));
        });
    scheduler.enqueue("r-1a2b3c4d", 3, "next", WHEN);
    scheduler.enqueue("r-1a2b3c4d", 3, "next", WHEN); // would be ALREADY_EXISTS
    assertThat(created).hasSize(1);
  }

  @Test
  void otherFailuresPropagateSoTheDeliveryIsRetried() {
    var scheduler =
        scheduler((queue, task) -> {
          throw new IllegalStateException("UNAVAILABLE");
        });
    assertThatThrownBy(() -> scheduler.enqueue("r-1a2b3c4d", 3, "next", WHEN))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void namePartsThatCouldNotBeATaskIdAreRejected() {
    var scheduler = scheduler((queue, task) -> created.add(new Created(queue, task)));
    assertThatThrownBy(() -> scheduler.enqueue("r/../x", 1, "next", WHEN))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> scheduler.enqueue("r-1", 1, "ne xt", WHEN))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(created).isEmpty();
  }
}
