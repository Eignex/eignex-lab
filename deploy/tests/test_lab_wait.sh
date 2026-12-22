#!/usr/bin/env bash
# Tests of `deploy/lab wait`: dropped connections and server errors are retried, refused requests end the wait.
# Needs jq. bash deploy/tests/test_lab_wait.sh [test name...]
# shellcheck disable=SC2016 # literal shell text for the stubs
set -uo pipefail
deploy="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=/dev/null # the shared test harness, checked on its own
. "$deploy/tests/harness.sh"

setup() {
  root="$(mktemp -d)"
  mkdir "$root/bin"
  # The fake curl gives the next "<curl exit> <HTTP status> <body>" line of $root/answers, as -w '\n%{http_code}' would.
  cat > "$root/bin/curl" << 'EOF'
#!/usr/bin/env bash
echo call >> "$ROOT/calls"
n=$(($(wc -l < "$ROOT/calls")))
line=$(sed -n "${n}p" "$ROOT/answers")
# Each call's answer, shown when a test fails.
printf 'call %s: %s\n' "$n" "$line" >> "$ROOT/trace"
read -r exit code body <<< "$line"
(( exit == 0 )) || { echo "curl: transport failure" >&2; exit "$exit"; }
printf '%s\n%s' "$body" "$code"
EOF
  # Retries need no real pause.
  printf '#!/bin/sh\n' > "$root/bin/sleep"
  chmod 755 "$root/bin/curl" "$root/bin/sleep"
}
# wait_for <answer lines>: run `lab wait 7`; its status, output in $root/out and errors in $root/err.
wait_for() {
  printf '%s\n' "$@" > "$root/answers"
  PATH="$root/bin:$PATH" ROOT="$root" LAB_PASSWORD=fixture LAB_URL=https://lab.invalid \
    bash "$deploy/lab" wait 7 > "$root/out" 2> "$root/err"
}
calls() { wc -l < "$root/calls" | tr -d '[:space:]'; }
# ended_refused <status>: the wait must end with status 1 after one request; otherwise show what each call answered.
ended_refused() {
  [[ "$1" == 1 && "$(calls)" == 1 ]] || { echo "  answers:"; cat "$root/trace"; echo "  stderr:"; cat "$root/err"; } >&2
  equal 1 "$1" "status"
  equal 1 "$(calls)" "requests"
}

test_transport_failures_server_errors_and_running_answers_are_retried() {
  setup
  wait_for '7 000' '0 503 {"error":"busy"}' '0 200 {"status":"RUNNING"}' '0 200 {"status":"DONE"}'
  equal 0 "$?" "status"
  equal $'7\tDONE' "$(cat "$root/out")" "end"
  equal 4 "$(calls)" "requests"
}

test_a_prepared_job_waiting_for_a_decision_reports_the_action() {
  setup
  wait_for '0 200 {"status":"RUNNING","preparedAdmissionHold":{"type":"width","minSessionVcpus":5},"error":"run lab session-vcpus 7 5, then lab resume 7"}'
  ended_refused "$?"
  check "gives the action" grep -q "lab session-vcpus 7 5" "$root/err"
}

test_missing_local_password_fails_without_retrying() {
  setup
  # Bound a regression that would otherwise retry forever.
  printf '#!/bin/sh\nexit 99\n' > "$root/bin/sleep"
  PATH="$root/bin:$PATH" LAB_PASSWORD="" LAB_PASSWORD_FILE="$root/missing" LAB_URL=https://lab.invalid \
    bash "$deploy/lab" wait 7 > "$root/out" 2> "$root/err"
  equal 2 "$?" "status"
  check "explains" grep -q 'no lab password' "$root/err"
}

test_an_unknown_job_fails_at_once() {
  setup
  wait_for '0 404 {"error":"no such job 7"}' '0 200 {"status":"DONE"}'
  ended_refused "$?"
  check "names the job" grep -q "no job 7" "$root/err"
}

test_another_refused_request_fails_at_once() {
  setup
  wait_for '0 401 {"error":"password required"}' '0 200 {"status":"DONE"}'
  ended_refused "$?"
  check "gives the answer" grep -q "HTTP 401" "$root/err"
}

run_tests "$@"
