# Evaluation results

Measured against real Cloud Run, Cloud Monitoring and Cloud Tasks. Computed from `results.csv` by `loadgen report`; nothing here is estimated or edited by hand.

| | |
|---|---|
| Started | 2026-12-24T05:24:33.478046348Z |
| Finished | 2026-12-24T11:54:17.957691274Z |
| Seed | 42 |
| Target services | demo-target, demo-target-2, demo-target-3 |
| Load per service | 10.0 requests/s |
| Image | us-central1-docker.pkg.dev/canary-gate/canary-gate/demo-target:1dd0aef-1798067406 |

50 rollouts recorded: 50 judged (20 healthy, 30 with an injected fault), 0 could not be judged and are listed below, not counted.

## The four measures

- **Bad releases rolled back**: 30 / 30 = **100.0%** (95% CI 88.6–100.0%)
- **Healthy releases wrongly rolled back**: 0 / 20 = **0.0%** (95% CI 0.0–16.1%)
- **Time to rollback** (rolled-back bad releases): from rollout start: median 11.9 min, p90 21.7 min, max 35.3 min; from the first request the bad version served: median 11.3 min, p90 21.1 min.
- **Share of traffic exposed to the bad version** (requests answered by it, as a share of all requests, from rollout start to the end of the rollout): rolled-back bad releases: median 4.6%, mean 5.2%, p90 4.9%, max 16.8%. Counting promoted bad releases too: mean 5.2% over 30 runs.

## By scenario

| Scenario | Kind | Runs | Rolled back | 95% CI | Promoted | Median time | Median exposure | Finish reasons |
|---|---|---:|---:|---|---:|---:|---:|---|
| healthy | HEALTHY | 20 | 0 (0%) | 0–16% | 20 | 34.6 min | 26.1% | {PROMOTED=20} |
| errors +25pp | HARD_LIMIT | 10 | 10 (100%) | 72–100% | 0 | 10.7 min | 4.3% | {HARD_LIMIT_ERROR_RATE=10} |
| errors +6pp | STATISTICAL | 5 | 5 (100%) | 57–100% | 0 | 12.6 min | 4.5% | {HARD_LIMIT_ERROR_RATE=1, STATISTICAL_REGRESSION=4} |
| latency +200ms | STATISTICAL | 5 | 5 (100%) | 57–100% | 0 | 12.6 min | 4.6% | {STATISTICAL_REGRESSION=5} |
| errors +3pp | SUBTLE | 5 | 5 (100%) | 57–100% | 0 | 22.7 min | 4.9% | {STATISTICAL_REGRESSION=1, TIMEOUT_INCONCLUSIVE=4} |
| latency +60ms | SUBTLE | 5 | 5 (100%) | 57–100% | 0 | 12.8 min | 4.6% | {STATISTICAL_REGRESSION=5} |

## Rollouts that could not be judged

None.

## Definitions

- *Bad release*: a release with an injected fault (errors or added latency). *Healthy*: none.
- *Time*: from the controller's creation of the rollout to the moment it finished, by its own timestamps.
- *Exposure*: requests whose `X-Revision` response header names the canary revision, divided by all requests sent by the load generator in that window. Requests that got no answer count in the denominator.
- *CI*: 95% Wilson score interval.
