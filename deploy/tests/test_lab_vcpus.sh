#!/usr/bin/env bash
# Tests of `deploy/lab vcpus` and the vCPUs `lab ls` shows: the client speaks only the server's `vcpus`.
# Needs jq. bash deploy/tests/test_lab_vcpus.sh [test name...]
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

test_vcpus_posts_vcpus_to_the_job() {
  setup
  lab vcpus 7 4
  equal 0 "$?" "status"
  equal 'https://lab.invalid/jobs/7/vcpus' "$(cat "$root/calls")" "address"
  equal '{"vcpus":4}' "$(jq -c . "$root/body")" "body"
}

test_refused_changes_preserve_the_error_and_return_failure() {
  setup
  lab vcpus 99 4
  equal 22 "$?" "status"
  check "prints the refusal" grep -q 'no such job' "$root/out"
  lab retry 99 7
  equal 22 "$?" "batch status"
  check "also handles the remaining jobs" grep -q '/jobs/7/retry' "$root/calls"
}

test_the_retired_parallel_command_is_unknown() {
  setup
  lab parallel 7 4
  equal 2 "$?" "status"
  equal '' "$(cat "$root/calls")" "requests"
  check "prints the usage" grep -q "lab vcpus <id> <n>" "$root/out"
  check "no longer documents parallel" bash -c '! grep -q "lab parallel" "$1"' _ "$deploy/lab"
}

test_ls_shows_the_job_vcpus_or_one() {
  setup
  printf '%s\n' '[{"id":2,"status":"RUNNING","counts":{"done":1,"total":4,"failed":0},"vcpus":5,"ref":"main","name":"a"},' \
    '{"id":1,"status":"QUEUED","counts":{"done":0,"total":2,"failed":0},"parallel":3,"ref":"main","name":"b"}]' > "$root/jobs"
  lab ls
  equal 0 "$?" "status"
  equal $'5 vCPU\n1 vCPU' "$(cut -f5 "$root/out")" "vCPUs"
}

run_tests "$@"
