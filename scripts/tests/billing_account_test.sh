#!/usr/bin/env bash
# Tests billing_account from lib.sh with a stand-in for gcloud. No network, no Google account.
#
# The function exists because of a real failure: the Billing API answered HTTP 429, the account came
# back empty, and Terraform deleted the budget and could not create its replacement. So the cases
# below are mostly about refusing to continue on a bad answer.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib.sh
. "$HERE/../lib.sh"

BILLING_RETRY_SECONDS=0
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
FAILURES=0

# Replies to `gcloud billing projects describe` from a script: one line per call, "FAIL" for a failing call.
# The call count lives in a file because the function under test calls gcloud in a subshell.
gcloud() {
  local n
  n="$(($(cat "$WORK/calls" 2>/dev/null || echo 0) + 1))"
  echo "$n" >"$WORK/calls"
  local reply
  reply="$(sed -n "${n}p" "$WORK/replies")"
  [ -n "$reply" ] || reply="FAIL"
  [ "$reply" = "FAIL" ] && return 1
  [ "$reply" = "EMPTY" ] && return 0
  printf '%s\n' "$reply"
}

# case NAME EXPECTED_OUTPUT EXPECTED_STATUS REPLY...   (EXPECTED_STATUS: ok | stops)
check() {
  local name="$1" want="$2" status="$3"
  shift 3
  rm -f "$WORK/calls"
  printf '%s\n' "$@" >"$WORK/replies"
  local got rc=0
  got="$(billing_account some-project 2>/dev/null)" || rc=$?
  local calls
  calls="$(cat "$WORK/calls" 2>/dev/null || echo 0)"
  if [ "$status" = ok ] && [ "$rc" = 0 ] && [ "$got" = "$want" ]; then
    echo "PASS  $name (after $calls call(s))"
  elif [ "$status" = stops ] && [ "$rc" != 0 ] && [ -z "$got" ]; then
    echo "PASS  $name (stopped after $calls call(s), printed nothing)"
  else
    echo "FAIL  $name: status=$rc output='$got'"
    FAILURES=$((FAILURES + 1))
  fi
}

check "a normal answer, with the prefix gcloud adds" "012345-6789AB-CDEF01" ok "billingAccounts/012345-6789AB-CDEF01"
check "rate limited twice, then answered" "012345-6789AB-CDEF01" ok FAIL FAIL "billingAccounts/012345-6789AB-CDEF01"
check "an empty answer is retried, not used" "012345-6789AB-CDEF01" ok EMPTY "billingAccounts/012345-6789AB-CDEF01"
check "never answered: stops instead of returning blank" "" stops FAIL FAIL FAIL FAIL FAIL FAIL
check "an answer of the wrong shape is refused" "" stops "<html>Quota exceeded</html>" "<html>Quota exceeded</html>" "<html>Quota exceeded</html>" "<html>Quota exceeded</html>" "<html>Quota exceeded</html>" "<html>Quota exceeded</html>"

DRY_RUN=1
got="$(billing_account some-project)"
if [ "$got" = "000000-000000-000000" ]; then
  echo "PASS  dry run prints a placeholder and asks nobody"
else
  echo "FAIL  dry run printed '$got'"
  FAILURES=$((FAILURES + 1))
fi

[ "$FAILURES" = 0 ] || {
  echo "$FAILURES failed"
  exit 1
}
echo "all passed"
