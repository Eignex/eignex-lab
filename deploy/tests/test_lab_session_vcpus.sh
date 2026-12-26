#!/usr/bin/env bash
# Tests that retired session-width commands (`session-vcpus`, `vcpus`, `parallel`) are unknown and `lab ls` omits vCPU/session.
# Needs jq. bash deploy/tests/test_lab_session_vcpus.sh [test name...]
# shellcheck disable=SC2016 # literal shell text for the stubs
set -uo pipefail
deploy="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=/dev/null # the shared test harness, checked on its own
. "$deploy/tests/harness.sh"

setup() {
  root="$(mktemp -d)"
  mkdir "$root/bin"
  # The fake curl logs each request's address in $ROOT/calls and a posted body in $ROOT/body, and answers a jobs
  # listing from $ROOT/jobs.
  cat > "$root/bin/curl" << 'EOF'
#!/usr/bin/env bash
for arg in "$@"; do [[ "$arg" == @- ]] && cat > "$ROOT/body"; done
url="${*: -1}"
echo "$url" >> "$ROOT/calls"
case "$url" in
*/jobs\?*) cat "$ROOT/jobs" ;;
*/jobs/99/*)
  echo '{"error":"no such job"}'
  if [[ " $* " == *' --fail-with-body '* ]]; then exit 22; fi ;;
*) echo '{"ok":true}' ;;
esac
EOF
  chmod 755 "$root/bin/curl"
  : > "$root/calls"
}
lab() {
  PATH="$root/bin:$PATH" ROOT="$root" LAB_PASSWORD=fixture LAB_URL=https://lab.invalid \
    bash "$deploy/lab" "$@" > "$root/out" 2> "$root/err"
}

test_refused_changes_preserve_the_error_and_return_failure() {
  setup
  lab priority 99 4
  equal 22 "$?" "status"
  check "prints the refusal" grep -q 'no such job' "$root/out"
  lab retry 99 7
  equal 22 "$?" "batch status"
  check "also handles the remaining jobs" grep -q '/jobs/7/retry' "$root/calls"
}

test_the_retired_session_width_commands_are_unknown() {
  setup
  for retired in session-vcpus vcpus parallel; do
    : > "$root/calls"
    lab "$retired" 7 4
    equal 2 "$?" "$retired status"
    equal '' "$(cat "$root/calls")" "$retired requests"
    check "no longer documents lab $retired" bash -c '! grep -q "lab '"$retired"' " "$1"' _ "$deploy/lab"
  done
}

test_ls_omits_session_vcpus_column() {
  setup
  printf '%s\n' '[{"id":2,"status":"RUNNING","counts":{"done":1,"total":4,"failed":0},"priority":10,"ref":"main","name":"a"},' \
    '{"id":1,"status":"QUEUED","counts":{"done":0,"total":2,"failed":0},"ref":"main","name":"b"}]' > "$root/jobs"
  lab ls
  equal 0 "$?" "status"
  equal $'p10\np0' "$(cut -f5 "$root/out")" "priority column"
}

run_tests "$@"
