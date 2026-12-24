# Canary Gate: Design Document

**Status:** Approved. Defaults in section 13 apply.
**Date:** 2026-12-22

## 0. Summary

Canary Gate releases a new version of a Cloud Run service gradually (5% → 25% → 50% → 100%). At each step it compares the new ("canary") revision with the old ("stable") revision, over the same time window, using Cloud Monitoring data. It then decides **PROMOTE**, **WAIT** or **ROLLBACK**. A bad release goes back to 100% stable with no human involved.

The design in six sentences:

1. A rollout is an explicit state machine stored in one Firestore document. Every change is a compare-and-set on a `seq` counter.
2. Cloud Tasks is the only clock. Each task is just a wake-up carrying `(rolloutId, seq)`. A duplicate, late or early task cannot advance a rollout, because only the task whose `seq` equals the stored `seq` acts.
3. Every side effect on Cloud Run is an absolute, idempotent assertion ("traffic is now stable 95 / canary 5"), never "add 20%". Retrying anything is safe.
4. The decision rule is **confidence bounds against a tolerated margin**, not bare thresholds. Roll back only when confident the canary is worse than the margin. Promote only when confident it is within the margin. Otherwise wait, and roll back when the step times out. Fixed ceilings sit on top as hard safety limits.
5. Cloud Monitoring data arrives minutes late. The evaluation window therefore ends `Λ` (default 300 s) before "now", and a freshness check turns stale data into WAIT, never PROMOTE.
6. Anything the controller cannot judge (metrics unreadable, too few requests, inconclusive) never promotes, and eventually rolls back.

Section 13 lists the choices where a default was picked.

---

## 1. Goals and non-goals

**Goals**
- Safe, automatic progressive delivery on Cloud Run for the demo target, with a decision rule that is simple enough to explain and defend.
- Small codebase, with every engineering requirement traceable to a test (§9).
- Repeatable evaluation with honest, measured results (§10).
- Free-tier cost, with a budget alert created before anything else (§8).

**Non-goals (v1)**
- Managing arbitrary services. The controller acts only on services in an allowlist, and IAM grants access to the demo target only.
- UI, multi-region, Cloud Run Jobs, sticky sessions, header-based routing, or more than two judged metrics.
- Replacing Google Cloud Deploy. The README will compare the two honestly (§12 records what has and has not been verified).

---

## 2. Architecture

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

| Component | Runs on | Responsibility |
|---|---|---|
| **demo-target** | Cloud Run service, authentication required, `max_instances=3` | Small REST API. Faults (error rate, added latency) are set by environment variables, so a "bad release" is simply a new revision with different variables. `/healthz` is never faulted, so a bad revision still becomes Ready and is judged on live traffic. It returns an `X-Revision` header, which gives the load generator an independent record of which revision served each request. |
| **controller** | Cloud Run service, authentication required, `max_instances=2`, scales to zero | REST API (start, inspect, pause, resume, abort), the Cloud Tasks handler, the sweeper, the decision engine. Stateless. |
| **Firestore** | `(default)` database | `rollouts/{id}`, `rollouts/{id}/decisions/{seq}`, `locks/{service}` |
| **Cloud Tasks** | one queue | One-shot "wake up rollout X at seq N" tasks. This is the only scheduler. |
| **Cloud Scheduler** | one job | Sweeper: finds active rollouts that have gone quiet and re-enqueues them. A safety net, not the main path. |
| **Load generator** | local CLI (Java), optionally a Cloud Run Job | Constant-rate, open-loop traffic. It writes a CSV of every request (time, status, latency, revision). |
| **Scripts** | Bash + PowerShell | `setup`, `smoke`, `teardown` |

**Repository layout (proposed)**
```
pom.xml                    parent (Java 21)
target-service/            demo target
controller/                domain/ decision/ service/ ports/ adapters/ api/
loadgen/                   load generator + evaluation runner (one Java CLI, cross-platform)
infra/bootstrap/           Terraform: budget, API enablement, Artifact Registry
infra/main/                Terraform: IAM, Firestore, Tasks, Scheduler, Cloud Run, WIF
scripts/bash/  scripts/powershell/
.github/workflows/
docs/design.md  docs/measurements.md (written in M3)  eval/ (raw data, M5)
```
Inside the controller, `domain/` and `decision/` are pure Java with no Spring and no Google imports. Everything external (Firestore, Cloud Run, Monitoring, Tasks, clock) sits behind a port interface, so tests swap in fakes (§9).

**One rollout, end to end**
1. `POST /api/v1/rollouts` → the controller reads the service, pins the current stable revision, takes the per-service lock, writes the rollout (`DEPLOYING`, `seq=1`), enqueues task `seq=1`.
2. Each task fires, the handler does the single action its state calls for, enqueues the next task, and commits `seq+1` (§4.4).
3. DEPLOYING creates the canary revision at 0% traffic. SHIFTING sets the split. OBSERVING reads metrics for both revisions, runs the decision engine, and records the verdict with its numbers.
4. PROMOTE moves to the next step. ROLLBACK (or abort, or any timeout) puts 100% back on the stable revision.

---

## 3. Key decisions and alternatives rejected

| Decision | Alternatives | Why this one |
|---|---|---|
| **Cloud Tasks** as the only scheduler | In-process timers or `@Scheduled`. A polling loop. One Cloud Scheduler job per rollout. | The controller scales to zero, and background threads don't run reliably between requests on Cloud Run. Tasks are durable, and `scheduleTime` gives "evaluate in 60 s" with no process alive. |
| **`seq` compare-and-set** on one document | Distributed locks. Exactly-once delivery (does not exist). | Cloud Tasks is at-least-once. Making handlers idempotent and gating every write on `seq` turns "at least once" into "effectively once" (§4.4). |
| **Absolute, reconcile-style Cloud Run calls** (read, compare, write only if different) | Relative or incremental updates. | A retried or duplicated call converges to the same state. |
| **Decide and act are separate steps.** OBSERVING only decides and persists. SHIFTING and ROLLING_BACK act on the stored decision. | One handler that evaluates and shifts. | If a handler crashes after shifting, a retry would re-evaluate on newer data and might disagree with what it already did. Persisting the decision first rules this out. |
| **Pause freezes promotion but keeps judging** (rollback is never blocked) | Pause stops everything. | A paused canary at 25% with no monitoring is a hazard. |
| **Margin-based confidence bounds** (§5.4) | Fixed thresholds only. t-test or Mann-Whitney. Bayesian model. | Fixed thresholds ignore sample size and the stable baseline. Cloud Monitoring exposes only counts and histogram buckets, not raw samples, so tests that need raw samples are impossible. Wilson/Newcombe intervals and an exceedance test are closed-form, deterministic and explainable. |
| **Application-level optimistic concurrency** inside a short Firestore transaction | Hold a Firestore transaction across the slow work. | Firestore Standard transactions are pessimistic (document locks) by default (§12). So I do the slow work (metrics, Cloud Run) with **no lock held**, then run a millisecond-long transaction: "if `seq == expected`, write". That is optimistic concurrency, and it works under either Firestore mode. |
| **`(default)` Firestore database** | Named database | Only the `(default)` database has free quota. Named databases do not (§12). |
| **Google Cloud client libraries directly** | Spring Cloud GCP | Fewer layers and no version-lag risk. Auth is plain Application Default Credentials. |
| **Local Terraform state** (gitignored) | GCS backend | Single operator, disposable environment, and teardown stays trivially complete. The trade-off is that losing the state file orphans resources, so teardown also verifies by listing (§8.4). CI does not run Terraform. |
| **No secrets** | Secret Manager | IAM and ID tokens cover every authentication path, so I will not create Secret Manager resources "just in case". |
| **One Java CLI** for load generation and evaluation | Bash + PowerShell eval scripts | One cross-platform implementation, with thin wrapper scripts. |

---

## 4. Rollout state machine

### 4.1 States

```mermaid
stateDiagram-v2
  [*] --> DEPLOYING: POST /rollouts
  DEPLOYING --> SHIFTING: canary revision Ready at 0 percent
  DEPLOYING --> ROLLING_BACK: revision failed or deadline
  SHIFTING --> OBSERVING: split applied and confirmed
  SHIFTING --> COMPLETED: 100 percent applied
  SHIFTING --> ROLLING_BACK: shift deadline or drift
  OBSERVING --> OBSERVING: WAIT
  OBSERVING --> SHIFTING: PROMOTE to next step
  OBSERVING --> ROLLING_BACK: ROLLBACK or step timeout
  DEPLOYING --> ROLLING_BACK: abort
  SHIFTING --> ROLLING_BACK: abort
  OBSERVING --> ROLLING_BACK: abort
  ROLLING_BACK --> ROLLED_BACK: stable at 100 percent confirmed
  COMPLETED --> [*]
  ROLLED_BACK --> [*]
```

Steps are `1..4` = 5, 25, 50, 100%. OBSERVING exists for steps 1–3 only. At 100% the stable revision gets no traffic, so there is nothing left to compare against. PROMOTE at step 3 is therefore the last judgement, and step 4 is the commit. After it, the old stable revision stays at 0% for a manual rollback. I considered a hard-limit-only bake period at 100% and left it out for size (§13, Q8).

### 4.2 Transition table

| From | Trigger | To | Idempotent side effect |
|---|---|---|---|
| (new) | `POST /rollouts` accepted | DEPLOYING | Take the per-service lock. Record the stable revision. |
| DEPLOYING | Canary Ready | SHIFTING(1) | One `updateService` call: new template (image + env) with a deterministic revision name, **and** traffic pinned to `stable@100`. This is a single call, so there is no window where the new revision could receive traffic. |
| DEPLOYING | Revision failed, or deadline | ROLLING_BACK | None. The canary never had traffic. |
| SHIFTING(i) | Observed traffic equals target | OBSERVING(i) or COMPLETED | Set `stable = 100−p, canary = p` (step 4: canary 100, release the lock). |
| SHIFTING | Shift deadline, or drift detected | ROLLING_BACK | None |
| OBSERVING(i) | Verdict PROMOTE | SHIFTING(i+1) | None (decision only) |
| OBSERVING(i) | Verdict WAIT | OBSERVING(i) | None. Schedule the next evaluation. |
| OBSERVING(i) | Verdict ROLLBACK, or step timeout | ROLLING_BACK | None |
| any non-terminal | Abort, or rollout deadline | ROLLING_BACK | None |
| ROLLING_BACK | Stable at 100% confirmed | ROLLED_BACK | Set `stable = 100`. Release the lock. |
| COMPLETED / ROLLED_BACK | any | rejected (409) | None |

The transition function is pure: `(state, event) → state or IllegalTransition`. A unit test walks the full state × event matrix.

### 4.3 Persisted record

`rollouts/{id}` (one document, small, rewritten on every transition):

```
id, service, region
state, seq                      -- seq is the concurrency token
paused                          -- flag, not a state (§4.5)
stableRevision, canaryRevision, image, envOverrides
steps [5,25,50,100], stepIndex, stepStartedAt
nextWakeAt                      -- when the task for this seq is due (used by the sweeper)
metricFailures                  -- consecutive metric-read failures
config                          -- snapshot of all parameters at start (§5.5)
createdAt, updatedAt, finishedAt, finishReason
```
`rollouts/{id}/decisions/{seq}` holds the full numeric record of each evaluation (§5.8). It is written in the same transaction as the state change. `locks/{service}` holds `{rolloutId}` and is created together with the rollout. So "one active rollout per service" is atomic, and a second start gets 409.

### 4.4 Delivery protocol (how duplicates, late tasks and crashes are handled)

A task is only a wake-up. It carries `(rolloutId, seq)`, named `{rolloutId}-{seq}-{origin}`. Correctness never depends on name de-duplication. The documented de-duplication window is inconsistent across sources (§12), so names are never reused.

```
handle(rolloutId, taskSeq):
  r = store.get(rolloutId)
  if r is terminal            → 200, no-op
  if taskSeq <  r.seq         → 200, no-op   (stale or duplicate: already advanced)
  if taskSeq >  r.seq         → 503          (early: next task arrived before the commit, retried later)
  outcome = do the ONE action r.state asks for      (read metrics, or reconcile Cloud Run)
  next    = stateMachine.apply(r, outcome)
  scheduler.enqueue(next task, seq+1, at next.wakeAt)   (AlreadyExists = fine)
  store.compareAndSet(expectedSeq = r.seq, next)        (short transaction: if seq matches, write)
  CAS lost                    → 200, no-op   (another delivery or an API call won)
```

| Property | How it holds |
|---|---|
| **Never advances twice** | The CAS has exactly one winner per `seq`. Losers return 200 and do nothing. |
| **Late delivery is harmless** | `taskSeq < seq` → no-op. |
| **Crash after the side effect, before commit** | Cloud Tasks retries the same task. The reconcile re-asserts the same absolute state, then commits. |
| **Crash after enqueue, before commit** | The retry re-enqueues (AlreadyExists is fine) and commits. The next task, if it arrives early, gets 503 and is retried. This is why I enqueue **before** committing: with commit-then-enqueue, a crash in between would leave a committed state and no task, and the rollout would stall until the sweeper. |
| **A decision is acted on only once it is stored** | OBSERVING never touches Cloud Run. It only commits a verdict. |
| **Abort or pause racing a handler** | API calls use the same CAS and bump `seq`. Whichever loses re-reads. Tasks created by the API use origin `api`, so a stale `next` task cannot swallow them by name collision. |
| **A lost task** (queue purged, retries exhausted) | The sweeper (every 5 min) re-enqueues any active rollout whose `nextWakeAt` is more than 5 min overdue, using a unique name. The seq check makes this safe even if the original task also fires. |
| **No in-memory timers** | The production code has none. An architecture test fails the build on `@Scheduled`, `ScheduledExecutorService` or `Thread.sleep` in main code. Only the test/local fake queue uses a timer, and it is marked as a test double. |

Handlers do bounded work (≈2 Monitoring calls, ≤1 Cloud Run call, 1 transaction). A SHIFTING call whose long-running operation does not finish in ~60 s returns 503 and is retried. The retry reads the service first, and does not write again if the traffic already matches.

### 4.5 Pause, resume, abort

- **Abort** is rollback with reason `USER_ABORT`. The end state is `ROLLED_BACK`.
- **Pause** sets `paused=true`. Handlers that would **increase** exposure (leaving DEPLOYING, SHIFTING, a PROMOTE) hold and re-check. OBSERVING keeps evaluating, and a ROLLBACK verdict still rolls back. **Pause can never block a rollback.** The rollout deadline still applies.
- **Resume** clears the flag. I added resume because pause is useless without it (§13, Q3).

### 4.6 Controller restart

Nothing is held in memory. After a restart, or on a different instance, the next task reads Firestore and carries on. The integration tests "crash" the controller at every boundary and rebuild it over the same emulator state (§9).

---

## 5. Decision rule

### 5.1 What is compared

For the canary `c` and stable `s`, over the **same** window `[t0, t1)` and the same 60 s alignment:
- `n`: total requests. `e`: requests with `response_code_class = 5xx` (4xx are client errors).
- A latency histogram over all responses. A fast-failing canary must not look faster, and its errors are caught by the error test.

Two metrics are judged: **error rate** and **p95 latency**. Metrics are Cloud Run's built-in `run.googleapis.com/request_count` and `request_latencies`, per `revision_name`.

### 5.2 Window and delayed ingestion

Cloud Monitoring publishes Cloud Run metrics some minutes after they were sampled. The sources found give conflicting numbers (§12), so the design does not depend on one value:

- **`t1 = floor_to_minute(now − Λ)`**, with `Λ = 300 s` by default. That is above every figure found. M3 measures the real lag and records it in `docs/measurements.md`.
- **`t0 = max(stepStartedAt + settle, t1 − maxWindow)`**. `settle` (60 s) lets the traffic shift and the new instances warm up.
- **Freshness gate:** the stable revision always has traffic, because it keeps at least 50%. If its latest data point is older than two periods before `t1`, the pipeline is behind, so the verdict is WAIT (`METRICS_STALE`). I cannot use the canary for this check, because a canary can legitimately have no requests in a minute.
- Absent data means "not yet visible", not "zero". Zero requests plus a fresh stable series is a real zero, so it gives INSUFFICIENT_SAMPLE.
- Late points are picked up on the next evaluation, because each evaluation re-queries the whole window.

### 5.3 Gates, in order (first match wins)

| # | Gate | Condition | Verdict |
|---|---|---|---|
| 1 | Metrics readable | Read failed or timed out | WAIT (`METRICS_UNAVAILABLE`). After `K=3` consecutive failures → **ROLLBACK**. |
| 2 | Fresh | Stable series is stale | WAIT (`METRICS_STALE`) |
| 3 | **Hard limits** (fixed ceilings) | `n_c ≥ 50` and (`err_c ≥ 10%` or `p95_c ≥ 2000 ms`) | **ROLLBACK** (`HARD_LIMIT`). Applies even if the stable is just as bad: a ceiling is a ceiling. |
| 4 | Enough data | `n_c < N_min` or `n_s < N_min` (`N_min = 100`) | WAIT (`INSUFFICIENT_SAMPLE`) |
| 5 | Statistics (§5.4) | Either metric `REGRESSED` | **ROLLBACK** |
| 6 | Statistics | Both metrics `OK` **and** window ≥ `minWindow` (180 s) **and** not paused | **PROMOTE** |
| 7 | otherwise | | WAIT (`INCONCLUSIVE`) |
| T | **Step timeout** (default 20 min after `stepStartedAt`) | A WAIT-type verdict is still the outcome | **ROLLBACK** (`TIMEOUT_INSUFFICIENT_DATA` or `TIMEOUT_INCONCLUSIVE`) |

Rolling back is allowed below `N_min`, but only via the hard limit. Promoting always needs the full evidence. If the controller cannot show a release is safe, it does not promote.

### 5.4 The statistics

Each metric becomes `REGRESSED`, `OK` or `UNCERTAIN` against a **tolerated margin** `δ`. `Wilson(x, n, z)` is the Wilson score interval. `z_rb = 3.09` (99.9% one-sided) for rollback and `z_ok = 1.645` (95% one-sided) for promote.

**Error rate** (two proportions, Newcombe's hybrid-score interval for a difference):
```
p_c = e_c/n_c      p_s = e_s/n_s      d = p_c − p_s
d_lo = d − sqrt( (p_c − lo_c)² + (hi_s − p_s)² )      using Wilson at z_rb
d_hi = d + sqrt( (hi_c − p_c)² + (p_s − lo_s)² )      using Wilson at z_ok
REGRESSED  if d_lo > δ_err           (confident the canary is worse by more than the margin)
OK         if d_hi < δ_err           (confident it is within the margin)
UNCERTAIN  otherwise                 (default δ_err = 2 percentage points)
```

**p95 latency** (exceedance test on histogram buckets, no raw samples needed):
```
p95_s = 95th percentile of the stable histogram (linear interpolation inside a bucket)
τ     = max( p95_s × (1 + δ_rel),  p95_s + δ_abs )         defaults 20 %, 25 ms
k     = number of canary requests slower than τ   (interpolating inside the bucket containing τ)
q     = k / n_c         (if the canary's true p95 ≤ τ, at most 5 % of its requests exceed τ)
REGRESSED  if Wilson_lo(k, n_c, z_rb) > 0.05
OK         if Wilson_hi(k, n_c, z_ok) < 0.05
UNCERTAIN  otherwise
```
The absolute floor `δ_abs` stops a 5 ms → 7 ms change from counting as "+40%".

**Why it is built this way**
- The margin turns "is it different?" into "is it worse by more than I care about?". With large samples, a bare significance test flags trivial differences.
- The two confidence levels are deliberately lopsided. A false rollback is cheap (a redeploy), but a false promote is the harmful error. Rollback needs 99.9% confidence, and promote needs 95%.
- Fewer data means wider intervals, so the same formulas yield WAIT. Sample-size protection is built in, and gate 4 is the explicit backstop.
- The comparison is **relative to the stable revision at the same time**, which absorbs time-of-day effects and shared-dependency noise.

**Illustrative arithmetic** (design-time calculation, not a measured result): if the canary shows 0 errors, the Wilson upper bound at 95% is `z²/(n+z²)`. For the error test to say OK with `δ_err = 2 pp`, that needs about **n_c ≥ 133** canary requests. At 10 rps and a 5% split, the canary gets 0.5 rps, so that is about 4.5 minutes of visible data. A 1 pp margin would need about 268 requests and roughly double that time. This is the main cost of a tighter margin.

### 5.5 Parameters (defaults; snapshot into each rollout at start)

| Parameter | Default | Note |
|---|---|---|
| steps | 5, 25, 50, 100 | project requirement |
| `settle` | 60 s | after a shift, before data counts |
| `Λ` (ingestion lag) | 300 s | measured in M3 |
| `minWindow` / `maxWindow` | 180 s / 900 s | soak minimum for PROMOTE, cap on look-back |
| evaluation interval | 60 s | |
| `N_min` | 100 | per revision |
| step timeout | 20 min | then ROLLBACK if still undecided |
| `δ_err` | 2 pp | |
| `δ_rel`, `δ_abs` | 20 %, 25 ms | |
| `z_rb`, `z_ok` | 3.09, 1.645 | |
| hard limits | 10 % errors, p95 2000 ms, `n_c ≥ 50` | |
| `K` metric failures | 3 | |
| shift deadline / rollout deadline | 5 min / 90 min | |

All defaults are **fixed before the evaluation** and frozen in a git tag. They are not tuned on evaluation data (§10).

### 5.6 Resulting timeline (arithmetic from the defaults, 10 rps total)

Each step needs at least `settle + minWindow + Λ = 540 s` (9 min) after the shift before PROMOTE can happen. At the 5% step, reaching 133 canary requests pushes it to about 11 min. A healthy rollout therefore takes about **30 minutes**, and most of that is waiting for Monitoring. The **earliest rollback** for a bad release is about 8–10 min after the first shift (hard limit needs 50 requests, statistics need 100), and during that time the canary serves 5% of traffic. Metric latency sets a floor on exposure, and I will report it as a limitation.

### 5.7 Known weaknesses of this rule

- **Repeated looks.** Evaluating every minute means "OK at 95%" is checked many times, which inflates the chance of promoting a canary whose regression sits right at the margin. The 99.9% rollback bound is the mitigation on the other side. The evaluation reports both error types.
- **Margin-sized regressions are the weakest region by design.** Anything under `δ` is tolerated. The evaluation includes sub-margin faults and reports them separately, so the margin is not hidden.
- **Histogram resolution.** The p95 is estimated from Cloud Monitoring buckets. If the buckets are coarse, detection of small latency regressions is coarse. M3 reads the actual bucket layout. If it is too coarse, the fallback is documented in `docs/measurements.md` instead of quietly weakening the claim.
- **`τ` ignores the sampling noise in `p95_s`.** This is acceptable because `n_s ≥ n_c` at every step, but it is an approximation, and I will test it in simulation (§9).
- **Relative comparison cannot see a shared failure.** If stable and canary are both degraded below the hard limits, the canary looks "no worse" and may promote. That is inherent to comparing against a baseline.
- **Cold starts and JVM warm-up** can skew a 5% canary's p95. `settle` and `N_min` reduce this, and the evaluation measures the resulting false-rollback rate.
- Traffic splitting is per request, not per user, so a user can see both versions.

### 5.8 Decision record (logged as one JSON line and stored in `decisions/{seq}`)

The values below are illustrative, hand-computed to be self-consistent. M2 unit tests pin exact numbers.

```json
{"event":"decision","rolloutId":"r-7f3a9c21","seq":14,"step":2,"percent":25,
 "verdict":"WAIT","reason":"INCONCLUSIVE",
 "window":{"start":"2026-12-22T10:41:00Z","end":"2026-12-22T10:46:00Z","lagSeconds":300},
 "canary":{"revision":"demo-target-r7f3a9c21","n":612,"errors":3,"p95Ms":88.4},
 "stable":{"revision":"demo-target-00007","n":1840,"errors":4,"p95Ms":81.0},
 "errorTest":{"diff":0.0027,"lo":-0.0051,"hi":0.0101,"margin":0.02,"status":"OK"},
 "latencyTest":{"tauMs":106.0,"k":22,"q":0.036,"lo":0.019,"hi":0.0505,"status":"UNCERTAIN"},
 "hardLimits":{"errorRate":0.10,"p95Ms":2000,"tripped":false},
 "stepElapsedSeconds":412,"stepTimeoutSeconds":1200,"paused":false}
```

---

## 6. Failure cases

| # | Failure | Behaviour | Mechanism |
|---|---|---|---|
| 1 | Duplicate task delivery (even concurrent) | One wins, the rest are no-ops | CAS on `seq` (§4.4) |
| 2 | Late or stale delivery | No-op, acknowledged with 200 | `taskSeq < seq` |
| 3 | Early delivery (task before commit) | 503, retried | `taskSeq > seq` |
| 4 | Controller crash or restart at any point | Resumes from Firestore | No in-memory state, idempotent steps |
| 5 | Task lost, queue purged, retries exhausted | Sweeper re-enqueues within about 10 min | `nextWakeAt` overdue check |
| 6 | Metrics API error or timeout | WAIT. After `K=3` in a row → ROLLBACK. Never promote. | Gate 1 |
| 7 | Metrics delayed or stale | WAIT, then step timeout → ROLLBACK | `Λ` and freshness gate |
| 8 | Too little traffic (load generator down, low QPS) | WAIT, then step timeout → ROLLBACK | `N_min`, timeout |
| 9 | Canary fails to start or never becomes Ready | ROLLING_BACK. It never had traffic. | DEPLOYING deadline |
| 10 | Cloud Run API fails while shifting | Retried. After the 5 min shift deadline → ROLLING_BACK. | SHIFTING deadline |
| 11 | Cloud Run API fails while rolling back | Retried indefinitely with backoff. ERROR logs, and state stays visible as ROLLING_BACK. | Needs a human if the cause is permanent (§13, Q10). |
| 12 | Second rollout on the same service | 409 | `locks/{service}` |
| 13 | Service is already split, or its traffic is unreadable | Start refused (409/422) | Pre-flight check |
| 14 | Someone (or Terraform) changes traffic mid-rollout | Detected on the next tick → ROLLING_BACK (`DRIFT`) | Read-and-compare of the service each tick |
| 15 | Terraform `apply` fights the controller | Terraform ignores image, env, revision and traffic on the target (`ignore_changes`) | Exact attribute names verified with `terraform providers schema` in M1 |
| 16 | Firestore unavailable | Handler returns 5xx before any side effect → retried | Reads first |
| 17 | Stable revision deleted or broken before rollback | Rollback cannot succeed. This is flagged and needs a human. | Documented limitation |
| 18 | Canary and stable both degraded | Not detected by comparison. The hard limits still apply. | §5.7 |
| 19 | Invalid or poisoned task payload | 200 plus a WARN log (a non-2xx would retry forever) | Handler validation |
| 20 | Pause during a shift | Shift held. Rollback still allowed. | §4.5 |
| 21 | Rollout stalls for any reason | Overall deadline (90 min) → ROLLING_BACK | `rolloutDeadline`, enforced by the next task or the sweeper |

---

## 7. Security and IAM

Every Cloud Run service requires authentication (no `allUsers` invoker). Callers present a Google-signed ID token whose audience is the service URL, and need `roles/run.invoker` on that service.

| Identity | Roles (smallest scope possible) |
|---|---|
| `sa-target` (runs the demo target) | None |
| `sa-controller` (runs the controller) | `run.developer` **on the target service only**. `iam.serviceAccountUser` on `sa-target` (to deploy revisions that run as it). `cloudtasks.enqueuer` **on the queue**. `artifactregistry.reader` **on the image repository** (added after the first real rollout: Cloud Run's Admin API refuses to create a revision unless the caller itself may read the image). `iam.serviceAccountUser` on `sa-tasks`. `monitoring.viewer` and `datastore.user` at **project level**. |
| `sa-tasks` (identity on Tasks and Scheduler OIDC tokens) | `run.invoker` **on the controller only** |
| `sa-loadgen` | `run.invoker` **on the target services only**. When the evaluation Job exists (§14, row 9) it also gets `run.invoker` on the controller, and `storage.objectAdmin` **on the one results bucket**. The operator may impersonate it (`serviceAccountTokenCreator`) to run the load generator from a laptop. |
| Operator (a personal Google account) | `run.invoker` on the controller and the target, to call the APIs and run smoke tests |
| `sa-ci` (via Workload Identity Federation, M4) | `artifactregistry.writer` on the repo. `run.developer` on the two services. `iam.serviceAccountUser` on the runtime accounts. It does not run Terraform. |

Honest notes on the two project-level grants: Cloud Monitoring read access cannot be scoped to one service, so the controller can read all of the project's metrics (read-only). Firestore access is project-wide, and the project holds only this app's database. The controller also never gets IAM-admin rights, so it cannot widen its own access.

**Internal endpoints** (`/internal/*`) rely on Cloud Run IAM only. The sole invokers are the operator and `sa-tasks`. A forged call would still have to pass the `seq` check, and the worst it can do is trigger an early evaluation, which is harmless (§4.4). I considered verifying the caller's identity inside the app as defence in depth, and left it out for size (§13).

**CI:** GitHub Actions authenticates with Workload Identity Federation, with no key files anywhere. The provider's attribute condition restricts entry to this repository, using GitHub's numeric repository ID (Google's docs warn name-based conditions invite cybersquatting). Deploys are further restricted to `refs/heads/main`.

**Containers:** multi-stage Docker builds, non-root user, JRE-only runtime image.

---

## 8. Infrastructure, cost and teardown

### 8.1 Terraform layout
- `infra/bootstrap` (run first, once, by the operator): budget alert, API enablement, Artifact Registry repository (with a cleanup policy that keeps the last 3 images).
- `infra/main`: service accounts and IAM, Firestore `(default)`, Tasks queue, Scheduler job, Cloud Run services, WIF (M4). `demo_target_count` defaults to 1. The evaluation can raise it to run rollouts in parallel on separate services.
- `infra/main/eval.tf`, off unless `enable_eval_job` is set (`setup --with-eval` does that): one private Cloud Storage bucket for the results (`public_access_prevention` enforced, removed with the stack) and a Cloud Run Job that runs the load generator as `sa-loadgen`, one task, no retries, a 10 hour timeout, with the bucket mounted at `/results`.

The controller owns each service's image, env, revision and traffic after creation. Terraform owns everything else.

Terraform cannot create a Cloud Run service without an image. So `setup` builds and pushes the images to the bootstrap-created registry between the two applies.

### 8.2 Free tiers (read from the current pricing pages) and expected use

| Service | Free allowance | Expected use |
|---|---|---|
| Cloud Run (request-based billing) | 2M requests, 180k vCPU-s, 360k GiB-s per month, and 1 GiB North America egress. us-central1 is on the list. | Demo plus a 50-rollout evaluation, about 0.7M requests (estimate) |
| Cloud Tasks | 1M billable operations per month (API calls and delivery attempts) | A few thousand |
| Firestore (default DB) | 1 GiB, 50k reads/day, 20k writes/day, 20k deletes/day | About 4k writes on an evaluation day |
| Cloud Scheduler | 3 jobs per billing account | 1 |
| Cloud Monitoring | Google Cloud metrics are not chargeable. First 1M time series returned by read calls are free. | Tiny |
| Artifact Registry | 0.5 GiB | Probably slightly over (two JRE images). About $0.10 per GiB-month beyond that. |
| Cloud Logging | 50 GiB per project per month | Megabytes |
| Secret Manager | 6 versions | 0. Not used. |

**Expected cost: $0** for development and the demo, and likely $0 for the evaluation. **Worst case** for the evaluation if no free tier applied is about **$2**: roughly 19 service-hours at 10 rps is about 0.68M requests (~$0.27), 68k vCPU-s (~$1.64) and 34k GiB-s (~$0.09), all at us-central1 list prices. The arithmetic assumes billed instance time roughly equals wall-clock time, and I have not yet verified Cloud Run's billing rounding. **Ceiling for a runaway:** a fully busy target at its 3-instance cap costs about $0.27 per hour at list price. `min_instances = 0` everywhere, so idle cost is zero.

### 8.3 Budget and limits
- **Budget alert first.** The bootstrap stack creates a monthly budget (proposed: $5) with 50/90/100% alerts before any billable resource exists. Creating it needs permissions on the billing account, so the operator runs it.
- A budget alert only notifies and does not stop spending. This is unconfirmed until the budgets documentation is checked (§12). The real caps are `max_instances` (target 3, controller 2) and the fixed load generator rate.

### 8.4 Teardown
`scripts/teardown` runs `terraform destroy` for `main`, then `bootstrap` (the budget goes last). It then **verifies** by listing instead of trusting Terraform: Cloud Run services and jobs, Cloud Storage buckets, Tasks queues, Scheduler jobs, Firestore databases, Artifact Registry repos, our service accounts, WIF pools and the budget. It prints PASS or FAIL per category and exits non-zero if anything remains. It can optionally delete the whole project. Because the state is local, this listing is what makes "removes everything" a checked claim.

Known gotchas the design works around, still to be confirmed (§12): deleted Tasks queue names and WIF pool names may be unavailable for some time, so names carry a random suffix generated by `setup`. Logs are not "deleted"; they age out under retention rules at no cost. Revisions are removed with their service.

---

## 9. Testing and CI/CD

### 9.1 Layers
- **Unit (pure, fast):** the decision engine (known-answer tests against values computed independently in a scratch script, and property tests: "never PROMOTE when `n < N_min`", "never PROMOTE when metrics are unavailable") and the state machine (full transition matrix).
- **Offline simulation (M2):** the decision rule is run against synthetic traffic (healthy, various fault sizes) to estimate false rollbacks, misses and time to decision, **before** any cloud money is spent. Its output is labelled "simulation", never mixed with the measured evaluation, and it is the only place where parameters may be adjusted.
- **Integration:** the Firestore emulator, run through Testcontainers (Docker is installed here), with fake Cloud Run, Monitoring and Tasks adapters behind the ports. The fakes are scriptable (return these numbers, fail this call, crash here).
- **Smoke (post-deploy):** the `smoke` script hits the live services.

### 9.2 Requirement → proof

| Requirement | Proven by |
|---|---|
| Duplicate deliveries don't advance twice | Integration: N threads deliver the same `(id, seq)` at once, and exactly one transition occurs |
| Late deliveries | Integration: deliver `seq n` after `n+2`, and state is unchanged |
| Restart resumes | Integration: inject a crash after each boundary (side effect, enqueue, before commit), rebuild the controller over the same emulator, and compare the final state with an uncrashed run |
| No in-memory timers | Architecture test forbids timer APIs in main code |
| Never promote on too little data | Unit and property tests; integration with a fake Monitoring |
| Rollback on timeout | Integration with a fake clock |
| Delayed ingestion | Unit: stale freshness gives WAIT, and the window end is never later than `now − Λ` |
| Documented statistical comparison | Known-answer unit tests, plus §5.4 as the written method |
| Fail safe when metrics unreadable | Fake Monitoring throws: never PROMOTE, and K failures give ROLLBACK |
| Decisions logged with numbers | Test captures the log line and the stored `decisions/{seq}` document |
| Pause never blocks rollback | Integration |
| Auth required | Smoke: an unauthenticated request returns 403, and an authenticated one returns 200 |

### 9.3 Pipeline (GitHub Actions, M4)
`lint` (Spotless/Checkstyle, `terraform fmt -check`, `terraform validate`, tflint, hadolint, shellcheck, PSScriptAnalyzer) → `unit tests` → `integration tests` → `dependency scan` (Trivy filesystem mode) → `build images` → `image scan` (Trivy) → *(main only)* `push` → `deploy` → `smoke`. Each stage has `needs:` on the previous one, so a failed check blocks the deploy. Branch protection makes the checks required. Dependabot is enabled for Maven, Actions and Docker.

---

## 10. Evaluation plan

**Method.** `loadgen eval` runs a shuffled (seeded) list of scenarios. For each one it deploys a new revision with the scenario's faults through the real controller, drives 10 rps of open-loop traffic, waits for COMPLETED or ROLLED_BACK, and records the result. Open-loop means a slow canary cannot reduce its own request rate.

**Scenario classes (fixed before the first real run; see §14 for how this differs from the approved draft):**

| Class | Fault (set on the target through `FAULT_ERROR_RATE`, `FAULT_LATENCY_MS`) | Runs | Expected |
|---|---|---|---|
| Healthy (control) | none | 20 | promoted |
| Bad, hard-limit path | +25 pp errors | 10 | rolled back by the hard limit |
| Bad, statistical path | +6 pp errors (5 runs) or +200 ms latency (5 runs) | 10 | rolled back by the statistical test |
| Bad, subtle | +3 pp errors (5 runs) or +60 ms latency (5 runs) | 10 | the hardest case; may end in a timeout rollback |

The order is a seeded shuffle (seed 42), so the same command always plans the same sequence. A release that is bad but was promoted is reported as a miss, and the next run starts from a reset service.

**Measures, with definitions**
- **Bad releases rolled back (%)**: per class, with a 95% Wilson interval. Headline "bad" means the two classes beyond the margin.
- **Healthy releases wrongly rolled back (%)**: from the healthy class, with a Wilson interval, and **split by reason** (statistical vs timeout vs hard limit).
- **Time to rollback**: from the moment the first canary traffic is applied to `ROLLED_BACK`, plus the same figure from rollout start.
- **Share of traffic exposed to the bad version**: canary-served requests ÷ all requests between first shift and rollback, counted from the load generator's own CSV (`X-Revision`), so the number does not depend on Cloud Monitoring.

**Raw data.** Per-rollout JSON (state transitions with timestamps, decision records) and the per-request CSVs are committed under `eval/`. The README documents the method, the exact parameters, the git tag, seeds, and the raw data location. Infrastructure-caused runs (for example a Cloud Run outage) are counted and listed, never silently dropped.

**Resolution warning.** With 5 runs per class, a result of 5/5 has a 95% lower bound of about 57%. With 20 healthy runs, 0 wrong rollbacks has an upper bound of about 16%. Those intervals go in the README as they are. Tighter intervals need more runs and more time.

**Where it runs.** On a Cloud Run Job (§14, row 9), not on a laptop, because a run of hours must not depend on a machine staying awake. Results are written to a Cloud Storage bucket as each release finishes, and a restarted Job continues from `results.csv` instead of repeating releases.

**Estimate (preview, re-estimated from measured numbers before the run).** 50 rollouts: healthy ≈ 30 min each, caught bad ≈ 12 min each, sub-margin ≈ 30 min each (if tolerated), for about **19 service-hours**. Sequentially that is about 19 h wall-clock. With 4 parallel target services (`demo_target_count = 4`) it is about **5 h**. Cost is $0 expected, at most about $2 (§8.2). The run is started only after the operator approves the final estimate.

---

## 11. Milestones

Each milestone has a verification step before the next one starts. Commits are small.

| M | Deliverable | Operator steps | How to verify |
|---|---|---|---|
| **1** | Demo target (+ Dockerfile), `infra/bootstrap` (budget first), `infra/main` (target, IAM, registry), `setup`/`smoke`/`teardown` in Bash and PowerShell, load generator skeleton | Create or choose a GCP project and link billing. Run `gcloud auth login` and `gcloud auth application-default login`. Install JDK 21, Maven and the gcloud CLI. Run `terraform apply` for bootstrap. | `terraform plan` shows only expected resources. Smoke: authed GET returns 200, unauthed returns 403, injected faults visible. `teardown` leaves nothing. |
| **2** | Domain, state machine, decision engine, Firestore adapter, fakes, local controller run, offline simulation | Nothing beyond the tools | `mvn test` green. A local rollout against the fakes completes, rolls back, and survives a simulated crash. Simulation report. |
| **3** | Real adapters (Cloud Run Admin v2, Monitoring, Tasks), sweeper, deploy the controller, measure ingestion lag and bucket layout | Re-run `setup` | A real healthy rollout completes. A real bad one rolls back. `docs/measurements.md` records lag and buckets, and defaults are updated before the evaluation freeze. |
| **4** | CI/CD with WIF, scans, branch protection | Create the GitHub repo and enable required checks | A deliberately failing check blocks deploy. The pipeline deploys a green commit. |
| **5** | Evaluation run, README (method, raw data, limitations, Cloud Deploy comparison) | Approve the run estimate | Re-running the script reproduces the tables. |

---

## 12. Verification status of external facts

The design must not rest on remembered API behaviour, so every external fact is graded here. Pricing pages were read in full. For several other topics only excerpts of the official docs were available, and some facts are still unverified. **The design avoids depending on any unverified value.** Each one is checked at the milestone named.

**Read from the current page, or excerpted from official docs**
- **Cloud Run traffic:** deploy with `--no-traffic`, then `update-traffic --to-revisions REVISION=PERCENT`, are documented. The v2 `TrafficTarget` has `type`, `revision`, `percent` (default 0) and `tag`. *(excerpts)*
- **Cloud Run free tier and prices:** 180k vCPU-s, 360k GiB-s, 2M requests; us-central1 $0.000024/vCPU-s, $0.0000025/GiB-s. The per-request price cell was ambiguous in the extracted table, so $0.40 per million requests is treated as unconfirmed.
- **Other free tiers:** Cloud Tasks (1M ops), Scheduler (3 jobs), Monitoring (GCP metrics free, 1M series read), Artifact Registry (0.5 GiB), Secret Manager (6 versions), Logging (50 GiB/project). Firestore: 1 GiB, 50k reads, 20k writes and 20k deletes per day. **Only one free database per project, and named databases get no free quota.**
- **Firestore transactions:** Standard edition defaults to pessimistic (locking), Enterprise to optimistic, set per database. Client libraries retry on contention. *(excerpts)*
- **Cloud Run authentication:** Google-signed ID token, audience = service URL, `roles/run.invoker`. The token goes in `Authorization` or `X-Serverless-Authorization`.
- **Workload Identity Federation:** direct federation is preferred, but minting ID tokens needs a service account. Google advises numeric ID claims in conditions.
- **Cloud Deploy:** canary on Cloud Run splits traffic by percentage and has a `verify` option. It also has **deploy analysis**, which uses Cloud Monitoring alert policies. If an alert fires, the job fails and the rollout fails. *(excerpts; full pages not yet read)*
- **Library versions** (Maven Central metadata, 2026-12-17): Spring Boot 4.2.1, `libraries-bom` 26.97.0, `google-cloud-run` 0.106.0.

**Conflicting or unverified, to check before relying on them**

| Item | What was found | Handling | Check at |
|---|---|---|---|
| Metric visibility delay for Cloud Run metrics (one live sample: about 7 s; see [measurements.md](measurements.md)) | 120 s (third-party), 180 s (Knative metric page). A figure of 240 s is also commonly quoted and is unconfirmed. | `Λ = 300 s` default, freshness gate, measure | M3 |
| `request_latencies` bucket layout | **Measured 2026-12-24:** exponential, scale 10, growth 1.1, 168 finite buckets; trailing zero buckets are omitted from `bucketCounts` (this broke the first version of the adapter) | Read `bucketOptions` from the response; zero-fill short arrays | Done, [measurements.md](measurements.md) |
| Cloud Tasks name de-duplication window | 1 h, 24 h and 9 days in different sources | Never reuse a name | M3 |
| Cloud Tasks success codes, unlimited retries, max dispatch deadline | Page not read | Return 2xx for no-ops. Use a high `maxAttempts` plus the sweeper. | M3 |
| Cloud Run v2 `etag` semantics, revision naming rule, long-running operation shape, idempotent re-submit | Page not read | Read-modify-write with retry. Name = `{service}-{rolloutId8}`. | M3 |
| `REDUCE_SUM` over distribution metrics | Not found | Fallback: sum buckets client-side | M3 |
| Terraform attribute names (`ignore_changes`, traffic, `deletion_protection`) | **Verified:** the stacks validated against the provider schema and applied cleanly on 2026-12-24 | None needed | Done |
| `K_REVISION` env var in the container | **Verified 2026-12-24:** the `X-Revision` header shows the revision name | None needed | Done |
| Budgets: permissions and "notify only" | Page not read | Run by the operator. Assume notify-only. | M1 |
| WIF pool, Tasks queue and Firestore DB name reuse after delete | Recollection | Random name suffix | M1 |
| Cloud Run billing granularity | Not read | Estimates marked as estimates | M5 |
| Cloud Deploy analysis details | Excerpts only | The README claims only what has been read in full | M5 |

The table is cleared as each item is verified against the current documentation or measured on the live services, and the results are recorded in `docs/measurements.md`.

**Cloud Deploy.** Deploy analysis means Google's own product can already gate a canary on live metrics, so Canary Gate is not novel in doing that. What it adds is a different decision rule: a comparison against the stable revision over the same window, a sample-size gate, explicit ingestion-lag handling, a timeout, and logged numbers. The README states only what has been verified, and does not say Cloud Deploy lacks something unless that has been read in its documentation.

---

## 13. Decisions and defaults

| # | Question | Decision |
|---|---|---|
| 1 | GCP project and region | A new dedicated project in `us-central1` (on the Cloud Run free-tier list). One project makes teardown clean. |
| 2 | Budget amount | $5 per month, alerts at 50/90/100% |
| 3 | Pause semantics | Pause freezes promotion but keeps judging and can still roll back. **Resume** is included. |
| 4 | Margins and ceilings | Errors +2 pp, p95 +20% and at least +25 ms. Hard limits 10% errors and 2000 ms. A tighter 1 pp margin doubles the wait. |
| 5 | Time per healthy rollout | About 30 min, mostly metric lag. The evaluation takes about 19 service-hours. |
| 6 | Terraform state | Local and gitignored, not a GCS backend |
| 7 | Sweeper (Cloud Scheduler) | Include it. It is one of 3 free jobs, and it closes the "lost task leaves a canary at 25%" hole. |
| 8 | After 100% | No bake period. The old revision stays at 0% for manual rollback. |
| 9 | Evaluation scale | 50 rollouts on 4 parallel targets (about 5 h) instead of sequential (about 19 h) |
| 10 | Rollback that cannot be applied (permissions, deleted revision) | Retry forever and log ERROR. No automated escalation or paging. |
| 11 | CI deploy of the target | CI deploys the controller directly, and starts a Canary Gate rollout for the target (dogfooding), then polls its result. If that proves heavy in M4, it falls back to a plain deploy. |
| 12 | Spring Boot version | 4.2.x (current on Maven Central). If it conflicts with the Google libraries in an early M2 spike, fall back to 3.5.x and record why. |
| 13 | Commit policy | Small commits, one per logical change, directly on `main`. |

**Local tooling:** JDK 21, Maven, Docker, Terraform and the gcloud CLI.

---

## 14. Changes since approval

Recorded here so that the document and the code do not disagree silently.

| # | Approved draft | What was built | Why |
|---|---|---|---|
| 1 | `scripts/bash/` and `scripts/powershell/` | `scripts/*.sh` and `scripts/*.ps1` side by side, sharing a `lib` file per shell | Two small directories were more structure than six files need |
| 2 | Evaluation includes a sub-margin class (1 pp errors), "expected to be tolerated" | No such class. The subtle class is +3 pp errors or +60 ms latency | The offline simulation (`docs/simulation.md`) showed a real +1 pp regression is promoted in only about half the runs. The rest end in `TIMEOUT_INCONCLUSIVE` and roll back, because the test cannot show the difference is below the margin within the step timeout. That is a statistical-power limit, so it is listed as a limitation rather than as a scenario whose expected outcome the design cannot guarantee. No decision parameter was changed because of it. |
| 3 | Decision 11: CI deploys the controller and starts a canary rollout of the target (dogfooding) | CI deploys the controller by image digest and checks it with and without a token. It publishes the target image but does not roll it out | A rollout needs live traffic for about 30 minutes, which a pipeline job should not hold open. The canary path is exercised by `scripts/smoke --full` and by the evaluation. |
| 4 | Dependency scan: Trivy in filesystem mode | Trivy on a CycloneDX SBOM built from the resolved Maven dependency graph, plus Trivy filesystem mode for misconfiguration and secrets | Filesystem mode on the pom files printed "Dependency version cannot be determined" and reported 0 findings without seeing the managed versions. The SBOM lists 123 resolved components. |
| 5 | Image scan after build | The image is built once, saved as a tar, scanned, and the same tar is what the deploy job pushes | So the scanned bytes are the deployed bytes |
| 6 | Runtime base `distroless/java21-debian12` | `distroless/java21-debian13` | On 2026-12-23 the Debian 12 image had 18 HIGH or CRITICAL findings with a fix available (libexpat, libc6, zlib and others), which the pipeline's own scan rejects. The Debian 13 image had none. |
| 7 | Branch protection makes the checks required | Not configured. Deploy has `needs:` on every check, so a failed check still blocks it | Commits go straight to `main` (decision 13), which required checks would prevent |
| 8 | Dependabot for Maven, Actions and Docker | Also Terraform. It ignores the `maven` build image, whose tag floats within Java 21 | Its only proposal was Java 27, which is not an LTS release |
| 9 | The evaluation is run by `loadgen eval` from the operator's machine | The same program runs as a Cloud Run Job (`infra/main/eval.tf`, `scripts/eval.sh`) and writes to a private bucket. It authenticates with the Job's own service account (`--adc`), so no token has to be created for it. The laptop path still works (`--impersonate`). | Measuring from a laptop failed: its sleep froze background processes and shifted timestamps ([measurements](measurements.md)), and the run takes about six hours. This adds a Job, a bucket and three IAM bindings, which `teardown` now lists and checks. |

**Still unverified in the pipeline (check at the first real deploy):** the deploy job asks Google for an ID token for the CI service account through Workload Identity Federation (`token_format: id_token`). The documented grant is `roles/iam.workloadIdentityUser`. Whether that role includes the permission to mint ID tokens was not confirmed from the documentation. If the step fails with a permission error, the fix is to also grant `roles/iam.serviceAccountTokenCreator` on that one service account.

**A budget lost to a failed lookup (2026-12-24).** `setup` and `teardown` read the billing account with one `gcloud` call and passed it to Terraform with `-auto-approve`. While applying the bootstrap stack by hand, that call was rate-limited (HTTP 429), the account came back empty, and Terraform deleted the existing budget before failing to create its replacement, so the project had no budget alert for a few minutes. The budget was recreated (USD 5, alerts at 50%, 90% and 100%) and confirmed by listing it. Both scripts now retry the lookup, check the account's format and stop before changing anything (`scripts/tests/billing_account_test.sh`); I also stopped applying with an unchecked variable myself.

**First real deployment (2026-12-24).** Setup and the smoke test ran against a real project. Two things the design had wrong were found and fixed: Google's front end answers `/healthz` on `*.run.app` itself, so authentication cannot be checked there; and the Monitoring adapter rejected the real latency distributions because Cloud Monitoring omits trailing zero buckets. Details and the evidence are in [measurements.md](measurements.md). Terraform also needed one ordering fix to bootstrap a project that has no APIs enabled yet.
