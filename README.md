# Canary Gate

Canary Gate releases a new version of a Cloud Run service gradually (5% → 25% → 50% → 100% of traffic), judges every step from live Cloud Monitoring data, and rolls a bad release back without a human.

At each step it compares the new ("canary") revision with the old ("stable") revision **over the same time window**, on error rate and p95 latency, and returns one of **PROMOTE**, **WAIT** or **ROLLBACK**. Every decision is logged with the numbers that produced it.

It is a small portfolio project (Java 21, Spring Boot, Firestore, Cloud Tasks, Terraform), written so that each design decision can be explained and each guarantee points at a test.

## Status, stated plainly

| | |
|---|---|
| Decision engine, state machine, Firestore store, GCP adapters, REST API, load generator, evaluation harness | Built. 203 automated tests pass (`mvn verify`). |
| CI (lint, tests, scans, build) | Runs on GitHub Actions and passes on `main`. |
| Terraform and the setup / smoke scripts | **Applied to a real project; the smoke test passes** (authentication enforced, services answer). The PowerShell versions and `teardown` have only been dry-run. |
| Deploy job of the pipeline | Written. Skipped until Workload Identity Federation is applied and the repository variables are set. Never run. |
| Behaviour against real Cloud Run and Cloud Monitoring | **One healthy rollout completed on the real services** (34 minutes, 5 → 25 → 50 → 100%, 20,804 requests, no errors); see [docs/measurements.md](docs/measurements.md). No faulty release has run there yet, and the metric ingestion delay is still an assumption. |
| Evaluation results | **None yet.** The only numbers below come from an offline simulation and are labelled as such. |

Four things only the real services could show, all fixed, and none of which my tests could see: Google's front end answers `/healthz` on `*.run.app` itself (so authentication can't be checked there); Cloud Monitoring omits trailing zero buckets from latency distributions, which my adapter rejected as malformed; Cloud Monitoring rejects a revision filter that mixes `AND` with `OR`; and Cloud Run's Admin API refuses to create a revision unless the caller can itself read the image, which the controller's service account could not. Each of the last three made a real rollout end in a rollback, which is the fail-safe doing its job, and the first two rollouts did exactly that.

This README is updated with measured results only after a real run, including bad ones.

## Architecture

```mermaid
flowchart LR
  op(["Operator / CI<br/>(ID token)"]) --> ctrl
  lg["Load generator<br/>local CLI"] -- "steady traffic<br/>(ID token)" --> target

  subgraph GCP["GCP project, one region"]
    ctrl["controller<br/>Cloud Run, max 2 instances"]
    target["demo-target<br/>Cloud Run, max 3 instances<br/>revisions: stable + canary"]
    fs[("Firestore (default)<br/>rollouts, decisions, locks")]
    q[["Cloud Tasks queue"]]
    sch["Cloud Scheduler<br/>sweeper, every 5 min"]
    mon["Cloud Monitoring API"]
    run["Cloud Run Admin API v2"]
    ar[("Artifact Registry")]
  end

  ctrl -- "read / compare-and-set" --> fs
  ctrl -- "enqueue next wake-up" --> q
  q -- "OIDC POST /internal/tasks/advance" --> ctrl
  sch -- "OIDC POST /internal/sweep" --> ctrl
  ctrl -- "set traffic / create revision" --> run
  run -.->|manages| target
  target -.->|"request_count, request_latencies<br/>per revision"| mon
  ctrl -- "timeSeries.list" --> mon
  ar -.->|images| ctrl
  ar -.->|images| target
```

| Part | What it is |
|---|---|
| [`target-service/`](target-service) | Demo REST API. Faults (error rate, added latency) are environment variables, so a "bad release" is just a revision with different variables. `/healthz` is never faulted, so a bad revision still becomes Ready and is judged on live traffic. |
| [`controller/`](controller) | REST API (start, inspect, pause, resume, abort), the Cloud Tasks handler, the sweeper and the decision engine. Stateless. `domain` and `decision` are plain Java; everything external sits behind a port interface. |
| [`loadgen/`](loadgen) | Constant-rate, open-loop traffic generator and the evaluation runner. One cross-platform jar. |
| [`infra/`](infra) | Terraform: `bootstrap` (budget alert, APIs, registry) and `main` (IAM, Firestore, Tasks, Scheduler, Cloud Run, optional Workload Identity Federation). |
| [`scripts/`](scripts) | `setup`, `smoke`, `teardown`, each in Bash (`.sh`) and PowerShell (`.ps1`). |
| [`docs/design.md`](docs/design.md) | The approved design: state machine, failure cases, decision rule, IAM, cost, and what is verified versus assumed. [§14](docs/design.md) lists every change made since approval. |

## How a rollout works

The rollout is an explicit state machine in one Firestore document:

`DEPLOYING → SHIFTING → OBSERVING → (SHIFTING … | ROLLING_BACK) → COMPLETED | ROLLED_BACK`

- **Cloud Tasks is the only clock.** A task is just a wake-up carrying `(rolloutId, seq)`. There are no in-memory timers (an architecture test forbids timer and sleep APIs outside the local simulator package), so a restart changes nothing.
- **`seq` is a compare-and-set token.** A task whose `seq` is older than the stored one is a late duplicate and does nothing (200). One that is newer arrives early and asks for a retry (503). Only an equal one acts: it performs one step, enqueues the next task, then commits `seq + 1`. Duplicates, even concurrent ones, cannot advance a rollout twice.
- **Every side effect is an absolute assertion** ("traffic is now stable 95 / canary 5"), never "add 20%", so repeating one is harmless.
- **The compare-and-set is a Firestore `WriteBatch` with an `updateTime` precondition**, not a transaction. Standard-edition Firestore transactions are pessimistic, and twelve concurrent read-then-write transactions on one document hung in the emulator during development; the batch does not.

### The decision rule

Gates run in this order; the first match wins ([design §5](docs/design.md)):

| # | Gate | Result |
|---|---|---|
| 1 | Metrics could not be read | WAIT. Three in a row → ROLLBACK. **Never PROMOTE.** |
| 2 | Data is stale (the stable revision's latest point is also checked) | WAIT |
| 3 | Hard limits: canary has at least 50 requests and error rate ≥ 10% or p95 ≥ 2000 ms | ROLLBACK |
| 4 | Fewer than 100 canary requests | WAIT |
| 5 | **Error test.** Newcombe hybrid-score confidence bounds on the difference in error rate against a tolerated margin of 2 percentage points | lower bound (99.9%) above the margin → ROLLBACK; upper bound (95%) below it → PROMOTE; otherwise WAIT |
| 6 | **Latency test.** Share of canary requests slower than τ = max(1.2 × stable p95, stable p95 + 25 ms), with Wilson bounds against 5% | same pattern |
| 7 | The step has run for 20 minutes without a verdict | the WAIT becomes ROLLBACK |

Delayed ingestion is handled explicitly: the window ends 300 s before "now" (floored to the minute), and data that has not arrived yet is WAIT, never PROMOTE. The fixed thresholds are hard safety limits only; the statistical test does the judging.

A real decision, from a local run (a release with 8% errors, below the hard limit):

```json
{"verdict":"ROLLBACK","reason":"STATISTICAL_REGRESSION",
 "canary":{"n":113,"errors":8,"p95Ms":74.198},"stable":{"n":2291,"errors":2,"p95Ms":74.761},
 "errorTest":{"diff":0.069923,"lo":0.024086,"hi":0.120452,"margin":0.02,"status":"REGRESSED"},
 "latencyTest":{"status":"OK"},"stepElapsedSeconds":660,"stepTimeoutSeconds":1200,
 "detail":"confident the canary is worse than the margin"}
```

## Guarantees and the tests that prove them

| Requirement | Proof |
|---|---|
| Duplicate or late deliveries do not advance a rollout twice | `DeliveryProtocolTest` (concurrent, stale and early deliveries produce exactly the rollout a clean delivery does); `FirestoreRolloutFlowIT` and `FirestoreRolloutStoreIT` against the real Firestore emulator (many concurrent writers, exactly one wins) |
| A restart mid-rollout resumes correctly | `DeliveryProtocolTest` crashes the controller at every boundary of a healthy and of a bad rollout and checks the outcome; `FirestoreRolloutFlowIT.aControllerRestartMidRolloutResumesFromFirestore` |
| No in-memory timers | `ArchitectureTest` (ArchUnit) |
| Never promote on too little data; roll back if it is never reached | `DecisionEnginePropertiesTest` (jqwik properties), `RolloutScenariosTest.tooLittleTrafficNeverPromotesAndRollsBackOnTimeout` |
| Delayed ingestion | `DecisionEngineTest`, `RolloutScenariosTest.delayedIngestionBeyondTheBufferIsNeverTreatedAsHealthy` |
| Fail safe if metrics cannot be read | `DecisionEnginePropertiesTest`, `RolloutScenariosTest.permanentlyUnreadableMetricsNeverPromoteAndEndInRollback`, `MonitoringGatewayTest` (anything unexpected becomes "unavailable") |
| Statistical comparison is correct | `IntervalMathTest`: known answers computed independently of the code under test |
| Every decision is logged with its numbers | `RolloutScenariosTest.everyEvaluationLogsTheNumbersBehindIt` |
| Pause never blocks a rollback | `RolloutScenariosTest.pauseNeverBlocksARollback` |
| Lost task, stalled rollout | `RolloutScenariosTest.sweeperRecoversARolloutWhoseTaskWasLost`, `rolloutDeadlineBoundsTheTotalExposure` |
| The GCP clients speak the right protocol | `CloudRunV2GatewayTest`, `CloudTasksSchedulerTest`, `MonitoringGatewayTest` with hand-built protobuf messages. These check the code against my reading of the API, not against Google. |

Test totals from the last full `mvn verify`: target service 13, controller 154 unit + 15 integration (Firestore emulator through Testcontainers), load generator 21.

## Try it locally (no Google Cloud account needed)

The `local` profile runs the real controller (state machine, decision engine, REST API) over a simulated Cloud Run, Monitoring and Cloud Tasks on a fast virtual clock.

```bash
# JDK 21 and Maven
mvn -B -DskipTests -Dspotless.check.skip=true package
PORT=8080 CANARYGATE_LOCAL_SPEED=3000 java -jar controller/target/controller.jar &

# Release a version with an 8% error rate
curl -s -X POST localhost:8080/api/v1/rollouts -H 'content-type: application/json' \
  -d '{"service":"demo-target","image":"demo:v2","env":{"FAULT_ERROR_RATE":"0.08"}}'

curl -s localhost:8080/api/v1/rollouts/<id>             # state, step, traffic split
curl -s localhost:8080/api/v1/rollouts/<id>/decisions   # every decision with its numbers
```

The first call returns a rollout in `DEPLOYING`; a few seconds later it is `ROLLED_BACK` with `STATISTICAL_REGRESSION`. Leave `env` out for a healthy release, which is promoted to `COMPLETED`. `POST /api/v1/rollouts/<id>/pause|resume|abort` do what they say.

## Deploy to Google Cloud

**Expected cost: $0 on the free tiers** (us-central1; nothing runs when idle, `min_instances = 0`). A $5 monthly budget alert is created before anything else. Budget alerts notify; I believe they do not stop spending, but I have not confirmed that from the documentation, so I do not rely on it. The real caps are `max_instances` (target 3, controller 2) and the fixed load rate. The worst case for the full evaluation, if no free tier applied at all, is about $2 ([design §8.2](docs/design.md)); that figure is an estimate from list prices.

You do these yourself; the scripts check them and stop if they are not done:

1. Create a **new, dedicated** Google Cloud project and link a billing account to it.
2. `gcloud auth login` and `gcloud auth application-default login`.
3. Have Docker (running), Terraform and the gcloud CLI installed.

Then:

```bash
scripts/setup.sh    --project YOUR_PROJECT_ID        # PowerShell: scripts/setup.ps1 -Project YOUR_PROJECT_ID
scripts/smoke.sh    --project YOUR_PROJECT_ID        # authentication enforced, services answer
scripts/smoke.sh    --project YOUR_PROJECT_ID --full # also rolls a faulty release back (about ten minutes; needs Java 21 and
                                                      # the jar: mvn -pl loadgen -am package -DskipTests)
scripts/teardown.sh --project YOUR_PROJECT_ID        # removes everything, then checks that it did
```

Every script accepts `--dry-run` (`-DryRun` in PowerShell), which prints what it would do and changes nothing. `setup` shows the cost summary and asks for confirmation before creating anything. `teardown` lists what remains in the project (Cloud Run services, queues, jobs, databases, registries, service accounts, identity pools, the budget) and exits non-zero if anything is left, rather than trusting Terraform. Its checks have been dry-run only so far.

To release a new version of the demo target through the controller:

```bash
TOKEN=$(gcloud auth print-identity-token)
curl -s -X POST "$(terraform -chdir=infra/main output -raw controller_url)/api/v1/rollouts" \
  -H "Authorization: Bearer $TOKEN" -H 'content-type: application/json' \
  -d '{"service":"demo-target","image":"IMAGE","env":{"FAULT_ERROR_RATE":"0.05"}}'
java -jar loadgen/target/loadgen.jar run --url TARGET_URL --rps 10 --duration 2400   # traffic while it runs
```

A rollout needs traffic to judge: without it the step ends with `TIMEOUT_INSUFFICIENT_DATA` and a rollback, by design.

**Security.** The controller and the target are Cloud Run services that require authentication (Cloud Run IAM; the controller also relies on it for its `/internal/*` endpoints). No key files exist anywhere. Each component has its own service account with the narrowest role that works ([design §7](docs/design.md)): the target has none; the controller can administer the target services only, enqueue to one queue, read Monitoring and use Firestore; Cloud Tasks and the loadgen can only invoke.

## CI/CD

[`.github/workflows/ci.yml`](.github/workflows/ci.yml): `lint`, `test`, `scan` and `images` run in parallel, and `deploy` needs all of them, so a failed check blocks deployment.

- **Lint:** Spotless (google-java-format), `terraform fmt` and `validate`, tflint, hadolint, shellcheck, PSScriptAnalyzer, actionlint.
- **Test:** `mvn verify`, including the Firestore-emulator integration tests.
- **Scan:** Trivy on a CycloneDX bill of materials built from the *resolved* Maven dependencies (scanning the pom files alone cannot see versions that Spring Boot manages), Trivy for misconfigurations and committed secrets, and a dependency review on pull requests. HIGH and CRITICAL findings that have a fix fail the build.
- **Images:** built once, scanned, checked to be non-root, and saved. The deploy job pushes that same tar, so the scanned bytes are the deployed bytes. A real finding came out of this: the Debian 12 distroless base image had 18 fixable HIGH or CRITICAL findings, so both images use Debian 13 ([design §14](docs/design.md)).
- **Deploy** (push to `main` only, and only once the repository variables exist): authenticates with **Workload Identity Federation** (no key file, no secret), pushes the images, deploys the controller by digest, and checks that it refuses an anonymous request and answers an authenticated one. Third-party actions are pinned to commit SHAs.

The pipeline does not roll the demo target out; a rollout needs about half an hour of live traffic ([design §14](docs/design.md), item 3).

To enable deploy, put two lines in `infra/main/ci.auto.tfvars` (git-ignored; a separate file, because `setup` rewrites `terraform.tfvars`): `enable_github_wif = true` and `github_repository_id = "ID"`, where the id comes from `gh api repos/OWNER/NAME --jq .id` (the pool trusts the numeric id, and only the `main` branch). Run `terraform -chdir=infra/main apply`, then:

```bash
terraform -chdir=infra/main output -json github_actions_variables \
  | jq -r 'to_entries[] | [.key, .value] | @tsv' \
  | while IFS=$'\t' read -r k v; do gh variable set "$k" --body "$v"; done
```

## Evaluation

Status: **not run yet.** [`loadgen eval`](loadgen) is built and tested against a fake controller; it has never run against real Cloud Run.

**Method.** A seeded shuffle (seed 42) of 50 scenarios. For each one the harness resets the target to a healthy stable revision, starts a rollout of a new revision with the scenario's faults through the real controller, drives 10 requests/s of open-loop traffic (a slow canary cannot lower its own request rate), and waits for `COMPLETED` or `ROLLED_BACK`.

| Class | Fault | Runs |
|---|---|---|
| Healthy (control) | none | 20 |
| Bad, hard-limit path | +25 pp errors | 10 |
| Bad, statistical path | +6 pp errors (5) or +200 ms (5) | 10 |
| Bad, subtle | +3 pp errors (5) or +60 ms (5) | 10 |

**Measures** ([design §10](docs/design.md)): percentage of bad releases rolled back, percentage of healthy releases wrongly rolled back (split by reason), time to rollback, and the share of traffic exposed to the bad version. The last is counted from the load generator's own record of the `X-Revision` header of every response, so it does not depend on Cloud Monitoring. Wilson 95% intervals are reported with every proportion. With 20 healthy runs, 0 wrong rollbacks still only bounds the true rate below about 16%. Runs that fail because of infrastructure are recorded and listed, never dropped.

**Estimate, before running** (`java -jar loadgen/target/loadgen.jar eval --plan ...`, which comes from the simulation, so real runs will differ): about 17.5 service-hours, about 6 hours of wall-clock on three parallel target services, about 0.63 million requests. Expected cost $0, at most about $2. The run starts only after the cost is re-estimated and approved.

```bash
java -jar loadgen/target/loadgen.jar eval --controller CONTROLLER_URL --targets demo-target=URL,demo-target-2=URL,demo-target-3=URL \
  --image TARGET_IMAGE --out eval --impersonate LOADGEN_SERVICE_ACCOUNT --seed 42
java -jar loadgen/target/loadgen.jar report --dir eval
```

Raw data (`results.csv`, and per run the request log, the rollout JSON and the decision records) will be committed under `eval/`, so the tables can be recomputed from it. A run can be resumed from `results.csv`.

**Run it from a machine that stays awake and online for the whole run.** While measuring on a laptop, its sleep froze background processes and shifted every timestamp by minutes ([measurements](docs/measurements.md)). Six hours of that would invalidate the run.

### Offline simulation (not the evaluation)

[`docs/simulation.md`](docs/simulation.md) runs the real controller code against *synthetic* metrics and simulated Cloud Run and Cloud Tasks on virtual time: 200 seeded runs per scenario, raw data in [`docs/simulation-data.csv`](docs/simulation-data.csv), reproducible with `mvn -pl controller exec:java -Dexec.args="--runs 200 --seed 1"` (same seeds, byte-identical output). It checks the logic of the rule and nothing else; real Monitoring has delay, noise and quirks that the simulator does not. Decision parameters were not tuned against it.

| Simulated result | |
|---|---|
| Bad releases rolled back (1600 runs across eight fault types and sizes) | 1600 / 1600 (95% interval 99.8–100%) |
| Healthy releases wrongly rolled back | 0 / 200 (95% interval 0–1.9%) |
| Time to rollback | median 11.8 min, p90 20.8, max 22.8 |
| Share of requests served by the bad version | median 5%, max 15% |
| A healthy release takes | about 33 minutes, mostly waiting for metrics |

Two simulated rows are the costs of failing safe, and they are not hidden: with **too little traffic** (0.5 requests/s) every healthy release is rolled back at the timeout, and a real **+1 pp error regression**, smaller than the 2 pp margin, is promoted in only about half of the runs; the rest time out as inconclusive and roll back, because the test cannot show within 20 minutes that the difference is below the margin. Likewise, at +3 pp errors 169 of the 200 rollbacks are timeouts (`TIMEOUT_INCONCLUSIVE`), not confident detections; they are still rollbacks, and they are counted as such.

## Limitations

- **Still unmeasured.** The 300 s ingestion buffer (one live sample showed about 7 s, which is not enough to change it), Cloud Tasks name de-duplication and Cloud Run's `etag` behaviour are assumptions with fallbacks ([design §12](docs/design.md), [measurements](docs/measurements.md)). Some defaults may need to change after the first real rollouts, before the evaluation is frozen.
- **Small regressions are slow to judge.** The test needs enough requests to be confident. At 10 requests/s and a 5% first step, a +3 pp regression usually ends in a timeout rollback, and a +1 pp one cannot be promoted reliably (see above). Promoting needs confidence that the difference is below the margin, which takes more data than rolling back.
- **Little real-world evidence yet.** One healthy release has completed on the real services. No faulty release has been run there, so every claim about catching bad releases rests on the offline simulation until the evaluation runs.
- **Low traffic means rollback.** A healthy release that never reaches 100 canary requests in a step is rolled back at the timeout. That is the fail-safe, and it is also a cost.
- **A healthy release takes about half an hour**, mostly because Cloud Monitoring data arrives minutes late.
- **Only HTTP 5xx counts as an error.** 4xx are treated as the caller's fault. Requests that fail before reaching the container (rejected for authentication, or at the instance cap) may not appear in the metrics the controller reads; I have not verified this.
- **Comparison needs a healthy stable revision.** If both revisions are degraded, the comparison cannot see it; only the hard limits apply.
- **Cold starts.** The canary receives 5% of traffic first. If its first requests hit a cold instance, its p95 is inflated against the stable revision's. I have not measured how much; a real run will show whether the latency test needs a warm-up allowance.
- **Scope.** One region, one project, one active rollout per service, services from an allowlist. There is no bake period after 100% (the old revision stays at 0% for a manual rollback).
- **A rollback that cannot be applied** (permissions removed, stable revision deleted) is retried forever with an ERROR log. Nothing pages anyone.
- **Authentication is Cloud Run IAM only.** Anyone with `run.invoker` on the controller can call every endpoint, including `/internal/*`. There is no per-user authorization.
- **Terraform state is local** (and git-ignored), not in a remote backend.
- **The deploy path of the pipeline is untested**, including whether Workload Identity Federation lets the CI service account mint an ID token with only `roles/iam.workloadIdentityUser` ([design §14](docs/design.md)).

## How this differs from Google Cloud Deploy's canary releases

What I could confirm about Cloud Deploy, from Google's documentation pages for canary deployments to Cloud Run and for automation rules (I could read search excerpts of these pages, not every page in full): a canary strategy for Cloud Run is a set of percentage phases that Cloud Deploy applies by telling Cloud Run how to split traffic between the last stable revision and the new one; advancing a phase is manual unless you configure otherwise; phases can run a `verify` step; **deploy analysis** can help decide when to advance, and it works from Cloud Monitoring alert policies you define; and an automation rule can retry a failed rollout and then roll back to the last successful release.

How Canary Gate differs, as far as I can state it:

- **The decision rule is built in, and it is relative.** Canary Gate compares the canary with the stable revision over the same window using confidence bounds, with a minimum sample size, explicit ingestion-delay handling, a timeout that turns "can't tell" into a rollback, and hard limits on top. With deploy analysis, the criterion is whatever alert policies you write. I did not verify what Cloud Deploy can express, so I do not claim it cannot do any of this.
- **Scope.** Cloud Deploy is a managed delivery product: pipelines, targets, releases, multi-stage promotion, approvals, and more than Cloud Run. Canary Gate is a single self-hosted service that does one thing, for one kind of target.
- **Transparency.** Every Canary Gate decision is one JSON log line and one stored document with the counts, intervals and thresholds behind it. I did not look at what Cloud Deploy records.
- **I have not run Cloud Deploy, and I have not compared the two on any measure.** Nothing here says Canary Gate catches bad releases better. For production use, evaluate Cloud Deploy first.

## Repository layout

```
target-service/   demo target (Spring Boot)
controller/       domain/ decision/ service/ ports/ adapters/{firestore,gcp,sim}/ api/ config/ sim/
loadgen/          load generator and evaluation runner
infra/bootstrap/  Terraform: budget, APIs, registry (run first)
infra/main/       Terraform: IAM, Firestore, Tasks, Scheduler, Cloud Run, optional WIF
scripts/          setup, smoke, teardown (.sh and .ps1)
docs/             design.md, simulation.md, simulation-data.csv
.github/          CI workflow, Dependabot
```

MIT licensed ([LICENSE](LICENSE)).
