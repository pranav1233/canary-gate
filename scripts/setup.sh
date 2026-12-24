#!/usr/bin/env bash
# Creates Canary Gate in one dedicated Google Cloud project.
#
#   scripts/setup.sh --project PROJECT_ID [--region us-central1] [--with-eval] [--yes] [--dry-run]
#
# --with-eval also creates what the evaluation needs: two more demo targets, a Cloud Run Job that runs
# the load generator, and one private Cloud Storage bucket for its results (see scripts/eval.sh).
#
# Order matters for cost: the budget alert is created first, then the images, then everything else.
# You run the logins and link billing yourself; this script checks they are done and stops if not.
set -euo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

WITH_EVAL=0
parse_common_args "$@"
for arg in "${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}"; do
  case "$arg" in
    --with-eval) WITH_EVAL=1 ;;
    *) die "unknown argument: $arg" ;;
  esac
done
resolve_project

log "Checking tools"
need terraform "Install it from https://developer.hashicorp.com/terraform/install"
need docker "Install Docker Desktop or Docker Engine, and start it."
need gcloud "Install the Google Cloud CLI: https://cloud.google.com/sdk/docs/install"
need git "Install git."
if [ "$DRY_RUN" != 1 ]; then
  docker info >/dev/null 2>&1 || die "the Docker daemon is not running."

  log "Checking your Google Cloud login"
  [ -n "$(gcloud auth list --filter=status:ACTIVE --format='value(account)')" ] ||
    die "you are not logged in. Run: gcloud auth login"
  gcloud auth application-default print-access-token >/dev/null 2>&1 ||
    die "Terraform needs application default credentials. Run: gcloud auth application-default login"

  log "Checking project $PROJECT_ID"
  gcloud projects describe "$PROJECT_ID" --format='value(projectId)' >/dev/null 2>&1 ||
    die "project $PROJECT_ID does not exist or you cannot see it. Create a new dedicated project first."
  [ "$(gcloud billing projects describe "$PROJECT_ID" --format='value(billingEnabled)' 2>/dev/null)" = "True" ] ||
    die "project $PROJECT_ID has no billing account. Link one yourself (this script will not): https://console.cloud.google.com/billing/linkedaccount?project=$PROJECT_ID"
fi

BILLING_ACCOUNT="$(billing_account "$PROJECT_ID")"

EVAL_NOTE=""
if [ "$WITH_EVAL" = 1 ]; then
  EVAL_NOTE="
  4. For the evaluation: two more demo targets (max 3 instances each), a Cloud Run Job that runs the
     load generator (a third image), and one private Cloud Storage bucket for its results."
fi

cat <<MSG

About to create resources in project $PROJECT_ID ($REGION):

  1. A \$5/month budget with alerts at 50%, 90% and 100%.   (alerts only; they do not stop spending)
  2. An Artifact Registry repository, then two container images pushed to it.
  3. Cloud Run services: one demo target (max 3 instances) and the controller (max 2 instances),
     both scaling to zero, both requiring authentication. Firestore, a Cloud Tasks queue and a
     Cloud Scheduler job.$EVAL_NOTE

Expected cost: \$0 on the free tiers. Nothing here runs when idle. Worst case for the evaluation
run, with no free tier at all, is about \$2. Remove everything with scripts/teardown.sh.

MSG
confirm "Create these resources?"

# 1. Budget and registry first.
log "Applying infra/bootstrap (budget alert, APIs, registry)"
run terraform -chdir="$BOOTSTRAP_DIR" init -input=false
run terraform -chdir="$BOOTSTRAP_DIR" apply -input=false -auto-approve \
  -var "project_id=$PROJECT_ID" -var "region=$REGION" -var "billing_account_id=$BILLING_ACCOUNT"

REPO="$(capture "$REGION-docker.pkg.dev/$PROJECT_ID/canary-gate" tf_output "$BOOTSTRAP_DIR" image_repository)"

# 2. Images. Cloud Run runs linux/amd64, whatever machine this is.
TAG="$(git -C "$REPO_ROOT" rev-parse --short HEAD 2>/dev/null || echo dev)-$(date +%s)"
TARGET_IMAGE="$REPO/demo-target:$TAG"
CONTROLLER_IMAGE="$REPO/controller:$TAG"
log "Building and pushing images ($TAG)"
run gcloud auth configure-docker "$REGION-docker.pkg.dev" --quiet
run docker build --platform linux/amd64 -f "$REPO_ROOT/target-service/Dockerfile" -t "$TARGET_IMAGE" "$REPO_ROOT"
run docker build --platform linux/amd64 -f "$REPO_ROOT/controller/Dockerfile" -t "$CONTROLLER_IMAGE" "$REPO_ROOT"
run docker push "$TARGET_IMAGE"
run docker push "$CONTROLLER_IMAGE"

LOADGEN_REF=""
if [ "$WITH_EVAL" = 1 ]; then
  LOADGEN_IMAGE="$REPO/loadgen:$TAG"
  run docker build --platform linux/amd64 -f "$REPO_ROOT/loadgen/Dockerfile" -t "$LOADGEN_IMAGE" "$REPO_ROOT"
  run docker push "$LOADGEN_IMAGE"
  # Pin the Job to the pushed bytes, not to a tag that could be moved.
  LOADGEN_REF="$(capture "$REPO/loadgen@sha256:0000000000000000000000000000000000000000000000000000000000000000" \
    docker inspect --format '{{index .RepoDigests 0}}' "$LOADGEN_IMAGE")"
fi

# 3. The rest. The tfvars file holds your account name, so it is git-ignored.
OPERATOR="$(capture "user:you@example.com" operator_member)"
log "Writing infra/main/terraform.tfvars"
if [ "$DRY_RUN" != 1 ]; then
  (
    umask 077
    cat >"$MAIN_DIR/terraform.tfvars" <<TFVARS
project_id       = "$PROJECT_ID"
region           = "$REGION"
target_image     = "$TARGET_IMAGE"
controller_image = "$CONTROLLER_IMAGE"
operator_member  = "$OPERATOR"
TFVARS
  )
fi

# Without --with-eval an existing eval.auto.tfvars is left alone: removing it would make Terraform
# delete the evaluation bucket and the results in it.
if [ "$WITH_EVAL" = 1 ]; then
  log "Writing infra/main/eval.auto.tfvars"
  if [ "$DRY_RUN" != 1 ]; then
    cat >"$MAIN_DIR/eval.auto.tfvars" <<TFVARS
enable_eval_job   = true
demo_target_count = 3
loadgen_image     = "$LOADGEN_REF"
TFVARS
  fi
fi

log "Applying infra/main"
run terraform -chdir="$MAIN_DIR" init -input=false
run terraform -chdir="$MAIN_DIR" apply -input=false -auto-approve

log "Done."
echo "Next:  scripts/smoke.sh --project $PROJECT_ID"
if [ "$WITH_EVAL" = 1 ]; then
  echo "Eval:  scripts/eval.sh start --project $PROJECT_ID    (it takes hours; read scripts/eval.sh first)"
fi
echo "Undo:  scripts/teardown.sh --project $PROJECT_ID"
