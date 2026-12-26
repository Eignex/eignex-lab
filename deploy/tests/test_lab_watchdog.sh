#!/usr/bin/env bash
# Tests of deploy/lab-watchdog.sh: stale Nomad node purging, hung loop detection, outbox stall, queue starvation,
# idle cloud autoscaler nudge, jstack capture, and restart safety gates (cooldown, rate limit, staging, volume hold).
# bash deploy/tests/test_lab_watchdog.sh [test name...]
# shellcheck disable=SC2016 # literal shell text for stubs
set -uo pipefail
deploy="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
schema="$deploy/../lab-app/src/main/resources/com/eignex/lab/store/schema-21.sql"

# shellcheck source=/dev/null
. "$deploy/tests/harness.sh"

setup() {
  root="$(mktemp -d)"
  root="$(cd "$root" && pwd -P)"
  data="$root/data"
  mkdir -p "$data/nomad" "$data/logs" "$data/maintenance" "$data/releases" "$root/bin" "$root/nomad"
  printf '{"address":"http://nomad.test:4646","capacity":{"scalerRestartFile":"%s/nomad/autoscaler/restart"}}\n' \
    "$data" > "$data/nomad/coordinator.json"
  # Create an empty lab.db with the real schema.
  sqlite3 "$data/lab.db" < "$schema"
  printf '"127.0.0.1:4647"\n' > "$root/nomad/leader"
  printf '[]\n' > "$root/nomad/nodes.json"
  : > "$root/nomad/purges"
  : > "$root/restarts"

  # Stub curl speaking to fixture files in $root/nomad.
  cat > "$root/bin/curl" <<'CURL'
#!/usr/bin/env bash
set -euo pipefail
method="GET"
url=""
while (( $# )); do
  case "$1" in
  -X) method="$2"; shift 2 ;;
  -H | --max-time | --cacert | --cert | --key) shift 2 ;;
  -*) shift ;;
  *) url="$1"; shift ;;
  esac
done
path="${url#http://nomad.test:4646}"
case "$method:$path" in
GET:/v1/status/leader)
  cat "$WATCHDOG_TEST_ROOT/nomad/leader" ;;
GET:/v1/nodes*)
  cat "$WATCHDOG_TEST_ROOT/nomad/nodes.json" ;;
GET:/v1/node/*/allocations)
  id="${path#/v1/node/}"; id="${id%/allocations}"
  if [[ -f "$WATCHDOG_TEST_ROOT/nomad/allocs-$id.json" ]]; then
    cat "$WATCHDOG_TEST_ROOT/nomad/allocs-$id.json"
  else
    echo '[]'
  fi ;;
GET:/v1/node/*)
  id="${path#/v1/node/}"
  if [[ -f "$WATCHDOG_TEST_ROOT/nomad/node-$id.json" ]]; then
    cat "$WATCHDOG_TEST_ROOT/nomad/node-$id.json"
  else
    echo '{}'
  fi ;;
POST:/v1/node/*/purge)
  id="${path#/v1/node/}"; id="${id%/purge}"
  printf '%s\n' "$id" >> "$WATCHDOG_TEST_ROOT/nomad/purges"
  echo '{}' ;;
*)
  echo "unexpected curl $method $path" >&2; exit 1 ;;
esac
CURL
  # Stub jstack writing a diagnostic thread dump.
  cat > "$root/bin/fake-jstack" <<'JSTACK'
#!/usr/bin/env bash
printf 'Full thread dump for pid %s\n"nomad-reconcile" WAITING\n' "$1"
JSTACK
  chmod 755 "$root/bin/curl" "$root/bin/fake-jstack"
}

run_wd() {
  PATH="$root/bin:$PATH" \
  WATCHDOG_TEST_ROOT="$root" \
  LAB_WATCHDOG_PID_CMD="echo ${FAKE_COORD_PID:-4242}" \
  LAB_WATCHDOG_JSTACK="$root/bin/fake-jstack" \
  LAB_WATCHDOG_RESTART_CMD="echo \"\$1\" >> '$root/restarts'" \
    bash "$deploy/lab-watchdog.sh" --data "$data" "$@"
}

write_heartbeats() {
  local gen_ms="$1" started_ms="$2" loops_json="$3" vol_prob="${4:-null}"
  jq -n --argjson gen "$gen_ms" --argjson start "$started_ms" --argjson loops "$loops_json" \
    --argjson vol "$vol_prob" --argjson pid "${FAKE_COORD_PID:-4242}" \
    '{generatedAt:$gen, pid:$pid, startedAt:$start, loops:$loops, volumeProblem:$vol}' \
    > "$data/nomad/coordinator-heartbeats.json"
}

test_purges_shadowed_and_expired_down_nodes_but_keeps_active_alloc_nodes() {
  setup
  cat > "$root/nomad/nodes.json" <<'JSON'
[
  {"ID":"n-live","Name":"gcp-1","NodeClass":"linux-arm-spot","Status":"ready","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:inst-1"}},
  {"ID":"n-shadow","Name":"gcp-1","NodeClass":"linux-arm-spot","Status":"down","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:inst-1"}},
  {"ID":"n-busy","Name":"gcp-2","NodeClass":"linux-arm-spot","Status":"down","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:inst-2"}},
  {"ID":"n-old","Name":"gcp-3","NodeClass":"linux-arm-spot","Status":"disconnected","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:inst-3"}}
]
JSON
  printf '[{"ID":"a1","ClientStatus":"running"}]\n' > "$root/nomad/allocs-n-busy.json"

  local out
  out="$(run_wd --now 1000 --stale-node-sec 600)"
  equal 0 "$?" "first pass succeeds"
  equal '["n-shadow"]' "$(jq -c '.purgedNodes' <<< "$out")" "purges shadowed empty node immediately"
  equal "n-shadow" "$(cat "$root/nomad/purges")" "only shadowed node purged on pass 1"

  # Remove n-shadow from Nomad list after purge; advance past stale-node-sec.
  jq '[.[] | select(.ID != "n-shadow")]' "$root/nomad/nodes.json" > "$root/nomad/nodes.tmp"
  mv "$root/nomad/nodes.tmp" "$root/nomad/nodes.json"
  out="$(run_wd --now 1700 --stale-node-sec 600)"
  equal '["n-old"]' "$(jq -c '.purgedNodes' <<< "$out")" "purges expired disconnected empty node"
  equal $'n-shadow\nn-old' "$(cat "$root/nomad/purges")" "never purges node with active allocation"
}

test_restarts_coordinator_on_hung_loop_captures_jstack_and_enforces_rate_limits() {
  setup
  # Coordinator started at t=100; reconcile loop stuck for 240s at t=1000.
  write_heartbeats 1000000 100000 '{"nomad-reconcile":{"inProgress":true,"inProgressMs":240000,"passes":5,"ok":true}}'
  local out dump
  out="$(run_wd --now 1000 --loop-stall-sec 180 --cooldown-sec 300 --max-restarts-per-hour 2)"
  equal true "$(jq '.restarted' <<< "$out")" "restarts coordinator on hung loop"
  equal 1 "$(jq '.restartsLastHour' <<< "$out")" "records 1 restart"
  equal "4242" "$(cat "$root/restarts")" "restarts only coordinator PID"
  dump="$(jq -r '.lastJstack' <<< "$out")"
  check "captures jstack dump" test -s "$dump"
  check "jstack dump contains thread info" grep -q 'Full thread dump for pid 4242' "$dump"

  # Within cooldown (60s later): must skip restart.
  write_heartbeats 1060000 100000 '{"nomad-reconcile":{"inProgress":true,"inProgressMs":300000,"passes":5,"ok":true}}'
  out="$(run_wd --now 1060 --loop-stall-sec 180 --cooldown-sec 300 --max-restarts-per-hour 2)"
  equal false "$(jq '.restarted' <<< "$out")" "respects cooldown"
  check "explains cooldown skip" grep -q 'cooldown' <<< "$(jq -r '.restartSkipped' <<< "$out")"

  # After cooldown (t=1400): second restart allowed.
  write_heartbeats 1400000 100000 '{"nomad-reconcile":{"inProgress":true,"inProgressMs":250000,"passes":5,"ok":true}}'
  out="$(run_wd --now 1400 --loop-stall-sec 180 --cooldown-sec 300 --max-restarts-per-hour 2)"
  equal true "$(jq '.restarted' <<< "$out")" "second restart allowed after cooldown"
  equal 2 "$(jq '.restartsLastHour' <<< "$out")" "2 restarts in last hour"

  # After another cooldown (t=1800): hits max-restarts-per-hour = 2.
  write_heartbeats 1800000 100000 '{"nomad-reconcile":{"inProgress":true,"inProgressMs":250000,"passes":5,"ok":true}}'
  out="$(run_wd --now 1800 --loop-stall-sec 180 --cooldown-sec 300 --max-restarts-per-hour 2)"
  equal false "$(jq '.restarted' <<< "$out")" "respects hourly rate limit"
  check "explains rate limit skip" grep -q 'rate limit' <<< "$(jq -r '.restartSkipped' <<< "$out")"
  equal 2 "$(wc -l < "$root/restarts" | tr -d ' ')" "only 2 restarts performed total"
}

test_restarts_on_outbox_stall_and_respects_volume_hold_and_staging() {
  setup
  sqlite3 "$data/lab.db" "INSERT INTO execution_outbox (id, job_id, session_id, operation, payload, acknowledged) VALUES ('intent-1', 1, 'sess-1', 'submit', '{}', 0);"

  # Pass 1 at t=1000 starts the outbox timer.
  write_heartbeats 1000000 100000 '{"nomad-reconcile":{"inProgress":false,"passes":10,"ok":true}}'
  local out
  out="$(run_wd --now 1000 --outbox-stall-sec 120)"
  equal false "$(jq '.restarted' <<< "$out")" "does not restart immediately on new outbox row"

  # Pass 2 at t=1200 with volumeProblem set suppresses SUBMIT outbox stall.
  write_heartbeats 1200000 100000 '{"nomad-reconcile":{"inProgress":false,"passes":10,"ok":true}}' '"disk low"'
  out="$(run_wd --now 1200 --outbox-stall-sec 120)"
  equal false "$(jq '.restarted' <<< "$out")" "suppresses SUBMIT outbox stall during volume hold"
  equal 0 "$(jq '.stalls | length' <<< "$out")" "no stall recorded during volume hold"

  # Clear volumeProblem, but create a .staging marker -> stall recorded, restart skipped.
  write_heartbeats 1250000 100000 '{"nomad-reconcile":{"inProgress":false,"passes":10,"ok":true}}'
  mkdir -p "$data/releases/rel-new"
  printf '999\n' > "$data/releases/rel-new/.staging"
  out="$(run_wd --now 1250 --outbox-stall-sec 120)"
  equal false "$(jq '.restarted' <<< "$out")" "skips restart during release staging"
  equal "release staging in progress" "$(jq -r '.restartSkipped' <<< "$out")" "names staging skip"

  # Remove staging marker -> restarts coordinator.
  rm -rf "$data/releases/rel-new"
  out="$(run_wd --now 1260 --outbox-stall-sec 120)"
  equal true "$(jq '.restarted' <<< "$out")" "restarts on sustained outbox stall"
  check "reports outbox stall" grep -q 'outbox-stalled' <<< "$(jq -r '.lastRestartReason' <<< "$out")"
}

test_detects_queue_starvation_only_when_idle_and_no_active_attempts() {
  setup
  cat > "$root/nomad/nodes.json" <<'JSON'
[{"ID":"n-mac","Name":"mac-1","NodeClass":"mac-arm64","Status":"ready","SchedulingEligibility":"eligible","Meta":{}}]
JSON
  sqlite3 "$data/lab.db" "INSERT INTO jobs (id, name, ref, status, created_at, backend, host) VALUES (1, 'j1', 'main', 'QUEUED', 100, 'nomad', 'lab');"
  write_heartbeats 1000000 100000 '{"nomad-admission":{"inProgress":false,"passes":10,"ok":true}}'

  # Pass 1 starts starvation timer.
  local out
  out="$(run_wd --now 1000 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "pass 1 only starts starvation timer"

  # Active attempt running -> resets starvation timer, must NEVER restart during long solves.
  sqlite3 "$data/lab.db" "INSERT INTO iteration_attempts (job_id, iteration_id, generation, session_id, allocation_id, token_hash, lease_until, state, indices, started_at) VALUES (1, 'iter-1', 1, 's1', 'a1', 'h1', 9999999, 'executing', '[0]', 100);"
  write_heartbeats 1400000 100000 '{"nomad-admission":{"inProgress":false,"passes":12,"ok":true}}'
  out="$(run_wd --now 1400 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "does not false-trigger while an attempt is executing"
  equal 0 "$(jq '.stalls | length' <<< "$out")" "no stall while attempt executes"

  # Mark attempt finished and leave queue starved for >300s with zero progress.
  sqlite3 "$data/lab.db" "UPDATE iteration_attempts SET state = 'completed', finished_at = 1450000;"
  write_heartbeats 1500000 100000 '{"nomad-admission":{"inProgress":false,"passes":12,"ok":true}}'
  out="$(run_wd --now 1500 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "restarts starvation timer after progress"

  write_heartbeats 1850000 100000 '{"nomad-admission":{"inProgress":false,"passes":12,"ok":true}}'
  out="$(run_wd --now 1850 --starvation-sec 300)"
  equal true "$(jq '.restarted' <<< "$out")" "restarts after 350s of queue starvation"
  check "reports queue starvation" grep -q 'queue-starved' <<< "$(jq -r '.lastRestartReason' <<< "$out")"
}

test_nudges_autoscaler_when_cloud_nodes_idle_without_jobs_or_leases() {
  setup
  cat > "$root/nomad/nodes.json" <<'JSON'
[{"ID":"n-cloud","Name":"gcp-1","NodeClass":"linux-arm-spot","Status":"ready","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:1"}}]
JSON
  printf '{"pools":[{"id":"arm","desired":1}]}\n' > "$data/nomad/capacity-report.json"

  # Active lease prevents nudging.
  sqlite3 "$data/lab.db" "INSERT INTO capacity_leases (id, pool, nodes, expires_at) VALUES ('lease-1', 'arm', 1, 9000000000);"
  local out
  out="$(run_wd --now 1000 --idle-nudge-sec 300)"
  equal false "$(jq '.scalerNudged' <<< "$out")" "does not nudge while manual lease active"

  # Expire lease: pass 1 starts idle timer, pass 2 nudges scalerRestartFile.
  sqlite3 "$data/lab.db" "DELETE FROM capacity_leases;"
  out="$(run_wd --now 1100 --idle-nudge-sec 300)"
  equal false "$(jq '.scalerNudged' <<< "$out")" "starts idle cloud timer first"
  check "restart file not created yet" test ! -e "$data/nomad/autoscaler/restart"

  out="$(run_wd --now 1500 --idle-nudge-sec 300)"
  equal true "$(jq '.scalerNudged' <<< "$out")" "nudges autoscaler after idle threshold"
  check "touched scalerRestartFile" test -f "$data/nomad/autoscaler/restart"
}

test_skips_cleanly_when_no_coordinator_configured() {
  setup
  rm -f "$data/nomad/coordinator.json"
  local out
  out="$(FAKE_COORD_PID="" LAB_WATCHDOG_PID_CMD="true" PATH="$root/bin:$PATH" bash "$deploy/lab-watchdog.sh" --data "$data" --now 1000)"
  equal 0 "$?" "exits cleanly"
  equal "no nomad coordinator configured" "$(jq -r '.skipped' <<< "$out")" "reports skipped"
}

run_tests "$@"
