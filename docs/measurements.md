# Measurements from the real services

What was measured on a real Google Cloud project (Cloud Run, Cloud Monitoring, Cloud Scheduler) on
2026-12-23 and 2026-12-24, region `us-central1`. Each item says how it was observed. Anything not listed
here is still an assumption (see [design §12](design.md)). This file is not the evaluation: no rollout has
been run for the evaluation yet; the first healthy rollouts are described below.

## Found by running against the real services, and fixed

| What | How it was observed | Consequence |
|---|---|---|
| **`bucketCounts` omits trailing zero buckets.** A one-minute point with 339 fast requests came back with a `bucketCounts` array of length 1, not 170. | Reading `request_latencies` through the Monitoring API | The adapter required a full-length array and would have treated every real read as "metrics unavailable", so the controller would never have promoted anything. Fixed: a shorter array is filled with zeros, a longer one is refused (`MonitoringGatewayTest`). The earlier test used full-length arrays and could not see this. |
| **The controller could not read its own image.** The first rollout stayed in `DEPLOYING`: Cloud Tasks got HTTP 500 from the controller 13 times, and the log showed `PERMISSION_DENIED: artifactregistry.repositories.downloadArtifacts` on the image repository. Cloud Run's Admin API checks that the caller itself may read the image, even though Cloud Run pulls it with its own service agent. | Added a read-only `artifactregistry.reader` grant for the controller on that one repository. The rollout ended `ROLLED_BACK` / `DEPLOY_TIMEOUT` without ever receiving traffic, as designed. |
| **Monitoring rejects the revision filter.** `(revision_name="A" OR revision_name="B")` combined with `AND` on resource labels returns `INVALID_ARGUMENT: AND and OR cannot be mixed for 'resource.labels' restrictions`. | The second rollout's three metric reads failed, and it ended `ROLLED_BACK` / `METRICS_UNAVAILABLE` (the fail-safe working). Tested against the live API: `revision_name=one_of("A","B")` works and returned both revisions. The adapter uses it now, and a test forbids ` OR ` in the filter. |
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

## First healthy rollout (2026-12-24)

Three rollouts were started. The first two were stopped by the two bugs above and rolled back by the fail-safes. The third, `r-2b9647ee`, released a new image of the demo target with no faults (`FAULT_ERROR_RATE=0`, `FAULT_LATENCY_MS=0`) while a load generator sent 10 requests/s. Raw records: [`first-rollout/rollout.json`](first-rollout/rollout.json) and [`first-rollout/decisions.json`](first-rollout/decisions.json).

| | |
|---|---|
| Result | `COMPLETED`, finish reason `PROMOTED`, after 34 min 19 s (03:20:05 to 03:54:24 UTC) |
| Independent check | Cloud Run reported 100% of traffic on the new revision, and the old stable revision kept 0% |
| Decisions | 17: 3 PROMOTE (one per step of 5%, 25% and 50%), 10 WAIT `WINDOW_TOO_SHORT`, 3 WAIT `INSUFFICIENT_SAMPLE`, 1 WAIT `INCONCLUSIVE` |
| Requests seen by the load generator | 20,804, every one a 200 or 201. Client-side latency p50 51 ms, p95 63 ms, p99 156 ms, max 696 ms (the first request, a cold start, took 288 ms) |
| Share served by the canary, per 5-minute slice | 4, 5, 13, 24, 34, 49, 59, 100% |
| First step | About 16 minutes, because it needs 100 canary requests at 0.5 requests/s plus the settle time and the 300 s ingestion buffer. The later steps took about 8 minutes. |
| Example decision (50% step) | canary n=858, 0 errors, p95 9.857 ms; stable n=865, 0 errors, p95 9.5 ms; "both metrics are confidently within the margin" |

What this shows: the state machine, Cloud Tasks delivery with OIDC to the deterministic URL, the Firestore compare-and-set, Cloud Run traffic shifting, and the Monitoring reads all work together on the real services, and the timing matches the simulation (about 33 minutes for a healthy release).

What it does not show: **it is one healthy release.** It says nothing about the false-rollback rate, and no faulty release has been run on the real services yet. The server-side p95 values (9.5 to 9.99 ms) sit in the same few buckets of the histogram, whose buckets are 10% wide, so differences much smaller than 10% cannot be resolved from this metric. The latency test's threshold (at least 20% and 25 ms above the stable p95) is wider than that.

## First faulty release (2026-12-24)

A one-release check before the full evaluation, run as the Cloud Run Job that the evaluation uses (one scenario, `errors +25pp`, on `demo-target`). It is a smoke test of the whole path, not part of the evaluation's data. The records are in [`first-faulty-rollout/`](first-faulty-rollout) (`requests.csv.gz` is the load generator's log of every request).

| | |
|---|---|
| Result | `ROLLED_BACK`, finish reason `HARD_LIMIT_ERROR_RATE`, 636.9 s after the rollout was created (05:07:27 to 05:18:04 UTC); 602.3 s after the canary first served a request |
| Where it stopped | At the first step, 5% of traffic. The canary never went further. |
| Deciding numbers | In the window 05:10 to 05:12 UTC the canary had n=70 requests and 18 errors (25.7%), against a hard ceiling of 10%; the stable revision had n=1,130 and 0 errors |
| What the load generator saw | 6,369 requests in total; 274 answered by the canary (4.3%), of which 65 were 5xx (23.7%, for an injected +25 pp) |
| Decisions | 4, at 360, 420, 480 and 540 s into the step: WAIT `WINDOW_TOO_SHORT` twice (the evaluation window, which ends 300 s in the past, was not yet one period long), WAIT `INSUFFICIENT_SAMPLE` (canary n=47 with 12 errors, 100 needed), then ROLLBACK `HARD_LIMIT_ERROR_RATE` (canary n=70, 18 errors) |

What this shows: a faulty release is caught and rolled back on the real services, and the Job's own identity is accepted by the controller and the targets. It also shows what the waiting costs: the canary had been serving for minutes before the first window held enough requests to judge, and over the whole rollout the canary answered 4.3% of all requests. The canary's error rate was already visible at the third decision (12 of 47), but the hard limit needs at least 50 canary requests, so it waited one more period.

What it does not show: one run. Whether the harness's four measures hold up over 50 releases is what the evaluation is for.

Also checked in this run: results written to a Cloud Storage bucket mounted in the Job (the header write, the appended row, the report), and resume. A second execution against the same output folder read the finished row, started nothing and left one row in `results.csv`.

## The evaluation run as a Cloud Run Job (2026-12-24)

The results are in the README's [Evaluation](../README.md#evaluation) section and `eval/`. What the run also showed about the machinery:

- **ID tokens stayed valid for the whole run.** Google ID tokens last one hour; the Job ran for 6 h 30 min, calling the controller and three targets with tokens taken from its own service account, and no run failed for an authentication reason (`infra_failure` is false for all 50). The unit tests for the token cache (`IdTokenSourceTest`) had checked the refresh logic against a fake provider before the run.
- **A Cloud Storage bucket mounted in the Job held up.** Each release's folder and one appended row in `results.csv` were written as the run went; all 50 rows and 150 files were intact when fetched. Resume was checked on the one-release run, not by killing the long run.
- **No metric read failed.** None of the 553 decision records has a metric read failure or a stale-data wait. This does not measure the ingestion delay: it only says the 300 s buffer never produced an unreadable or stale window.
- **Three rollouts ran at the same time on one controller** (maximum 2 instances), each on its own service with its own `seq`, and all 50 finished with consistent records (the rollout record, request log and `results.csv` agree). That is all this shows; I did not test contention beyond it.
- **The estimate was low.** The simulation predicted 17.5 service-hours and about 5.8 hours of wall-clock; the run used 18.7 service-hours (7% more) and took 6 h 30 min (12% more).
