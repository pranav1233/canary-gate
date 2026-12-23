#!/usr/bin/env bash
# Checks the deployed system: authentication is enforced, the services answer, the controller's API
# works.
#
#   scripts/smoke.sh [--project PROJECT_ID] [--full] [--dry-run]
#
# --full also releases a deliberately faulty version through the controller under load and checks
# that it is rolled back. That takes about ten minutes and needs Java 21.
set -euo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

FULL=0
parse_common_args "$@"
for arg in "${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}"; do
  case "$arg" in
    --full) FULL=1 ;;
    *) die "unknown argument: $arg" ;;
  esac
done

need curl "Install curl."
need terraform "Install Terraform."
need gcloud "Install the Google Cloud CLI."

FAILED=0
pass() { printf 'PASS  %s\n' "$1"; }
fail() {
  printf 'FAIL  %s\n' "$1"
  FAILED=1
}

CONTROLLER_URL="$(capture https://controller.example tf_output "$MAIN_DIR" controller_url)"
TARGET_NAME="$(capture demo-target tf_output "$MAIN_DIR" first_target_name)"
TARGET_URL="$(capture https://target.example tf_output "$MAIN_DIR" first_target_url)"
TOKEN="$(capture dry-run-token gcloud auth print-identity-token)"

# status [AUTH] URL: the HTTP status code of a GET.
status() {
  if [ "$1" = auth ]; then
    curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $TOKEN" "$2"
  else
    curl -s -o /dev/null -w '%{http_code}' "$2"
  fi
}

# Not /healthz: Google's front end answers that path on *.run.app itself, with its own 404 page,
# before authentication and before the application (measured, docs/measurements.md).
CONTROLLER_PROBE="$CONTROLLER_URL/api/v1/rollouts"
TARGET_PROBE="$TARGET_URL/api/orders/ord-1"

log "Authentication is enforced"
for url in "$CONTROLLER_PROBE" "$TARGET_PROBE"; do
  if [ "$DRY_RUN" = 1 ]; then
    echo "[dry-run] would check that GET $url without a token is refused (401 or 403)"
    continue
  fi
  code="$(status anon "$url")"
  if [ "$code" = 401 ] || [ "$code" = 403 ]; then
    pass "no token -> $code  ($url)"
  else
    fail "no token -> $code, expected 401 or 403  ($url)"
  fi
done

log "Authenticated requests are served"
for url in "$CONTROLLER_PROBE" "$TARGET_PROBE" "$TARGET_URL/info"; do
  if [ "$DRY_RUN" = 1 ]; then
    echo "[dry-run] would check that GET $url with a token returns 200"
    continue
  fi
  code="$(status auth "$url")"
  if [ "$code" = 200 ]; then pass "token -> 200  ($url)"; else fail "token -> $code, expected 200  ($url)"; fi
done

log "The target reports its revision and fault settings"
if [ "$DRY_RUN" = 1 ]; then
  echo "[dry-run] would GET $TARGET_URL/info and $TARGET_URL/api/orders/ord-1 with a token"
else
  info="$(curl -s -H "Authorization: Bearer $TOKEN" "$TARGET_URL/info")"
  case "$info" in
    *'"errorRate":0.0'*) pass "/info shows no injected faults on the stable revision" ;;
    *) fail "/info did not show errorRate 0.0: $info" ;;
  esac
  revision="$(curl -s -D - -o /dev/null -H "Authorization: Bearer $TOKEN" "$TARGET_URL/api/orders/ord-1" | tr -d '\r' | awk -F': ' 'tolower($1)=="x-revision"{print $2}')"
  if [ -n "$revision" ]; then pass "X-Revision header present ($revision)"; else fail "no X-Revision header"; fi
fi

if [ "$FULL" = 1 ]; then
  log "Full check: release a faulty version and expect a rollback (about ten minutes)"
  need java "Install Java 21 to run the load generator."
  JAR="$REPO_ROOT/loadgen/target/loadgen.jar"
  if [ "$DRY_RUN" != 1 ] && [ ! -f "$JAR" ]; then
    die "$JAR is missing. Build it first: mvn -pl loadgen -am package -DskipTests"
  fi
  OUT="$(mktemp -d)"
  run java -jar "$JAR" eval --controller "$CONTROLLER_URL" --targets "$TARGET_NAME=$TARGET_URL" \
    --image "$(capture image tf_output "$MAIN_DIR" target_image)" --out "$OUT" \
    --impersonate "$(capture sa tf_output "$MAIN_DIR" loadgen_service_account)" \
    --healthy 0 --hard 1 --statistical 0 --subtle 0
  if [ "$DRY_RUN" != 1 ]; then
    if grep -q ',ROLLED_BACK,' "$OUT/results.csv"; then pass "the faulty release was rolled back"; else fail "the faulty release was not rolled back; see $OUT"; fi
  fi
fi

if [ "$DRY_RUN" = 1 ]; then
  log "Dry run: nothing was checked and nothing was changed."
elif [ "$FAILED" = 0 ]; then
  log "All checks passed"
else
  die "some checks failed"
fi
