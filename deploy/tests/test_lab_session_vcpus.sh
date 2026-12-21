#!/usr/bin/env bash
# Tests of `deploy/lab session-vcpus` and the session vCPUs `lab ls` shows: the client speaks only `sessionVcpus`.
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

test_session_vcpus_posts_session_vcpus_to_the_job() {
  setup
  lab session-vcpus 7 4
  equal 0 "$?" "status"
  equal 'https://lab.invalid/jobs/7/session-vcpus' "$(cat "$root/calls")" "address"
  equal '{"sessionVcpus":4}' "$(jq -c . "$root/body")" "body"
}

test_refused_changes_preserve_the_error_and_return_failure() {
  setup
  lab session-vcpus 99 4
  equal 22 "$?" "status"
  check "prints the refusal" grep -q 'no such job' "$root/out"
  lab retry 99 7
  equal 22 "$?" "batch status"
  check "also handles the remaining jobs" grep -q '/jobs/7/retry' "$root/calls"
}

test_the_retired_vcpus_and_parallel_commands_are_unknown() {
  setup
  for retired in vcpus parallel; do
    : > "$root/calls"
    lab "$retired" 7 4
    equal 2 "$?" "$retired status"
    equal '' "$(cat "$root/calls")" "$retired requests"
    check "$retired prints the usage" grep -q "lab session-vcpus <id> <n>" "$root/out"
    check "no longer documents lab $retired" bash -c '! grep -q "lab '"$retired"' " "$1"' _ "$deploy/lab"
  done
}

test_ls_shows_the_job_session_vcpus_or_one() {
  setup
  printf '%s\n' '[{"id":2,"status":"RUNNING","counts":{"done":1,"total":4,"failed":0},"sessionVcpus":5,"ref":"main","name":"a"},' \
    '{"id":1,"status":"QUEUED","counts":{"done":0,"total":2,"failed":0},"vcpus":3,"ref":"main","name":"b"}]' > "$root/jobs"
  lab ls
  equal 0 "$?" "status"
  equal $'5 vCPU/session\n1 vCPU/session' "$(cut -f5 "$root/out")" "session vCPUs"
}

run_tests "$@"
