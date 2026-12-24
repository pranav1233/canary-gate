# Measurements from the real services

What was measured on a real Google Cloud project (Cloud Run, Cloud Monitoring, Cloud Scheduler) on
2026-12-23 and 2026-12-24, region `us-central1`. Each item says how it was observed. Anything not listed
here is still an assumption (see [design §12](design.md)). This file is not the evaluation: no rollout has
been run on the real services yet.

## Found by running against the real services, and fixed

| What | How it was observed | Consequence |
|---|---|---|
| **`bucketCounts` omits trailing zero buckets.** A one-minute point with 339 fast requests came back with a `bucketCounts` array of length 1, not 170. | Reading `request_latencies` through the Monitoring API | The adapter required a full-length array and would have treated every real read as "metrics unavailable", so the controller would never have promoted anything. Fixed: a shorter array is filled with zeros, a longer one is refused (`MonitoringGatewayTest`). The earlier test used full-length arrays and could not see this. |
| **Google's front end answers `/healthz` itself.** On `*.run.app`, `GET /healthz` returned an HTML 404 page both without a token and with a valid one. Every other path tried (`/health`, `/readyz`, `/ping`, `/info`, the API paths) was refused with 403 without a token. | `curl` against both services | The first smoke test failed because it used `/healthz` for its authentication check. Smoke and CI now check authentication on API paths. The container's own startup probe on `/healthz` is unaffected (both revisions became Ready). |

## Verified, no change needed

- **A service is served at two URLs**: the deterministic `https://SERVICE-PROJECTNUMBER.REGION.run.app` and a hashed `https://SERVICE-HASH-uc.a.run.app`. The `run.googleapis.com/urls` annotation lists both, while `status.url` and Terraform's `uri` report only the hashed one. The controller is configured with the deterministic one (a Terraform `check` asserts that it is among the served URLs).
- **The deterministic URL works as both the target and the token audience.** The Cloud Scheduler sweeper calls `POST /internal/sweep` on it with an OIDC token from the `cg-tasks` service account, and Cloud Run answered 200 on three consecutive scheduled runs (23:20, 23:25, 23:30). The same mechanism is used for Cloud Tasks, which has not been exercised yet because no rollout has run.
- **Authentication is enforced.** Without a token the API paths return 403; with the operator's identity token they return 200. The `X-Revision` header carries the revision name (so `K_REVISION` is available to the container).
- **Instance caps took effect on the revision template**: `autoscaling.knative.dev/maxScale` is 2 on the controller and 3 on the target, `minScale` 0 on both. A separate service-level `run.googleapis.com/maxScale` annotation reads 3 on both; I did not find out what it means.
- **Metric shapes.** `run.googleapis.com/request_count` is `DELTA` `INT64`, one series per revision and `response_code` / `response_code_class`, with an empty `route` label. `request_latencies` is `DELTA` `DISTRIBUTION` with the same labels and `exponentialBuckets { numFiniteBuckets: 168, growthFactor: 1.1, scale: 10 }`, which is an underflow bucket below 10, 168 finite buckets and an overflow bucket (170 counts when none are trimmed). Points cover 60 seconds, from the end of the previous point plus 1 ms to a whole-minute end time. Minutes without traffic carry a distribution with no counts at all. The unit is not in the response; a mean of 2.35 for requests that take a few milliseconds suggests milliseconds, which the code assumes.
- **Terraform applied cleanly** (21 resources in the main stack, plus the bootstrap stack) after one fix: reading the project needs an API that a new project does not have enabled, so the read now waits for the bootstrap stack to enable it.

## Measured, but not enough to conclude anything

- **Metric visibility delay.** One valid sample: the point for the minute ending 00:37:00Z was not visible when polled at 00:36:58.5Z and was visible at 00:37:06.6Z, so it appeared within about 7 seconds of its end. Every other point was discarded: the first points were first seen by the first poll (no earlier poll to bound them), and the later ones had no requests. I did not record the value the point had when it first appeared, so I cannot say whether it was complete then. **This is one observation. It does not replace the 300 s default**, which stays until a proper run measures many points and their completeness.
- **`request_count` against `request_latencies`.** For the same minute and the same 200 series, the count was 373 and the latency distribution's count was 339. I sent 338 requests in that minute from the measuring script, and a second load generator of mine, which had been frozen, may have added some. I could not explain the difference and make no claim about it.

## Why the first measurement attempts failed

The machine this runs on suspends between my commands: wall-clock time jumped by up to 30 minutes within one call, background processes only advanced while a command was running, and the network dropped once. Two background-process attempts were discarded; the final one ran as a single foreground script that records wall-clock times and discards any poll interval over 20 seconds. **The evaluation takes about six hours and must run on a machine that stays awake and online** (or on Google Cloud itself); a laptop that sleeps will corrupt it.
