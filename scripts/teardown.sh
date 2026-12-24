#!/usr/bin/env bash
# Removes everything setup.sh created, then CHECKS that it is gone by listing what is left in the
# project, instead of trusting Terraform's say-so.
#
#   scripts/teardown.sh --project PROJECT_ID [--region us-central1] [--yes] [--delete-project]
#                       [--discard-results] [--dry-run]
#
# --delete-project also deletes the whole Google Cloud project (recoverable for 30 days).
# --discard-results is required if the evaluation bucket still holds results, because they are
# deleted with it and cannot be brought back. Copy them first with scripts/eval.sh fetch.
set -euo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

DELETE_PROJECT=0
DISCARD_RESULTS=0
parse_common_args "$@"
for arg in "${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}"; do
  case "$arg" in
    --delete-project) DELETE_PROJECT=1 ;;
    --discard-results) DISCARD_RESULTS=1 ;;
    *) die "unknown argument: $arg" ;;
  esac
done
resolve_project

need terraform "Install Terraform."
need gcloud "Install the Google Cloud CLI."

confirm "This destroys every Canary Gate resource in project $PROJECT_ID."

BILLING_ACCOUNT="$(billing_account "$PROJECT_ID")"

# The results bucket is removed with everything else, contents included. Not even --yes may do that
# by accident: with results in it, teardown stops unless --discard-results was given.
if [ "$DRY_RUN" != 1 ]; then
  EVAL_BUCKET="$(terraform -chdir="$MAIN_DIR" output -raw eval_bucket 2>/dev/null || true)"
  if [ -n "$EVAL_BUCKET" ] && [ -n "$(gcloud storage ls "gs://$EVAL_BUCKET" 2>/dev/null | head -n 1)" ]; then
    if [ "$DISCARD_RESULTS" = 1 ]; then
      warn "deleting the evaluation results in gs://$EVAL_BUCKET, as --discard-results says."
    else
      die "gs://$EVAL_BUCKET still holds evaluation results and teardown would delete them. Copy them with: scripts/eval.sh fetch --project $PROJECT_ID   then repeat with --discard-results. Nothing was changed."
    fi
  fi
fi

# The variables only need to exist for a destroy; their values are not used.
log "Destroying infra/main"
run terraform -chdir="$MAIN_DIR" init -input=false
run terraform -chdir="$MAIN_DIR" destroy -input=false -auto-approve \
  -var "project_id=$PROJECT_ID" -var "region=$REGION" \
  -var "target_image=unused" -var "controller_image=unused" -var "operator_member=user:unused@example.com"

log "Destroying infra/bootstrap (the budget goes last)"
run terraform -chdir="$BOOTSTRAP_DIR" init -input=false
run terraform -chdir="$BOOTSTRAP_DIR" destroy -input=false -auto-approve \
  -var "project_id=$PROJECT_ID" -var "region=$REGION" -var "billing_account_id=$BILLING_ACCOUNT"

# ---------------------------------------------------------------------------- verification

FAILED=0

# check_empty LABEL COMMAND...: PASS if the command prints nothing.
check_empty() {
  local label="$1"
  shift
  local left
  if [ "$DRY_RUN" = 1 ]; then
    printf '[dry-run] would check: %s\n' "$label"
    return
  fi
  left="$("$@" 2>&1 || true)"
  if [ -z "$left" ]; then
    printf 'PASS  %s\n' "$label"
  else
    printf 'FAIL  %s still has:\n%s\n' "$label" "$left"
    FAILED=1
  fi
}

log "Verifying that nothing is left in $PROJECT_ID"
check_empty "Cloud Run services" gcloud run services list --project "$PROJECT_ID" --region "$REGION" --format='value(name)'
check_empty "Cloud Run jobs" gcloud run jobs list --project "$PROJECT_ID" --region "$REGION" --format='value(name)'
check_empty "Cloud Storage buckets" gcloud storage buckets list --project "$PROJECT_ID" --format='value(name)'
check_empty "Cloud Tasks queues" gcloud tasks queues list --project "$PROJECT_ID" --location "$REGION" --format='value(name)'
check_empty "Cloud Scheduler jobs" gcloud scheduler jobs list --project "$PROJECT_ID" --location "$REGION" --format='value(name)'
check_empty "Firestore databases" gcloud firestore databases list --project "$PROJECT_ID" --format='value(name)'
check_empty "Artifact Registry repositories" gcloud artifacts repositories list --project "$PROJECT_ID" --location "$REGION" --format='value(name)'
check_empty "Service accounts (cg-*)" gcloud iam service-accounts list --project "$PROJECT_ID" --filter='email~^cg-' --format='value(email)'
check_empty "Workload Identity pools" gcloud iam workload-identity-pools list --project "$PROJECT_ID" --location global --format='value(name)'
check_empty "Budgets" gcloud billing budgets list --billing-account "$BILLING_ACCOUNT" --billing-project "$PROJECT_ID" --filter="displayName~canary-gate.*$PROJECT_ID" --format='value(name)'

if [ "$DRY_RUN" != 1 ]; then
  echo "Note: Cloud Logging entries age out under the project's retention rules at no cost, and enabled"
  echo "APIs are left enabled. Neither is billable. Deleted queue and pool names stay reserved for a"
  echo "while; setup.sh uses fresh random names, so that never blocks a new setup."
fi

if [ "$FAILED" = 1 ]; then
  die "teardown INCOMPLETE: see the FAIL lines above."
fi

if [ "$DELETE_PROJECT" = 1 ]; then
  confirm "Also delete the whole project $PROJECT_ID?"
  run gcloud projects delete "$PROJECT_ID" --quiet
fi
if [ "$DRY_RUN" = 1 ]; then
  log "Dry run: nothing was destroyed and nothing was verified."
else
  log "Teardown verified: nothing from Canary Gate is left."
fi
