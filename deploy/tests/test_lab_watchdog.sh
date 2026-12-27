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
  : > "$root/nomad/reenabled"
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
  -H | -d | --max-time | --cacert | --cert | --key) shift 2 ;;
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
  if [[ -f "$WATCHDOG_TEST_ROOT/nomad/fail-allocs-$id" ]]; then
    exit 22
  elif [[ -f "$WATCHDOG_TEST_ROOT/nomad/allocs-$id.json" ]]; then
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
POST:/v1/node/*/eligibility)
  id="${path#/v1/node/}"; id="${id%/eligibility}"
  printf '%s\n' "$id" >> "$WATCHDOG_TEST_ROOT/nomad/reenabled"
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

test_purges_disconnected_node_with_only_stopped_allocations() {
  setup
  cat > "$root/nomad/nodes.json" <<'JSON'
[
  {"ID":"n-stopped","Name":"hetzner-1","NodeClass":"hetzner-linux-amd64-ccx33","Status":"disconnected","SchedulingEligibility":"ineligible","Meta":{"lab_capacity_id":"hetzner/1"}},
  {"ID":"n-running","Name":"hetzner-2","NodeClass":"hetzner-linux-amd64-ccx33","Status":"disconnected","SchedulingEligibility":"ineligible","Meta":{"lab_capacity_id":"hetzner/2"}}
]
JSON
  printf '[{"ID":"a-stop","ClientStatus":"running","DesiredStatus":"stop"}]\n' > "$root/nomad/allocs-n-stopped.json"
  printf '[{"ID":"a-run","ClientStatus":"running","DesiredStatus":"run"}]\n' > "$root/nomad/allocs-n-running.json"

  local out
  out="$(run_wd --now 1000 --stale-node-sec 600)"
  equal '[]' "$(jq -c '.purgedNodes' <<< "$out")" "waits for stale-node-sec before purging unshadowed node"

  out="$(run_wd --now 1700 --stale-node-sec 600)"
  equal '["n-stopped"]' "$(jq -c '.purgedNodes' <<< "$out")" "purges expired disconnected node whose remaining allocation has DesiredStatus=stop"
  equal "n-stopped" "$(cat "$root/nomad/purges")" "keeps disconnected node that still has DesiredStatus=run allocation"
}

test_recovers_zombie_ineligible_cloud_node_after_shutdown_drain_reconnect() {
  setup
  cat > "$root/nomad/nodes.json" <<'JSON'
[
  {"ID":"n-zombie","Name":"gcp-ss2j","NodeClass":"gcp-linux-arm64-sve2-spot","Status":"ready","SchedulingEligibility":"ineligible","Meta":{"lab_capacity_id":"gcp/ss2j"}},
  {"ID":"n-mac","Name":"mac-1","NodeClass":"lab-native","Status":"ready","SchedulingEligibility":"ineligible","Meta":{}},
  {"ID":"n-cordon","Name":"hetzner-aging","NodeClass":"hetzner-linux-amd64-ccx33","Status":"ready","SchedulingEligibility":"ineligible","Meta":{"lab_capacity_id":"hetzner/9"}},
  {"ID":"n-draining","Name":"gcp-drain","NodeClass":"gcp-linux-arm64-sve2-spot","Status":"ready","SchedulingEligibility":"ineligible","Meta":{"lab_capacity_id":"gcp/drain"}},
  {"ID":"n-busy","Name":"gcp-busy","NodeClass":"gcp-linux-arm64-sve2-spot","Status":"ready","SchedulingEligibility":"ineligible","Meta":{"lab_capacity_id":"gcp/busy"}},
  {"ID":"n-pre","Name":"gcp-pre","NodeClass":"gcp-linux-arm64-sve2-spot","Status":"ready","SchedulingEligibility":"ineligible","Meta":{"lab_capacity_id":"gcp/pre"}}
]
JSON
  # n-zombie: client drain_on_shutdown completed at 07:36:33+01:00 (=1798353393), client reconnected 10s later (=1798353403).
  cat > "$root/nomad/node-n-zombie.json" <<'JSON'
{"ID":"n-zombie","Status":"ready","SchedulingEligibility":"ineligible","Drain":false,"DrainStrategy":null,"StatusUpdatedAt":1798353403,"LastDrain":{"Status":"complete","AccessorID":"client:n-zombie","UpdatedAt":"2026-12-27T07:36:33+01:00","Meta":{"message":"shutting down"}}}
JSON
  # n-mac: native node, never auto-recovered even with matching LastDrain.
  cat > "$root/nomad/node-n-mac.json" <<'JSON'
{"ID":"n-mac","Status":"ready","SchedulingEligibility":"ineligible","Drain":false,"DrainStrategy":null,"StatusUpdatedAt":1798353403,"LastDrain":{"Status":"complete","AccessorID":"client:n-mac","UpdatedAt":"2026-12-27T07:36:33+01:00","Meta":{"message":"shutting down"}}}
JSON
  # n-cordon: cordoned intentionally without a client shutdown drain (e.g., Hetzner aging cordon or operator).
  cat > "$root/nomad/node-n-cordon.json" <<'JSON'
{"ID":"n-cordon","Status":"ready","SchedulingEligibility":"ineligible","Drain":false,"DrainStrategy":null,"StatusUpdatedAt":1798353403,"LastDrain":null}
JSON
  # n-draining: active DrainStrategy in progress.
  cat > "$root/nomad/node-n-draining.json" <<'JSON'
{"ID":"n-draining","Status":"ready","SchedulingEligibility":"ineligible","Drain":true,"DrainStrategy":{"Deadline":60000000000},"StatusUpdatedAt":1798353403,"LastDrain":{"Status":"complete","AccessorID":"client:n-draining","UpdatedAt":"2026-12-27T07:36:33+01:00","Meta":{"message":"shutting down"}}}
JSON
  # n-busy: still has a running allocation.
  cat > "$root/nomad/node-n-busy.json" <<'JSON'
{"ID":"n-busy","Status":"ready","SchedulingEligibility":"ineligible","Drain":false,"DrainStrategy":null,"StatusUpdatedAt":1798353403,"LastDrain":{"Status":"complete","AccessorID":"client:n-busy","UpdatedAt":"2026-12-27T07:36:33+01:00","Meta":{"message":"shutting down"}}}
JSON
  printf '[{"ID":"a-busy","ClientStatus":"running","DesiredStatus":"stop"}]\n' > "$root/nomad/allocs-n-busy.json"
  # n-pre: StatusUpdatedAt is NOT after LastDrain.UpdatedAt (client has not reconnected after drain).
  cat > "$root/nomad/node-n-pre.json" <<'JSON'
{"ID":"n-pre","Status":"ready","SchedulingEligibility":"ineligible","Drain":false,"DrainStrategy":null,"StatusUpdatedAt":1798353300,"LastDrain":{"Status":"complete","AccessorID":"client:n-pre","UpdatedAt":"2026-12-27T07:36:33+01:00","Meta":{"message":"shutting down"}}}
JSON

  local out
  out="$(run_wd --now 2000 --ineligible-node-sec 120)"
  equal '[]' "$(jq -c '.recoveredNodes' <<< "$out")" "pass 1 starts grace timer before re-enabling"
  equal "" "$(cat "$root/nomad/reenabled")" "no node re-enabled before grace elapses"

  out="$(run_wd --now 2150 --ineligible-node-sec 120)"
  equal '["n-zombie"]' "$(jq -c '.recoveredNodes' <<< "$out")" "recovers only the zombie ready+ineligible cloud node"
  equal "n-zombie" "$(cat "$root/nomad/reenabled")" "never touches native, cordoned, draining, busy, or non-reconnected nodes"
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

  # Clear volumeProblem, but create an active .staging marker (with our own live PID) -> stall recorded, restart skipped.
  write_heartbeats 1250000 100000 '{"nomad-reconcile":{"inProgress":false,"passes":10,"ok":true}}'
  mkdir -p "$data/releases/rel-new"
  printf '%s\n' "$$" > "$data/releases/rel-new/.staging"
  out="$(run_wd --now 1250 --outbox-stall-sec 120)"
  equal false "$(jq '.restarted' <<< "$out")" "skips restart during active release staging"
  equal "release staging in progress" "$(jq -r '.restartSkipped' <<< "$out")" "names staging skip"

  # Abandoned .staging (dead PID) and stale .staging-* dir (>30 min old) must NOT suppress recovery.
  printf '999999\n' > "$data/releases/rel-new/.staging"
  mkdir -p "$data/releases/.staging-abandoned"
  TZ=UTC touch -t 197001010000 "$data/releases/.staging-abandoned"
  out="$(run_wd --now 5000 --outbox-stall-sec 120)"
  equal true "$(jq '.restarted' <<< "$out")" "ignores abandoned staging dirs and restarts on outbox stall"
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

test_skips_starvation_when_idle_nodes_do_not_match_job_node_tags() {
  setup
  cat > "$data/nomad/queue.json" <<'JSON'
{
  "targets": [
    {"tags": ["arch:arm64", "simd:neon"], "template": {"platform": "mac", "nodeClass": "mac-arm64"}},
    {"tags": ["arch:x86_64", "simd:avx512"], "market": "on_demand", "template": {"platform": "linux", "nodeClass": "linux-amd64-ondemand"}},
    {"tags": ["arch:x86_64", "simd:avx512"], "market": "spot", "template": {"platform": "linux", "nodeClass": "linux-amd64-spot"}}
  ]
}
JSON
  # Only the ARM Mac and an on-demand x86_64 node are idle; the queued job requires arch:x86_64 and defaults to Spot.
  cat > "$root/nomad/nodes.json" <<'JSON'
[
  {"ID":"n-mac","Name":"mac-1","NodeClass":"mac-arm64","Status":"ready","SchedulingEligibility":"eligible","Meta":{}},
  {"ID":"n-od","Name":"gcp-od","NodeClass":"linux-amd64-ondemand","Status":"ready","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:od"}}
]
JSON
  sqlite3 "$data/lab.db" "INSERT INTO jobs (id, name, ref, status, created_at, backend, host, experiment)
    VALUES (1, 'x86-job', 'main', 'QUEUED', 100, 'nomad', 'auto', '{\"name\":\"x86-job\",\"host\":\"auto\",\"nodeTags\":{\"require\":[\"arch:x86_64\"]}}');"
  write_heartbeats 1000000 100000 '{"nomad-admission":{"inProgress":false,"passes":10,"ok":true}}'

  local out
  out="$(run_wd --now 1000 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "pass 1 does not restart"
  write_heartbeats 1500000 100000 '{"nomad-admission":{"inProgress":false,"passes":12,"ok":true}}'
  out="$(run_wd --now 1500 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "never restarts when only incompatible ARM Mac or on-demand cloud node is idle"
  equal 0 "$(jq '.stalls | length' <<< "$out")" "no false starvation stall for wrong arch or wrong market"

  # Now a compatible x86_64 cloud node becomes idle -> starvation starts and triggers after threshold.
  cat > "$root/nomad/nodes.json" <<'JSON'
[
  {"ID":"n-mac","Name":"mac-1","NodeClass":"mac-arm64","Status":"ready","SchedulingEligibility":"eligible","Meta":{}},
  {"ID":"n-x86","Name":"gcp-1","NodeClass":"linux-amd64-spot","Status":"ready","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:1"}}
]
JSON
  write_heartbeats 1600000 100000 '{"nomad-admission":{"inProgress":false,"passes":12,"ok":true}}'
  out="$(run_wd --now 1600 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "starts starvation timer once compatible node is idle"
  write_heartbeats 1950000 100000 '{"nomad-admission":{"inProgress":false,"passes":12,"ok":true}}'
  out="$(run_wd --now 1950 --starvation-sec 300)"
  equal true "$(jq '.restarted' <<< "$out")" "restarts once compatible node sits idle past threshold"
}

test_nudges_autoscaler_when_cloud_nodes_idle_without_jobs_or_leases() {
  setup
  cat > "$root/nomad/nodes.json" <<'JSON'
[{"ID":"n-cloud","Name":"gcp-1","NodeClass":"linux-arm-spot","Status":"ready","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:1"}}]
JSON
  # Real serialized CapacitySnapshot shape: desired counts live in decision.desired.
  printf '{"generatedAt":1000000,"ageMs":0,"decision":{"desired":{"arm":1},"scaleUp":[],"scaleDown":[],"errors":{}},"nodes":[],"pools":[{"id":"arm","nodeClass":"linux-arm-spot"}]}\n' \
    > "$data/nomad/capacity-report.json"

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

test_resolves_custom_coordinator_config_from_native_settings() {
  setup
  mv "$data/nomad/coordinator.json" "$root/custom-coordinator.json"
  printf '{"coordinatorConfig":"%s/custom-coordinator.json"}\n' "$root" > "$root/native.json"
  cat > "$root/nomad/nodes.json" <<'JSON'
[
  {"ID":"n-live","Name":"gcp-1","NodeClass":"linux-arm-spot","Status":"ready","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:1"}},
  {"ID":"n-shadow","Name":"gcp-1","NodeClass":"linux-arm-spot","Status":"down","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:1"}}
]
JSON
  local out
  out="$(LAB_NOMAD_NATIVE_CONFIG="$root/native.json" run_wd --now 1000)"
  equal '["n-shadow"]' "$(jq -c '.purgedNodes' <<< "$out")" "uses custom coordinatorConfig from LAB_NOMAD_NATIVE_CONFIG"
}

test_overlapping_progressing_outbox_intents_do_not_trigger_stall() {
  setup
  write_heartbeats 1000000 100000 '{"nomad-reconcile":{"inProgress":false,"passes":10,"ok":true}}'
  sqlite3 "$data/lab.db" "INSERT INTO execution_outbox (id, job_id, session_id, operation, payload, acknowledged) VALUES ('a', 1, 's1', 'submit', '{}', 0), ('b', 1, 's2', 'submit', '{}', 0);"
  local out
  out="$(run_wd --now 1000 --outbox-stall-sec 120)"
  equal false "$(jq '.restarted' <<< "$out")" "t=1000 {a,b}"

  # t=1060: 'a' completed, 'c' arrived -> {b,c}; max age is 60s (<120s).
  sqlite3 "$data/lab.db" "DELETE FROM execution_outbox WHERE id='a'; INSERT INTO execution_outbox (id, job_id, session_id, operation, payload, acknowledged) VALUES ('c', 1, 's3', 'submit', '{}', 0);"
  write_heartbeats 1060000 100000 '{"nomad-reconcile":{"inProgress":false,"passes":11,"ok":true}}'
  out="$(run_wd --now 1060 --outbox-stall-sec 120)"
  equal false "$(jq '.restarted' <<< "$out")" "t=1060 {b,c}"

  # t=1130: 'b' completed, 'd' arrived -> {c,d}; oldest surviving intent is 'c' (70s < 120s).
  sqlite3 "$data/lab.db" "DELETE FROM execution_outbox WHERE id='b'; INSERT INTO execution_outbox (id, job_id, session_id, operation, payload, acknowledged) VALUES ('d', 1, 's4', 'submit', '{}', 0);"
  write_heartbeats 1130000 100000 '{"nomad-reconcile":{"inProgress":false,"passes":12,"ok":true}}'
  out="$(run_wd --now 1130 --outbox-stall-sec 120)"
  equal false "$(jq '.restarted' <<< "$out")" "t=1130 {c,d} does not falsely stall across overlapping batches"
  equal 0 "$(jq '.stalls | length' <<< "$out")" "no stall recorded when each intent is younger than threshold"

  # t=1200: 'c' has now remained unacknowledged for 140s (>= 120s) -> triggers stall!
  write_heartbeats 1200000 100000 '{"nomad-reconcile":{"inProgress":false,"passes":13,"ok":true}}'
  out="$(run_wd --now 1200 --outbox-stall-sec 120)"
  equal true "$(jq '.restarted' <<< "$out")" "restarts once a single surviving intent exceeds threshold"
}

test_honors_native_holds_and_treats_failed_allocation_queries_as_unknown() {
  setup
  cat > "$root/nomad/nodes.json" <<'JSON'
[
  {"ID":"n-mac","Name":"mac-1","NodeClass":"mac-arm64","Status":"ready","SchedulingEligibility":"eligible","Meta":{}},
  {"ID":"n-cloud","Name":"gcp-1","NodeClass":"linux-arm-spot","Status":"ready","SchedulingEligibility":"eligible","Meta":{"lab_capacity_id":"gcp:1"}}
]
JSON
  # Local analysis job occupies the Mac (local=1, RUNNING), holding native admission.
  sqlite3 "$data/lab.db" "INSERT INTO jobs (id, name, ref, status, created_at, backend, host, local) VALUES (1, 'analysis', 'main', 'RUNNING', 100, 'local', 'lab', 1);"
  sqlite3 "$data/lab.db" "INSERT INTO jobs (id, name, ref, status, created_at, backend, host) VALUES (2, 'native-job', 'main', 'QUEUED', 100, 'nomad', 'lab');"
  write_heartbeats 1000000 100000 '{"nomad-admission":{"inProgress":false,"passes":10,"ok":true}}'

  local out
  out="$(run_wd --now 1000 --starvation-sec 300)"
  write_heartbeats 1400000 100000 '{"nomad-admission":{"inProgress":false,"passes":12,"ok":true}}'
  out="$(run_wd --now 1400 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "does not restart while local analysis holds native admission"
  equal 0 "$(jq '.stalls | length' <<< "$out")" "no starvation stall during localBusy"

  # Finish local analysis, but create nomad/update-pending -> still held!
  sqlite3 "$data/lab.db" "UPDATE jobs SET status='DONE', finished_at=1410, local=0 WHERE id=1;"
  : > "$data/nomad/update-pending"
  write_heartbeats 1500000 100000 '{"nomad-admission":{"inProgress":false,"passes":13,"ok":true}}'
  out="$(run_wd --now 1500 --starvation-sec 300)"
  write_heartbeats 1900000 100000 '{"nomad-admission":{"inProgress":false,"passes":14,"ok":true}}'
  out="$(run_wd --now 1900 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "does not restart while nomad/update-pending holds native admission"

  # Remove update-pending, but fail allocation queries for both nodes -> treated as unknown, NOT idle!
  rm -f "$data/nomad/update-pending"
  : > "$root/nomad/fail-allocs-n-mac"
  : > "$root/nomad/fail-allocs-n-cloud"
  printf '{"generatedAt":1900000,"ageMs":0,"decision":{"desired":{"arm":1},"scaleUp":[],"scaleDown":[],"errors":{}},"nodes":[],"pools":[{"id":"arm","nodeClass":"linux-arm-spot"}]}\n' \
    > "$data/nomad/capacity-report.json"
  write_heartbeats 2000000 100000 '{"nomad-admission":{"inProgress":false,"passes":15,"ok":true}}'
  out="$(run_wd --now 2000 --starvation-sec 300 --idle-nudge-sec 300)"
  write_heartbeats 2400000 100000 '{"nomad-admission":{"inProgress":false,"passes":16,"ok":true}}'
  out="$(run_wd --now 2400 --starvation-sec 300 --idle-nudge-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "failed allocation query never counts as idle for starvation"
  equal false "$(jq '.scalerNudged' <<< "$out")" "failed allocation query never counts as idle for autoscaler nudge"
}

test_concurrent_watchdog_invocation_skips_while_lock_is_held() {
  setup
  local ready="$root/lock-ready" waited=0 out
  : >> "$data/maintenance/watchdog.lock"
  # Source with_lock from lab-watchdog.sh and hold the lock in a child process.
  bash -c '. "$1"; with_lock "$2" sh -c '\''echo $$ > "$1.tmp" && mv "$1.tmp" "$1" && exec sleep 30'\'' sh "$3"' \
    _ "$deploy/lab-watchdog.sh" "$data/maintenance/watchdog.lock" "$ready" &
  local holder=$!
  while [[ ! -s "$ready" ]] && (( waited < 100 )); do sleep 0.1; waited=$((waited + 1)); done
  check "holder acquired watchdog lock" test -s "$ready"
  out="$(run_wd --now 1000)"
  equal 0 "$?" "concurrent run exits 0"
  equal "watchdog already running" "$(jq -r '.skipped' <<< "$out")" "skips while lock is held"
  kill "$holder" "$(cat "$ready")" 2>/dev/null || true
  wait "$holder" 2>/dev/null || true
}

test_defers_starvation_while_source_publication_is_in_flight_within_grace() {
  setup
  cat > "$root/nomad/nodes.json" <<'JSON'
[{"ID":"n-mac","Name":"mac-1","NodeClass":"mac-arm64","Status":"ready","SchedulingEligibility":"eligible","Meta":{}}]
JSON
  sqlite3 "$data/lab.db" "INSERT INTO jobs (id, name, ref, status, created_at, backend, host) VALUES (1, 'cold-pub', 'main', 'QUEUED', 100, 'nomad', 'lab');"

  # Source publication running for 400s (> starvation-sec=300, < async-work-grace-sec=1200) must NOT trigger starvation!
  write_heartbeats 1000000 100000 '{"nomad-admission":{"inProgress":false,"passes":10,"ok":true},"nomad-source-publication":{"inProgress":true,"inProgressMs":100000,"passes":0,"ok":true}}'
  local out
  out="$(run_wd --now 1000 --starvation-sec 300 --async-work-grace-sec 1200)"
  equal false "$(jq '.restarted' <<< "$out")" "pass 1 does not restart"

  write_heartbeats 1400000 100000 '{"nomad-admission":{"inProgress":false,"passes":14,"ok":true},"nomad-source-publication":{"inProgress":true,"inProgressMs":500000,"passes":0,"ok":true}}'
  out="$(run_wd --now 1400 --starvation-sec 300 --async-work-grace-sec 1200)"
  equal false "$(jq '.restarted' <<< "$out")" "defers queue starvation while source publication is in flight"
  equal 0 "$(jq '.stalls | length' <<< "$out")" "no stall within async-work grace"

  # If source publication stays wedged past async-work-grace-sec (1300s > 1200s), watchdog recovers it.
  write_heartbeats 2300000 100000 '{"nomad-admission":{"inProgress":false,"passes":20,"ok":true},"nomad-source-publication":{"inProgress":true,"inProgressMs":1300000,"passes":0,"ok":true}}'
  out="$(run_wd --now 2300 --starvation-sec 300 --async-work-grace-sec 1200)"
  equal true "$(jq '.restarted' <<< "$out")" "restarts if source publication wedges past async-work grace"
  check "names hung source publication" grep -q 'loop-stalled:nomad-source-publication' <<< "$(jq -r '.lastRestartReason' <<< "$out")"
}

test_excludes_jobs_only_awaiting_result_validation_from_starvation() {
  setup
  cat > "$root/nomad/nodes.json" <<'JSON'
[{"ID":"n-mac","Name":"mac-1","NodeClass":"mac-arm64","Status":"ready","SchedulingEligibility":"eligible","Meta":{}}]
JSON
  # Job is RUNNING with setup_done=1 and all commands already DONE (no unclaimed runnable work; only checks remain).
  sqlite3 "$data/lab.db" "
    INSERT INTO jobs (id, name, ref, status, setup_done, created_at, backend, host) VALUES (1, 'validating', 'main', 'RUNNING', 1, 100, 'nomad', 'lab');
    INSERT INTO commands (job_id, idx, cmd, timeout_sec, status) VALUES (1, 0, 'true', 60, 'DONE');
  "
  write_heartbeats 1000000 100000 '{"nomad-admission":{"inProgress":false,"passes":10,"ok":true}}'
  local out
  out="$(run_wd --now 1000 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "pass 1 does not restart"

  write_heartbeats 1400000 100000 '{"nomad-admission":{"inProgress":false,"passes":12,"ok":true}}'
  out="$(run_wd --now 1400 --starvation-sec 300)"
  equal false "$(jq '.restarted' <<< "$out")" "never restarts when job only awaits result validation"
  equal 0 "$(jq '.stalls | length' <<< "$out")" "no false starvation stall when zero unclaimed cases remain"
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
