#!/usr/bin/env bash
# Runs the evaluation as a Cloud Run Job, so that it does not depend on your laptop being awake.
# Needs setup.sh --with-eval first.
#
#   scripts/eval.sh start  --project PROJECT_ID [--yes] [--dry-run]
#   scripts/eval.sh status --project PROJECT_ID
#   scripts/eval.sh fetch  --project PROJECT_ID [--out DIR]
#
# start   begins the run (about 6 to 7 hours for the 50 releases). It resumes from the results already
#         in the bucket, so starting again after a crash continues instead of repeating.
# status  shows the latest execution and how many releases have finished.
# fetch   copies everything the run wrote (results.csv, report.md and one folder per release with the
#         request log, rollout and decisions) into DIR, default eval/ in this repository.
set -euo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

parse_common_args "$@"
ACTION=""
OUT_DIR="$REPO_ROOT/eval"
set -- "${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}"
while [ $# -gt 0 ]; do
  case "$1" in
    start | status | fetch)
      [ -z "$ACTION" ] || die "give one action only."
      ACTION="$1"
      shift
      ;;
    --out)
      OUT_DIR="${2:?--out needs a value}"
      shift 2
      ;;
    *) die "unknown argument: $1" ;;
  esac
done
[ -n "$ACTION" ] || die "usage: scripts/eval.sh start|status|fetch --project PROJECT_ID"
resolve_project

need gcloud "Install the Google Cloud CLI."
need terraform "Install Terraform."

JOB="$(capture "canary-gate-eval" tf_output "$MAIN_DIR" eval_job 2>/dev/null)" ||
  die "no evaluation Job in this deployment. Create it with: scripts/setup.sh --project $PROJECT_ID --with-eval"
BUCKET="$(capture "example-eval-bucket" tf_output "$MAIN_DIR" eval_bucket)"
[ -n "$JOB" ] && [ -n "$BUCKET" ] || die "no evaluation Job or bucket in this deployment. Create them with: scripts/setup.sh --project $PROJECT_ID --with-eval"

finished_runs() {
  gcloud storage cat "gs://$BUCKET/evaluation/results.csv" 2>/dev/null | tail -n +2 | grep -c . || true
}

case "$ACTION" in
  start)
    cat <<MSG

About to start the evaluation Job $JOB in project $PROJECT_ID.

  - 50 releases (20 healthy, 30 with an injected fault), 3 at a time, 10 requests/s to each target.
  - About 6 to 7 hours. About 0.6 million requests. Nothing needs your computer after this starts.
  - Expected cost: \$0 on the free tiers. Worst case, with no free tier, about \$2 (an estimate: the
    run is billed by Cloud Run, not by this script). The budget alert only notifies, it does not stop.
  - Releases already finished in gs://$BUCKET/evaluation are kept and not repeated.

MSG
    confirm "Start the evaluation?"
    run gcloud run jobs execute "$JOB" --project "$PROJECT_ID" --region "$REGION" --async
    echo "Watch it:  scripts/eval.sh status --project $PROJECT_ID"
    ;;
  status)
    if [ "$DRY_RUN" = 1 ]; then
      echo "[dry-run] would show the latest execution of $JOB and how many releases have finished"
      exit 0
    fi
    log "Latest execution"
    gcloud run jobs executions list --job "$JOB" --project "$PROJECT_ID" --region "$REGION" --limit 1 \
      --format='table(name,status.runningCount:label=RUNNING,status.succeededCount:label=SUCCEEDED,status.failedCount:label=FAILED,status.completionTime:label=COMPLETED)'
    log "Finished releases: $(finished_runs) of 50"
    ;;
  fetch)
    log "Copying gs://$BUCKET/evaluation to $OUT_DIR"
    run mkdir -p "$OUT_DIR"
    run gcloud storage rsync --recursive "gs://$BUCKET/evaluation" "$OUT_DIR"
    echo "Done. The summary is $OUT_DIR/report.md; rebuild it any time with:"
    echo "  java -jar loadgen/target/loadgen.jar report --dir $OUT_DIR"
    ;;
esac
