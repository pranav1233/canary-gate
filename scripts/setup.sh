#!/usr/bin/env bash
# Creates Canary Gate in one dedicated Google Cloud project.
#
#   scripts/setup.sh --project PROJECT_ID [--region us-central1] [--yes] [--dry-run]
#
# Order matters for cost: the budget alert is created first, then the images, then everything else.
# You run the logins and link billing yourself; this script checks they are done and stops if not.
set -euo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

parse_common_args "$@"
[ "${#EXTRA_ARGS[@]}" -eq 0 ] || die "unknown argument: ${EXTRA_ARGS[0]}"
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

BILLING_ACCOUNT="$(capture "000000-000000-000000" gcloud billing projects describe "$PROJECT_ID" --format='value(billingAccountName)')"
BILLING_ACCOUNT="${BILLING_ACCOUNT#billingAccounts/}"

cat <<MSG

About to create resources in project $PROJECT_ID ($REGION):

  1. A \$5/month budget with alerts at 50%, 90% and 100%.   (alerts only; they do not stop spending)
  2. An Artifact Registry repository, then two container images pushed to it.
  3. Cloud Run services: one demo target (max 3 instances) and the controller (max 2 instances),
     both scaling to zero, both requiring authentication. Firestore, a Cloud Tasks queue and a
     Cloud Scheduler job.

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

log "Applying infra/main"
run terraform -chdir="$MAIN_DIR" init -input=false
run terraform -chdir="$MAIN_DIR" apply -input=false -auto-approve

log "Done."
echo "Next:  scripts/smoke.sh --project $PROJECT_ID"
echo "Undo:  scripts/teardown.sh --project $PROJECT_ID"
