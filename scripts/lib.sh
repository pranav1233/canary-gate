#!/usr/bin/env bash
# Shared helpers for setup.sh, smoke.sh and teardown.sh. Source it; do not run it.
# shellcheck disable=SC2034  # the paths and settings below are used by the scripts that source this

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BOOTSTRAP_DIR="$REPO_ROOT/infra/bootstrap"
MAIN_DIR="$REPO_ROOT/infra/main"

PROJECT_ID="${PROJECT_ID:-}"
REGION="${REGION:-us-central1}"
ASSUME_YES=0
DRY_RUN="${DRY_RUN:-0}"

log() { printf '==> %s\n' "$*"; }
warn() { printf 'WARNING: %s\n' "$*" >&2; }
die() {
  printf 'ERROR: %s\n' "$*" >&2
  exit 1
}

# run COMMAND...: executes it, or only prints it under --dry-run.
run() {
  if [ "$DRY_RUN" = 1 ]; then
    printf '[dry-run] %s\n' "$*"
  else
    "$@"
  fi
}

# capture FALLBACK COMMAND...: prints the command's output; under --dry-run prints FALLBACK instead.
capture() {
  local fallback="$1"
  shift
  if [ "$DRY_RUN" = 1 ]; then
    printf '%s' "$fallback"
  else
    "$@"
  fi
}

have() { command -v "$1" >/dev/null 2>&1; }

need() {
  if [ "$DRY_RUN" = 1 ]; then
    return
  fi
  have "$1" || die "$1 is not installed. $2"
}

# confirm QUESTION: asks for the word "yes" unless --yes was given.
confirm() {
  if [ "$ASSUME_YES" = 1 ] || [ "$DRY_RUN" = 1 ]; then
    return 0
  fi
  local answer
  printf '%s Type "yes" to continue: ' "$1"
  read -r answer
  [ "$answer" = "yes" ] || die "stopped; nothing further was changed."
}

# parse_common_args "$@": --project, --region, --yes, --dry-run. Anything else goes to EXTRA_ARGS.
EXTRA_ARGS=()
parse_common_args() {
  while [ $# -gt 0 ]; do
    case "$1" in
      --project)
        PROJECT_ID="${2:?--project needs a value}"
        shift 2
        ;;
      --region)
        REGION="${2:?--region needs a value}"
        shift 2
        ;;
      --yes)
        ASSUME_YES=1
        shift
        ;;
      --dry-run)
        DRY_RUN=1
        shift
        ;;
      *)
        EXTRA_ARGS+=("$1")
        shift
        ;;
    esac
  done
}

# resolve_project: PROJECT_ID from --project, the environment, or the active gcloud configuration.
resolve_project() {
  if [ -z "$PROJECT_ID" ] && [ "$DRY_RUN" != 1 ]; then
    PROJECT_ID="$(gcloud config get-value project 2>/dev/null || true)"
  fi
  if [ -z "$PROJECT_ID" ] && [ "$DRY_RUN" = 1 ]; then
    PROJECT_ID="example-project"
  fi
  [ -n "$PROJECT_ID" ] || die "no project. Pass --project PROJECT_ID (a dedicated project, with billing linked)."
}

# tf_output DIR NAME: a Terraform output as a raw string.
tf_output() {
  terraform -chdir="$1" output -raw "$2"
}

# check_empty LABEL COMMAND...: PASS if the command succeeds and prints nothing on stdout. Anything on
# stdout is a leftover. A command that fails is a FAIL too ("could not be checked"), never a PASS.
# stderr is ignored when the command succeeds: gcloud writes "Listed 0 items." and "Listing items
# under project ..." there, which are not leftovers. Sets FAILED=1 on any FAIL.
FAILED="${FAILED:-0}"
check_empty() {
  local label="$1"
  shift
  if [ "$DRY_RUN" = 1 ]; then
    printf '[dry-run] would check: %s\n' "$label"
    return
  fi
  local left errfile rc=0
  errfile="$(mktemp)"
  left="$("$@" 2>"$errfile")" || rc=$?
  if [ "$rc" -ne 0 ]; then
    printf 'FAIL  %s could not be checked (exit %s): %s\n' "$label" "$rc" "$(head -c 400 "$errfile")"
    FAILED=1
  elif [ -n "$left" ]; then
    printf 'FAIL  %s still has:\n%s\n' "$label" "$left"
    FAILED=1
  else
    printf 'PASS  %s\n' "$label"
  fi
  rm -f "$errfile"
}

# billing_account PROJECT: the billing account ID linked to the project (like 012345-6789AB-CDEF01).
# The Cloud Billing API rate-limits, and a blank answer handed to Terraform would replace the budget
# with a blank account: the old budget is deleted and the new one cannot be created. So ask again a
# few times, check the shape of the answer, and stop before anything is changed if it is wrong.
billing_account() {
  if [ "$DRY_RUN" = 1 ]; then
    printf '000000-000000-000000'
    return
  fi
  local name="" attempt
  for attempt in 1 2 3 4 5 6; do
    name="$(gcloud billing projects describe "$1" --format='value(billingAccountName)' 2>/dev/null || true)"
    name="${name#billingAccounts/}"
    if [[ "$name" =~ ^[0-9A-Fa-f]{6}-[0-9A-Fa-f]{6}-[0-9A-Fa-f]{6}$ ]]; then
      printf '%s' "$name"
      return
    fi
    sleep $((attempt * ${BILLING_RETRY_SECONDS:-10}))
  done
  die "could not read the billing account of project $1 (rate limited, or no access). Nothing was changed; try again in a minute."
}

# The account the operator is logged in as, in IAM member form.
operator_member() {
  local account
  account="$(gcloud config get-value account 2>/dev/null || true)"
  [ -n "$account" ] || die "gcloud has no active account. Run: gcloud auth login"
  case "$account" in
    *.gserviceaccount.com) printf 'serviceAccount:%s' "$account" ;;
    *) printf 'user:%s' "$account" ;;
  esac
}
