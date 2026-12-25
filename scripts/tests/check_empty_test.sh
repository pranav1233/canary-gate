#!/usr/bin/env bash
# Tests check_empty from lib.sh with stand-in commands. No network, no Google account.
#
# It exists because the first version of this check, run against a real project, reported a leftover
# for every empty list: gcloud writes "Listed 0 items." to stderr, and the check read stderr too.
# A teardown check that always fails is as useless as one that always passes, so both directions are
# tested here, including a command that fails outright (which must not count as "nothing left").
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib.sh
. "$HERE/../lib.sh"

FAILURES=0

# Stand-ins for gcloud list commands.
empty_but_chatty() { echo "Listed 0 items." >&2; }
empty_silent() { :; }
has_things() { printf 'service-a\nservice-b\n'; }
has_things_and_chatty() {
  echo "Listing items under project p." >&2
  echo "service-a"
}
broken() {
  echo "API not enabled" >&2
  return 1
}
broken_after_output() {
  echo "service-a"
  return 1
}

# expect NAME WANT_PASS(1|0) COMMAND...: runs check_empty and compares the verdict and FAILED.
expect() {
  local name="$1" want="$2"
  shift 2
  FAILED=0
  local out
  out="$(
    check_empty "$name" "$@"
    echo "FAILED=$FAILED"
  )"
  local verdict="FAIL"
  case "$out" in PASS*) verdict="PASS" ;; esac
  local got_failed
  got_failed="$(printf '%s\n' "$out" | sed -n 's/^FAILED=//p')"
  if { [ "$want" = 1 ] && [ "$verdict" = PASS ] && [ "$got_failed" = 0 ]; } ||
    { [ "$want" = 0 ] && [ "$verdict" = FAIL ] && [ "$got_failed" = 1 ]; }; then
    echo "ok    $name -> $verdict"
  else
    echo "WRONG $name: wanted $([ "$want" = 1 ] && echo PASS || echo FAIL), got $verdict"
    printf '%s\n' "$out" | sed 's/^/        /'
    FAILURES=$((FAILURES + 1))
  fi
}

expect "empty list that prints a status line on stderr is a PASS" 1 empty_but_chatty
expect "empty list with no output at all is a PASS" 1 empty_silent
expect "a list with resources in it is a FAIL" 0 has_things
expect "resources are still a FAIL when stderr is chatty too" 0 has_things_and_chatty
expect "a command that fails is a FAIL, not 'nothing left'" 0 broken
expect "a command that fails after printing is a FAIL" 0 broken_after_output

DRY_RUN=1
FAILED=0
out="$(check_empty "x" broken)"
if [ "$out" = "[dry-run] would check: x" ] && [ "$FAILED" = 0 ]; then
  echo "ok    dry run only announces the check"
else
  echo "WRONG dry run printed: $out"
  FAILURES=$((FAILURES + 1))
fi

[ "$FAILURES" = 0 ] || {
  echo "$FAILURES wrong"
  exit 1
}
echo "all passed"
