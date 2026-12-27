#!/usr/bin/env bash
# Out-of-process hypervisor for the Nomad lab controller. Runs independently of the coordinator JVM so controller bugs,
# deadlocks or wedged loops can be detected and recovered without rolling back to older releases or restarting Nomad
# agents or the process supervisor.
#
# Checks:
#   1. Stale Nomad nodes: purges down/disconnected nodes with 0 active (DesiredStatus=run) allocations (immediately if
#      shadowed by a ready node of the same class and lab_capacity_id/name, or after --stale-node-sec), and re-enables
#      zombie ready+ineligible cloud nodes that reconnected after a completed client shutdown drain (after
#      --ineligible-node-sec with 0 holding allocations).
#   2. Per-loop coordinator heartbeats ($LAB_DATA/nomad/coordinator-heartbeats.json): detects a frozen JVM or a loop
#      wedged inside a single pass longer than --loop-stall-sec.
#   3. Outbox stall ($LAB_DATA/lab.db execution_outbox): detects unacknowledged intents persisting longer than
#      --outbox-stall-sec while Nomad answers /v1/status/leader.
#   4. End-to-end queue starvation: detects active, unpaused, uncancelled Nomad jobs sitting with zero active attempts
#      and zero progress for --starvation-sec while a compatible ready Nomad node sits idle (unless solve admission is
#      held by journal pressure).
#   5. Idle cloud autoscaler nudge: touches capacity.scalerRestartFile if desired > 0 with zero active jobs, zero
#      active leases and all ready cloud nodes idle beyond --idle-nudge-sec.
#
# On a coordinator stall (checks 2-4), captures a bounded jstack dump to $LAB_DATA/logs/watchdog-jstack-<ts>.txt and
# terminates ONLY nomad-coordinator so launchd/systemd restarts it on the current release. Rate-limited and skipped
# during active release staging or startup grace.
#
# Needs jq, curl and sqlite3 (plus zsh or flock for the watchdog lock). Written for macOS's bash 3.2.
set -uo pipefail
self="${BASH_SOURCE[0]}"
locked_status=75

fail() { printf 'lab-watchdog: %s\n' "$*" >&2; exit 1; }

usage() {
  echo "usage: lab-watchdog.sh --data DIR [--coordinator-config FILE] [--queue-settings FILE] [--nomad-addr URL]" >&2
  echo "  [--nomad-token-file FILE] [--nomad-cacert FILE] [--nomad-cert FILE] [--nomad-key FILE]" >&2
  echo "  [--loop-stall-sec N] [--outbox-stall-sec N] [--starvation-sec N] [--stale-node-sec N] [--ineligible-node-sec N]" >&2
  echo "  [--async-work-grace-sec N] [--idle-nudge-sec N] [--startup-grace-sec N] [--cooldown-sec N] [--max-restarts-per-hour N]" >&2
  echo "  [--now N] [--quiet]" >&2
  [[ -z "${1:-}" ]] || echo "lab-watchdog.sh: error: $1" >&2
  exit 2
}

# with_lock <lock> <command...>: run <command...> holding a non-blocking fcntl/flock lock on <lock>, or exit $locked_status.
with_lock() {
  local lock="$1"
  shift
  if command -v zsh >/dev/null 2>&1; then
    # shellcheck disable=SC2016 # variables expand in zsh
    zsh -c '
      zmodload zsh/system || exit 1
      local fd
      zsystem flock -t 0 -f fd -- "$1" 2>/dev/null || exit '"$locked_status"'
      shift
      "$@"
      exit $?
    ' _ "$lock" "$@"
  elif command -v flock >/dev/null 2>&1; then
    flock -n -E "$locked_status" "$lock" "$@"
  else
    "$@"
  fi
}

# integer <[+-]digits>: decimal integer value (strips leading zeros).
integer() {
  local digits="${1#[+-]}"
  digits="$((10#$digits))"
  if [[ "$1" == -* ]]; then echo "$((-digits))"; else echo "$digits"; fi
}

# atomic_write <dest> <content>: write <content> atomically into <dest> (same directory).
atomic_write() {
  local dest="$1" content="$2" dir tmp
  dir="$(dirname "$dest")"
  tmp="$(mktemp "$dir/.watchdog.XXXXXX")" || return 1
  printf '%s\n' "$content" > "$tmp" || { rm -f "$tmp"; return 1; }
  mv -f "$tmp" "$dest" || { rm -f "$tmp"; return 1; }
}

# mtime_of <path>: modification time in epoch seconds (portable across macOS and Linux).
mtime_of() {
  if [[ "$(uname -s)" == Darwin ]]; then
    stat -f %m "$1" 2>/dev/null
  else
    stat -c %Y "$1" 2>/dev/null
  fi
}

parse() {
  data="${LAB_DATA:-}"
  coordinator_config=""
  queue_settings=""
  nomad_addr=""
  nomad_token_file=""
  nomad_cacert=""
  nomad_cert=""
  nomad_key=""
  loop_stall_sec="${LAB_WATCHDOG_LOOP_STALL_SEC:-180}"
  outbox_stall_sec="${LAB_WATCHDOG_OUTBOX_STALL_SEC:-120}"
  starvation_sec="${LAB_WATCHDOG_STARVATION_SEC:-300}"
  stale_node_sec="${LAB_WATCHDOG_STALE_NODE_SEC:-600}"
  ineligible_node_sec="${LAB_WATCHDOG_INELIGIBLE_NODE_SEC:-120}"
  async_work_grace_sec="${LAB_WATCHDOG_ASYNC_WORK_GRACE_SEC:-1200}"
  idle_nudge_sec="${LAB_WATCHDOG_IDLE_NUDGE_SEC:-600}"
  startup_grace_sec="${LAB_WATCHDOG_STARTUP_GRACE_SEC:-120}"
  cooldown_sec="${LAB_WATCHDOG_COOLDOWN_SEC:-300}"
  max_restarts_per_hour="${LAB_WATCHDOG_MAX_RESTARTS_PER_HOUR:-3}"
  now_override=""
  quiet=""
  local option value
  while (( $# )); do
    option="$1"
    case "$option" in
    --quiet) quiet=1; shift; continue ;;
    --*=*) value="${option#*=}"; option="${option%%=*}"; shift ;;
    --data | --coordinator-config | --queue-settings | --nomad-addr | --nomad-token-file | --nomad-cacert | --nomad-cert | --nomad-key | \
    --loop-stall-sec | --outbox-stall-sec | --starvation-sec | --stale-node-sec | --ineligible-node-sec | --async-work-grace-sec | --idle-nudge-sec | \
    --startup-grace-sec | --cooldown-sec | --max-restarts-per-hour | --now)
      (( $# >= 2 )) || usage "argument $option: expected one argument"
      value="$2"; shift 2 ;;
    *) usage "unrecognized argument: $option" ;;
    esac
    case "$option" in
    --data) data="$value" ;;
    --coordinator-config) coordinator_config="$value" ;;
    --queue-settings) queue_settings="$value" ;;
    --nomad-addr) nomad_addr="$value" ;;
    --nomad-token-file) nomad_token_file="$value" ;;
    --nomad-cacert) nomad_cacert="$value" ;;
    --nomad-cert) nomad_cert="$value" ;;
    --nomad-key) nomad_key="$value" ;;
    --loop-stall-sec) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --loop-stall-sec: $value"; loop_stall_sec="$(integer "$value")" ;;
    --outbox-stall-sec) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --outbox-stall-sec: $value"; outbox_stall_sec="$(integer "$value")" ;;
    --starvation-sec) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --starvation-sec: $value"; starvation_sec="$(integer "$value")" ;;
    --stale-node-sec) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --stale-node-sec: $value"; stale_node_sec="$(integer "$value")" ;;
    --ineligible-node-sec) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --ineligible-node-sec: $value"; ineligible_node_sec="$(integer "$value")" ;;
    --async-work-grace-sec) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --async-work-grace-sec: $value"; async_work_grace_sec="$(integer "$value")" ;;
    --idle-nudge-sec) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --idle-nudge-sec: $value"; idle_nudge_sec="$(integer "$value")" ;;
    --startup-grace-sec) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --startup-grace-sec: $value"; startup_grace_sec="$(integer "$value")" ;;
    --cooldown-sec) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --cooldown-sec: $value"; cooldown_sec="$(integer "$value")" ;;
    --max-restarts-per-hour) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --max-restarts-per-hour: $value"; max_restarts_per_hour="$(integer "$value")" ;;
    --now) [[ "$value" =~ ^[0-9]+$ ]] || usage "invalid --now: $value"; now_override="$(integer "$value")" ;;
    *) usage "unrecognized argument: $option" ;;
    esac
  done
  [[ -n "$data" ]] || usage "the following argument is required: --data"
  while [[ "$data" == ?*/ ]]; do data="${data%/}"; done
  if [[ -z "$coordinator_config" && -n "${LAB_NOMAD_NATIVE_CONFIG:-}" && -r "$LAB_NOMAD_NATIVE_CONFIG" ]]; then
    coordinator_config="$(jq -r '.coordinatorConfig // empty' "$LAB_NOMAD_NATIVE_CONFIG" 2>/dev/null || true)"
  fi
  [[ -n "$coordinator_config" ]] || coordinator_config="$data/nomad/coordinator.json"
  if [[ -z "$queue_settings" ]]; then
    if [[ -n "${LAB_NOMAD_QUEUE_SETTINGS:-}" ]]; then
      queue_settings="$LAB_NOMAD_QUEUE_SETTINGS"
    elif [[ -n "${LAB_NOMAD_NATIVE_CONFIG:-}" && -r "$LAB_NOMAD_NATIVE_CONFIG" ]]; then
      queue_settings="$(jq -r '.labEnvironment.LAB_NOMAD_QUEUE_SETTINGS // empty' "$LAB_NOMAD_NATIVE_CONFIG" 2>/dev/null || true)"
    fi
    if [[ -n "$queue_settings" && "$queue_settings" != /* ]]; then
      queue_settings="$data/$queue_settings"
    fi
    [[ -n "$queue_settings" ]] || queue_settings="$data/nomad/queue.json"
  fi
}

# nomad_curl <method> <path> [json-body]: call Nomad HTTP API using resolved TLS/token settings.
nomad_curl() {
  local method="$1" path="$2" body="${3:-}" token=""
  local -a args
  args=(-fsS --max-time 5 -X "$method")
  if [[ "$nomad_addr" == https://* ]]; then
    [[ -n "$nomad_cacert" && -r "$nomad_cacert" ]] && args+=(--cacert "$nomad_cacert")
    [[ -n "$nomad_cert" && -r "$nomad_cert" ]] && args+=(--cert "$nomad_cert")
    [[ -n "$nomad_key" && -r "$nomad_key" ]] && args+=(--key "$nomad_key")
  fi
  if [[ -n "$nomad_token_file" && -r "$nomad_token_file" ]]; then
    token="$(tr -d '[:space:]' < "$nomad_token_file")"
    [[ -n "$token" ]] && args+=(-H "X-Nomad-Token: $token")
  fi
  if [[ -n "$body" ]]; then
    args+=(-H "Content-Type: application/json" -d "$body")
  fi
  curl "${args[@]}" "${nomad_addr%/}${path}"
}

# find_coordinator_pid: prints the PID of the running nomad-coordinator process, or nothing.
find_coordinator_pid() {
  if [[ -n "${LAB_WATCHDOG_PID_CMD:-}" ]]; then
    bash -c "$LAB_WATCHDOG_PID_CMD" 2>/dev/null | awk 'NR == 1 && /^[0-9]+$/ { print; exit }'
    return 0
  fi
  if [[ "$(uname -s)" == Darwin ]]; then
    pgrep -af 'com\.eignex\.lab\.(cli\.)?MainKt nomad-coordinator( |$)' 2>/dev/null | awk 'NR == 1 && /^[0-9]+$/ { print; exit }'
  else
    pgrep -f 'com\.eignex\.lab\.(cli\.)?MainKt nomad-coordinator( |$)' 2>/dev/null | awk 'NR == 1 && /^[0-9]+$/ { print; exit }'
  fi
}

# find_jstack <pid>: prints a usable jstack path, or nothing.
find_jstack() {
  local pid="$1" java_bin java_dir
  if [[ -n "${LAB_WATCHDOG_JSTACK:-}" && -x "$LAB_WATCHDOG_JSTACK" ]]; then
    printf '%s\n' "$LAB_WATCHDOG_JSTACK"
    return 0
  fi
  if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/jstack" ]]; then
    printf '%s\n' "$JAVA_HOME/bin/jstack"
    return 0
  fi
  java_bin="$(ps -o comm= -p "$pid" 2>/dev/null | awk '{ print $1 }')"
  if [[ -n "$java_bin" && "$java_bin" == /* ]]; then
    java_dir="$(dirname "$java_bin")"
    if [[ -x "$java_dir/jstack" ]]; then
      printf '%s\n' "$java_dir/jstack"
      return 0
    fi
  fi
  command -v jstack 2>/dev/null || true
}

# capture_jstack <pid> <logs_dir> <now>: capture thread dump with a 10s wall-clock cap; prints saved path or nothing.
capture_jstack() {
  local pid="$1" logs_dir="$2" now="$3" jstack_bin stamp dump helper waited=0 old
  jstack_bin="$(find_jstack "$pid")"
  [[ -n "$jstack_bin" ]] || return 0
  mkdir -p "$logs_dir" 2>/dev/null || return 0
  stamp="$(date -u +%Y%m%dT%H%M%SZ 2>/dev/null || printf '%s' "$now")"
  dump="$logs_dir/watchdog-jstack-${stamp}-${pid}.txt"
  "$jstack_bin" "$pid" > "$dump" 2>&1 &
  helper=$!
  while kill -0 "$helper" 2>/dev/null && (( waited < 10 )); do
    sleep 1
    waited=$((waited + 1))
  done
  if kill -0 "$helper" 2>/dev/null; then
    kill -KILL "$helper" 2>/dev/null || true
    printf '\n[lab-watchdog: jstack timed out after 10s]\n' >> "$dump"
  fi
  wait "$helper" 2>/dev/null || true
  # Keep the 10 newest dumps on the internal SSD.
  local count=0
  for old in $(ls -1t "$logs_dir"/watchdog-jstack-*.txt 2>/dev/null || true); do
    count=$((count + 1))
    (( count <= 10 )) || rm -f "$old" 2>/dev/null || true
  done
  printf '%s\n' "$dump"
}

# restart_coordinator <pid>: terminate ONLY nomad-coordinator so launchd/systemd restarts it on the current release.
restart_coordinator() {
  local pid="$1" waited=0
  if [[ -n "${LAB_WATCHDOG_RESTART_CMD:-}" ]]; then
    bash -c "$LAB_WATCHDOG_RESTART_CMD" _ "$pid"
    return $?
  fi
  kill -TERM "$pid" 2>/dev/null || return 0
  while kill -0 "$pid" 2>/dev/null && (( waited < 10 )); do
    sleep 1
    waited=$((waited + 1))
  done
  if kill -0 "$pid" 2>/dev/null; then
    kill -KILL "$pid" 2>/dev/null || true
  fi
  return 0
}

# staging_in_progress <data_dir> <now>: returns 0 when deploy/release.sh has an active (non-abandoned) staging release.
staging_in_progress() {
  local releases="$1/releases" now="$2" d pid mtime age max_age=1800
  # Published release dir awaiting activation holds the deployer's PID in .staging.
  for d in "$releases"/*/.staging; do
    [[ -f "$d" ]] || continue
    pid="$(tr -d '[:space:]' < "$d" 2>/dev/null || true)"
    mtime="$(mtime_of "$d" || echo 0)"
    age=$((now - mtime))
    if [[ "$pid" =~ ^[0-9]+$ ]] && kill -0 "$pid" 2>/dev/null && (( age < max_age )); then
      return 0
    fi
  done
  # Temporary .staging-* copy dir has no PID file yet; treat as active only if freshly modified.
  for d in "$releases"/.staging-*; do
    [[ -e "$d" ]] || continue
    mtime="$(mtime_of "$d" || echo 0)"
    age=$((now - mtime))
    if (( age < max_age )); then
      return 0
    fi
  done
  return 1
}

# sql_query <db> <sql>: run a read-only SQLite query with plain pipe-separated output and a short busy timeout.
sql_query() {
  sqlite3 -readonly -batch -list -noheader -cmd ".timeout 2000" "$1" "$2" 2>/dev/null
}

# run_watchdog: executes one locked watchdog pass and writes $data/maintenance/watchdog.json.
run_watchdog() {
  parse "$@"
  command -v jq >/dev/null 2>&1 || fail "lab-watchdog.sh needs jq"
  local now directory state_file report_file
  now="${now_override:-$(date +%s)}"
  directory="$data/maintenance"
  state_file="$directory/watchdog-state.json"
  report_file="$directory/watchdog.json"

  # Resolve Nomad address/TLS/token from coordinator.json when not explicitly overridden.
  local scaler_restart_file=""
  if [[ -r "$coordinator_config" ]]; then
    [[ -n "$nomad_addr" ]] || nomad_addr="$(jq -r '.address // empty' "$coordinator_config" 2>/dev/null || true)"
    if [[ -z "$nomad_token_file" ]]; then
      if [[ -r "$data/nomad/management.token" ]]; then
        nomad_token_file="$data/nomad/management.token"
      else
        nomad_token_file="$(jq -r '.tokenFile // empty' "$coordinator_config" 2>/dev/null || true)"
      fi
    fi
    scaler_restart_file="$(jq -r '.capacity.scalerRestartFile // empty' "$coordinator_config" 2>/dev/null || true)"
  fi
  [[ -n "$nomad_cacert" || ! -r "$data/nomad/nomad-agent-ca.pem" ]] || nomad_cacert="$data/nomad/nomad-agent-ca.pem"
  [[ -n "$nomad_cert" || ! -r "$data/nomad/global-cli-nomad.pem" ]] || nomad_cert="$data/nomad/global-cli-nomad.pem"
  [[ -n "$nomad_key" || ! -r "$data/nomad/global-cli-nomad-key.pem" ]] || nomad_key="$data/nomad/global-cli-nomad-key.pem"

  local coord_pid=""
  coord_pid="$(find_coordinator_pid || true)"

  # If this host has neither coordinator config nor explicit Nomad address nor running coordinator, nothing to watch.
  if [[ ! -r "$coordinator_config" && -z "$nomad_addr" && -z "$coord_pid" ]]; then
    local skipped_report
    skipped_report="$(jq -cn --argjson at "$now" '{at: $at, ok: true, skipped: "no nomad coordinator configured"}')"
    [[ -n "$quiet" ]] || printf '%s\n' "$skipped_report"
    return 0
  fi

  # Load persisted watchdog state.
  local state
  if [[ -r "$state_file" ]] && jq -e 'type == "object"' "$state_file" >/dev/null 2>&1; then
    state="$(cat "$state_file")"
  else
    state='{"restarts":[],"downNodes":{},"ineligibleNodes":{},"outboxFirstSeen":{},"starvationSince":0,"starvationWatermark":"","idleCloudSince":0,"lastScalerNudgeAt":0}'
  fi

  local stalls_json='[]' purged_json='[]' recovered_json='[]' errors_json='[]'
  local scaler_nudged=false restarted=false restart_skipped=""
  local last_restart_at="null" last_restart_reason="null" last_jstack="null"

  add_stall() { stalls_json="$(jq -cn --argjson a "$stalls_json" --arg s "$1" '$a + [$s]')"; }
  add_purged() { purged_json="$(jq -cn --argjson a "$purged_json" --arg s "$1" '$a + [$s]')"; }
  add_recovered() { recovered_json="$(jq -cn --argjson a "$recovered_json" --arg s "$1" '$a + [$s]')"; }
  add_error() { errors_json="$(jq -cn --argjson a "$errors_json" --arg s "$1" '$a + [$s]')"; }

  # 1. Nomad API reachability + stale node hygiene + ready/idle node inventory.
  local nomad_ok=0 nodes_json='[]' ready_cloud_total=0 ready_cloud_busy=0
  local idle_classes_json='[]' new_down_nodes='{}' new_ineligible_nodes='{}'
  if [[ -n "$nomad_addr" ]] && command -v curl >/dev/null 2>&1; then
    local leader
    if leader="$(nomad_curl GET /v1/status/leader 2>/dev/null)" && [[ -n "$leader" && "$leader" != '""' ]]; then
      nomad_ok=1
      if nodes_json="$(nomad_curl GET '/v1/nodes?meta=true' 2>/dev/null)" && jq -e 'type == "array"' <<< "$nodes_json" >/dev/null 2>&1; then
        # Index ready nodes (class + capacity_id + name) and count active allocations per ready node.
        local ready_meta='[]' node_id node_name node_class node_status node_cap node_elig allocs_json active_allocs
        while IFS='|' read -r node_id node_name node_class node_status node_elig node_cap; do
          [[ -n "$node_id" ]] || continue
          if [[ "$node_status" == "ready" ]]; then
            ready_meta="$(jq -cn --argjson a "$ready_meta" --arg id "$node_id" --arg name "$node_name" \
              --arg cls "$node_class" --arg cap "$node_cap" \
              '$a + [{id:$id, name:$name, nodeClass:$cls, cap:$cap}]')"
            if [[ "$node_elig" != "ineligible" ]]; then
              active_allocs=-1
              if allocs_json="$(nomad_curl GET "/v1/node/$node_id/allocations" 2>/dev/null)" && jq -e 'type == "array"' <<< "$allocs_json" >/dev/null 2>&1; then
                active_allocs="$(jq '[.[] | select(.ClientStatus == "pending" or .ClientStatus == "running" or .ClientStatus == "unknown")] | length' <<< "$allocs_json")"
              fi
              if (( active_allocs == 0 )); then
                idle_classes_json="$(jq -cn --argjson a "$idle_classes_json" --arg cls "$node_class" '$a + [$cls] | unique')"
              fi
              if [[ "$node_class" != *mac* && "$node_class" != *native* && "$node_class" != *darwin* ]]; then
                ready_cloud_total=$((ready_cloud_total + 1))
                # Treat failed allocation queries (active_allocs < 0) as unknown/busy rather than idle.
                (( active_allocs == 0 )) || ready_cloud_busy=$((ready_cloud_busy + 1))
              fi
            elif [[ "$node_class" != *mac* && "$node_class" != *native* && "$node_class" != *darwin* ]]; then
              # Detect zombie ready+ineligible cloud nodes that reconnected after a completed client shutdown drain
              # (drain_on_shutdown persists SchedulingEligibility=ineligible across client restarts on the same disk).
              local detail_json zombie_drain=0
              if detail_json="$(nomad_curl GET "/v1/node/$node_id" 2>/dev/null)" &&
                jq -e --arg id "$node_id" '
                  def rfc3339_epoch:
                    capture("^(?<dt>[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})(?:\\.[0-9]+)?(?<tz>Z|[+-][0-9]{2}:[0-9]{2})$")
                    | (.dt + "Z" | fromdateiso8601)
                      - (if .tz == "Z" then 0 else
                          (if .tz[0:1] == "-" then -1 else 1 end)
                          * ((.tz[1:3] | tonumber) * 3600 + (.tz[4:6] | tonumber) * 60)
                        end);
                  (.Status // "") == "ready"
                  and (.SchedulingEligibility // "") == "ineligible"
                  and (.Drain // false) == false
                  and (.DrainStrategy == null)
                  and ((.LastDrain.Status // "") == "complete")
                  and ((.LastDrain.AccessorID // "") == ("client:" + $id))
                  and ((.LastDrain.Meta.message // "") == "shutting down")
                  and ((.StatusUpdatedAt | type) == "number")
                  and ((.LastDrain.UpdatedAt | type) == "string")
                  and ((.StatusUpdatedAt) > (.LastDrain.UpdatedAt | rfc3339_epoch))
                ' <<< "$detail_json" >/dev/null 2>&1; then
                zombie_drain=1
              fi
              if (( zombie_drain == 1 )); then
                active_allocs=-1
                if allocs_json="$(nomad_curl GET "/v1/node/$node_id/allocations" 2>/dev/null)" && jq -e 'type == "array"' <<< "$allocs_json" >/dev/null 2>&1; then
                  active_allocs="$(jq '[.[] | select(.ClientStatus == "pending" or .ClientStatus == "running" or .ClientStatus == "unknown")] | length' <<< "$allocs_json")"
                fi
                if (( active_allocs == 0 )); then
                  local first_inelig
                  first_inelig="$(jq -r --arg id "$node_id" --argjson now "$now" '(.ineligibleNodes // {})[$id] // $now' <<< "$state")"
                  if (( now - first_inelig >= ineligible_node_sec )); then
                    local elig_body
                    elig_body="$(jq -cn --arg id "$node_id" '{NodeID: $id, Eligibility: "eligible"}')"
                    if nomad_curl POST "/v1/node/$node_id/eligibility" "$elig_body" >/dev/null 2>&1; then
                      add_recovered "$node_id"
                    else
                      add_error "failed to re-enable zombie ineligible Nomad node $node_id"
                      new_ineligible_nodes="$(jq -cn --argjson m "$new_ineligible_nodes" --arg id "$node_id" --argjson t "$first_inelig" '$m + {($id): $t}')"
                    fi
                  else
                    new_ineligible_nodes="$(jq -cn --argjson m "$new_ineligible_nodes" --arg id "$node_id" --argjson t "$first_inelig" '$m + {($id): $t}')"
                  fi
                fi
              fi
            fi
          fi
        done < <(jq -r '.[] | [(.ID // ""), (.Name // ""), (.NodeClass // ""), (.Status // ""), (.SchedulingEligibility // "eligible"), (.Meta.lab_capacity_id // "")] | join("|")' <<< "$nodes_json")

        # Inspect down/disconnected nodes for auto-purge.
        while IFS='|' read -r node_id node_name node_class node_status node_cap; do
          [[ -n "$node_id" ]] || continue
          # If /v1/nodes omitted Meta, fetch the individual node record to check lab_capacity_id.
          if [[ -z "$node_cap" ]]; then
            local detail_json
            if detail_json="$(nomad_curl GET "/v1/node/$node_id" 2>/dev/null)"; then
              node_cap="$(jq -r '.Meta.lab_capacity_id // empty' <<< "$detail_json" 2>/dev/null || true)"
            fi
          fi
          active_allocs=-1
          if allocs_json="$(nomad_curl GET "/v1/node/$node_id/allocations" 2>/dev/null)" && jq -e 'type == "array"' <<< "$allocs_json" >/dev/null 2>&1; then
            # Ignore allocations already marked DesiredStatus=stop: a node that powered off mid-kill never reports
            # ClientStatus=complete, leaving ClientStatus=running + DesiredStatus=stop indefinitely.
            active_allocs="$(jq '[.[] | select((.ClientStatus == "pending" or .ClientStatus == "running" or .ClientStatus == "unknown") and (.DesiredStatus // "run") == "run")] | length' <<< "$allocs_json")"
          fi
          local first_down shadowed=0
          first_down="$(jq -r --arg id "$node_id" --argjson now "$now" '.downNodes[$id] // $now' <<< "$state")"
          if jq -e --arg cls "$node_class" --arg cap "$node_cap" --arg name "$node_name" \
            'any(.[]; .nodeClass == $cls and (($cap != "" and .cap == $cap) or ($name != "" and .name == $name)))' \
            <<< "$ready_meta" >/dev/null 2>&1; then
            shadowed=1
          fi
          if (( active_allocs == 0 )) && (( shadowed == 1 || now - first_down >= stale_node_sec )); then
            if nomad_curl POST "/v1/node/$node_id/purge" >/dev/null 2>&1; then
              add_purged "$node_id"
            else
              add_error "failed to purge stale Nomad node $node_id"
              new_down_nodes="$(jq -cn --argjson m "$new_down_nodes" --arg id "$node_id" --argjson t "$first_down" '$m + {($id): $t}')"
            fi
          else
            new_down_nodes="$(jq -cn --argjson m "$new_down_nodes" --arg id "$node_id" --argjson t "$first_down" '$m + {($id): $t}')"
          fi
        done < <(jq -r '.[] | select(.Status == "down" or .Status == "disconnected") | [(.ID // ""), (.Name // ""), (.NodeClass // ""), (.Status // ""), (.Meta.lab_capacity_id // "")] | join("|")' <<< "$nodes_json")
      else
        add_error "failed to query Nomad /v1/nodes"
      fi
    fi
  fi

  # 2. Per-loop coordinator heartbeats.
  local hb_file="$data/nomad/coordinator-heartbeats.json"
  local coord_started_sec=0 volume_held=0 async_admission_active=0
  if [[ -r "$hb_file" ]] && jq -e 'type == "object" and has("generatedAt")' "$hb_file" >/dev/null 2>&1; then
    local hb_gen_sec hb_age hb_pid hb_vol_prob
    hb_gen_sec="$(jq -r '(.generatedAt // 0) / 1000 | floor' "$hb_file")"
    hb_pid="$(jq -r '.pid // empty' "$hb_file")"
    hb_vol_prob="$(jq -r '.volumeProblem // empty' "$hb_file")"
    if [[ -n "$coord_pid" && ( -z "$hb_pid" || "$hb_pid" == "$coord_pid" ) ]]; then
      coord_started_sec="$(jq -r '(.startedAt // 0) / 1000 | floor' "$hb_file")"
      [[ -n "$hb_vol_prob" ]] && volume_held=1
      hb_age=$((now - hb_gen_sec))
      if (( hb_age > loop_stall_sec )); then
        add_stall "heartbeats-stale:${hb_age}s"
      fi
      local loop_name in_prog_sec
      while IFS='|' read -r loop_name in_prog_sec; do
        [[ -n "$loop_name" ]] || continue
        if (( in_prog_sec > loop_stall_sec )); then
          add_stall "loop-stalled:${loop_name}:${in_prog_sec}s"
        fi
      done < <(jq -r '
        (.loops // {}) | to_entries[]
        | select(.key == "nomad-admission" or .key == "nomad-reconcile" or .key == "nomad-capacity"
                 or .key == "nomad-volume-health" or .key == "nomad-result-journal-status")
        | select(.value.inProgress == true)
        | [.key, (((.value.inProgressMs // 0) / 1000 | floor) | tostring)] | join("|")' "$hb_file")
      # Asynchronous admission work (source mirror/export publication and preparation plan adoption) legitimately defers
      # session creation while running, up to async_work_grace_sec; beyond that bound, treat it as stalled.
      while IFS='|' read -r loop_name in_prog_sec; do
        [[ -n "$loop_name" ]] || continue
        if (( in_prog_sec > async_work_grace_sec )); then
          add_stall "loop-stalled:${loop_name}:${in_prog_sec}s"
        else
          async_admission_active=1
        fi
      done < <(jq -r '
        (.loops // {}) | to_entries[]
        | select(.key == "nomad-source-publication" or .key == "nomad-preparation-plan")
        | select(.value.inProgress == true)
        | [.key, (((.value.inProgressMs // 0) / 1000 | floor) | tostring)] | join("|")' "$hb_file")
    fi
  fi

  # Check whether solve admission is currently held due to result-journal backpressure.
  local journal_held=0
  local journal_file="$data/nomad/result-journal-status.json"
  if [[ -r "$journal_file" ]] && jq -e '.status.solveAdmission.held == true' "$journal_file" >/dev/null 2>&1; then
    journal_held=1
  fi

  # 3 & 4. SQLite read-only invariant checks (outbox stall + end-to-end queue starvation + idle cloud leases).
  local db="$data/lab.db"
  local prev_outbox_first_seen new_outbox_first_seen='{}' starvation_since starvation_wm idle_cloud_since last_scaler_nudge
  prev_outbox_first_seen="$(jq -c '.outboxFirstSeen // {}' <<< "$state")"
  starvation_since="$(jq -r '.starvationSince // 0' <<< "$state")"
  starvation_wm="$(jq -r '.starvationWatermark // ""' <<< "$state")"
  idle_cloud_since="$(jq -r '.idleCloudSince // 0' <<< "$state")"
  last_scaler_nudge="$(jq -r '.lastScalerNudgeAt // 0' <<< "$state")"

  local active_jobs=0 active_attempts=0 active_leases=0 local_busy=0
  if [[ -r "$db" ]] && command -v sqlite3 >/dev/null 2>&1; then
    # 3. Outbox stall (only meaningful when Nomad server is reachable; track first-seen per intent ID).
    if (( nomad_ok == 1 )); then
      local outbox_rows
      if outbox_rows="$(sql_query "$db" "SELECT id, operation FROM execution_outbox WHERE acknowledged = 0 ORDER BY id LIMIT 100;")"; then
        local row_id row_op first_seen age max_stop_age=0 max_any_age=0 stalled_count=0
        while IFS='|' read -r row_id row_op; do
          [[ -n "$row_id" ]] || continue
          first_seen="$(jq -r --arg id "$row_id" --argjson now "$now" '.[$id] // $now' <<< "$prev_outbox_first_seen")"
          new_outbox_first_seen="$(jq -cn --argjson m "$new_outbox_first_seen" --arg id "$row_id" --argjson t "$first_seen" '$m + {($id): $t}')"
          age=$((now - first_seen))
          if [[ "$row_op" == "STOP" || "$row_op" == "stop" ]]; then
            (( age > max_stop_age )) && max_stop_age="$age"
            (( age >= outbox_stall_sec )) && stalled_count=$((stalled_count + 1))
          else
            (( age > max_any_age )) && max_any_age="$age"
            (( age >= outbox_stall_sec && journal_held == 0 && volume_held == 0 )) && stalled_count=$((stalled_count + 1))
          fi
        done <<< "$outbox_rows"
        if (( max_stop_age >= outbox_stall_sec )); then
          add_stall "outbox-stalled:${stalled_count}-unacked-${max_stop_age}s"
        elif (( max_any_age >= outbox_stall_sec && journal_held == 0 && volume_held == 0 )); then
          add_stall "outbox-stalled:${stalled_count}-unacked-${max_any_age}s"
        fi
      fi
    fi

    # 4. End-to-end queue starvation & active lease count.
    local stats_line
    if stats_line="$(sql_query "$db" "SELECT
        (SELECT COUNT(*) FROM jobs WHERE backend='nomad' AND status IN ('QUEUED','RUNNING') AND paused=0 AND cancel_requested=0),
        (SELECT COUNT(*) FROM iteration_attempts WHERE state IN ('claimed','preparing','executing','uploading')),
        (SELECT COALESCE(MAX(id), 0) FROM execution_events),
        (SELECT COALESCE(MAX(created_at), 0) FROM execution_sessions),
        (SELECT COALESCE(MAX(finished_at), 0) FROM iteration_attempts),
        (SELECT COUNT(*) FROM execution_checks),
        (SELECT COUNT(*) FROM capacity_leases WHERE expires_at > $((now * 1000))),
        (SELECT COUNT(*) FROM jobs WHERE status = 'RUNNING' AND local = 1);")"; then
      local max_event max_sess max_fin checks_cnt
      IFS='|' read -r active_jobs active_attempts max_event max_sess max_fin checks_cnt active_leases local_busy <<< "$stats_line"
      local cur_wm="${max_event:-0}:${max_sess:-0}:${max_fin:-0}:${checks_cnt:-0}"
      local native_held=0
      if (( local_busy > 0 )) || [[ -e "$data/nomad/update-pending" ]]; then
        native_held=1
      fi

      # Match queued work against the idle ready nodes' actual target placement capabilities (host, nodeTags, market,
      # and planned bench case requiredTags), excluding native targets while local analysis or a pending update holds
      # native admission.
      local compatible_idle=0 idle_target_count
      idle_target_count="$(jq 'length' <<< "$idle_classes_json")"
      if (( nomad_ok == 1 && journal_held == 0 && volume_held == 0 && active_jobs > 0 && active_attempts == 0 && idle_target_count > 0 )); then
        local idle_targets_json='[]'
        if [[ -r "$queue_settings" ]] && jq -e '.targets | type == "array"' "$queue_settings" >/dev/null 2>&1; then
          idle_targets_json="$(jq -c --argjson idle "$idle_classes_json" --argjson nativeHeld "$native_held" '
            [(.targets // [])[]
             | select((.template.nodeClass // "") as $c | $idle | index($c) != null)
             | ((.template.platform // "") == "mac") as $native
             | select(($nativeHeld == 0) or ($native | not))
             | ((.market // "spot") | ascii_downcase | gsub("_"; "-")) as $market
             | {
                 nodeClass: .template.nodeClass,
                 native: $native,
                 caps: ((.tags // []) + ["platform:" + (if $native then "mac" else "linux" end)] + (if $native then ["local"] else ["cloud", $market] end))
               }]' "$queue_settings" 2>/dev/null || echo '[]')"
        else
          # Fallback when queue.json is absent: infer platform/local/cloud only; jobs with nodeTags fail closed.
          idle_targets_json="$(jq -cn --argjson idle "$idle_classes_json" --argjson nativeHeld "$native_held" '
            [$idle[] | (test("mac|native|darwin"; "i")) as $native
             | select(($nativeHeld == 0) or ($native | not))
             | {nodeClass: ., native: $native, caps: (if $native then ["platform:mac", "local"] else ["platform:linux", "cloud", "spot"] end)}]' 2>/dev/null || echo '[]')"
        fi

        local jobs_json
        if jobs_json="$(sql_query "$db" "SELECT COALESCE(json_group_array(json_object(
            'id', j.id,
            'host', j.host,
            'experiment', CASE WHEN json_valid(j.experiment) THEN json(j.experiment) ELSE json('{}') END,
            'caseTags', COALESCE((SELECT json_group_array(DISTINCT t.value)
              FROM problems p, json_each(
                CASE WHEN json_valid(p.problem) AND json_type(p.problem, '$.benchCase.resources.requiredTags') = 'array'
                  THEN json_extract(p.problem, '$.benchCase.resources.requiredTags')
                  ELSE '[]' END
              ) t
              WHERE p.job_id = j.id), json('[]'))
          )), '[]')
          FROM jobs j
          WHERE j.backend='nomad' AND j.status IN ('QUEUED','RUNNING') AND j.paused=0 AND j.cancel_requested=0
            AND (j.setup_done = 0 OR EXISTS (
              SELECT 1 FROM commands c WHERE c.job_id = j.id AND c.status = 'QUEUED' AND c.host IS NULL
            ));")"; then
          if jq -e --argjson targets "$idle_targets_json" '
            any(.[];
              (.host // "auto") as $host
              | (.experiment.nodeTags.require // []) as $req
              | (.experiment.nodeTags.exclude // []) as $excl
              | (((($req | index("on-demand")) != null) or (($excl | index("spot")) != null))
                  or ((.experiment.profile != null) and (($req | index("spot")) == null) and (($excl | index("on-demand")) == null))) as $onDemand
              | (if $onDemand then "on-demand" else "spot" end) as $jobMarket
              | (($req + (.caseTags // [])) | unique) as $allReq
              | any($targets[];
                  (($host == "lab" and .native) or ($host == "aws" and (.native | not)) or ($host == "auto"))
                  and (if (.native | not) then (.caps | index($jobMarket) != null) else true end)
                  and (.caps as $c | all($allReq[]; . as $r | $c | index($r) != null))
                  and (.caps as $c | all($excl[]; . as $e | $c | index($e) == null)))
            )' <<< "${jobs_json:-[]}" >/dev/null 2>&1; then
            compatible_idle=1
          fi
        fi
      fi

      if (( nomad_ok == 1 && journal_held == 0 && volume_held == 0 && async_admission_active == 0 && active_jobs > 0 && active_attempts == 0 && compatible_idle == 1 )); then
        if [[ "$cur_wm" == "$starvation_wm" && "$starvation_since" -gt 0 ]]; then
          if (( now - starvation_since >= starvation_sec )); then
            add_stall "queue-starved:${active_jobs}-jobs-0-attempts-$((now - starvation_since))s"
          fi
        else
          starvation_since="$now"
          starvation_wm="$cur_wm"
        fi
      else
        starvation_since=0
        starvation_wm="$cur_wm"
      fi
    fi
  fi

  # 5. Idle cloud autoscaler nudge: cloud nodes sitting ready+empty with desired > 0, zero active jobs, zero leases.
  local cap_report="$data/nomad/capacity-report.json"
  if [[ -n "$scaler_restart_file" && -r "$cap_report" ]] && (( nomad_ok == 1 )); then
    local desired_total
    desired_total="$(jq '[(.decision.desired // {}) | to_entries[] | (.value // 0)] | add // 0' "$cap_report" 2>/dev/null || echo 0)"
    if (( desired_total > 0 && active_jobs == 0 && active_leases == 0 && ready_cloud_total > 0 && ready_cloud_busy == 0 )); then
      if (( idle_cloud_since == 0 )); then
        idle_cloud_since="$now"
      elif (( now - idle_cloud_since >= idle_nudge_sec && now - last_scaler_nudge >= idle_nudge_sec )); then
        if mkdir -p "$(dirname "$scaler_restart_file")" 2>/dev/null && : > "$scaler_restart_file" 2>/dev/null; then
          scaler_nudged=true
          last_scaler_nudge="$now"
          idle_cloud_since="$now"
        else
          add_error "failed to touch scalerRestartFile $scaler_restart_file"
        fi
      fi
    else
      idle_cloud_since=0
    fi
  else
    idle_cloud_since=0
  fi

  # Filter restart history to the last 3600 seconds.
  local recent_restarts restarts_last_hour
  recent_restarts="$(jq -c --argjson cutoff "$((now - 3600))" '[(.restarts // [])[] | select(.at >= $cutoff)]' <<< "$state")"
  restarts_last_hour="$(jq 'length' <<< "$recent_restarts")"
  last_restart_at="$(jq 'if length > 0 then .[-1].at else null end' <<< "$recent_restarts")"
  last_restart_reason="$(jq 'if length > 0 then .[-1].reason else null end' <<< "$recent_restarts")"
  last_jstack="$(jq 'if length > 0 then .[-1].jstack else null end' <<< "$recent_restarts")"

  # Recovery action if any stall invariant tripped (NEVER rolls back; NEVER touches Nomad agents or supervisor).
  local stall_count
  stall_count="$(jq 'length' <<< "$stalls_json")"
  if (( stall_count > 0 )); then
    local reason_summary
    reason_summary="$(jq -r 'join(", ")' <<< "$stalls_json")"
    if staging_in_progress "$data" "$now"; then
      restart_skipped="release staging in progress"
    elif [[ -z "$coord_pid" ]]; then
      restart_skipped="coordinator not running"
    elif (( coord_started_sec > 0 && now - coord_started_sec < startup_grace_sec )); then
      restart_skipped="coordinator startup grace ($((now - coord_started_sec))s < ${startup_grace_sec}s)"
    elif [[ "$last_restart_at" != "null" ]] && (( now - last_restart_at < cooldown_sec )); then
      restart_skipped="cooldown ($((now - last_restart_at))s < ${cooldown_sec}s)"
    elif (( restarts_last_hour >= max_restarts_per_hour )); then
      restart_skipped="rate limit (${restarts_last_hour}/${max_restarts_per_hour} per hour)"
    else
      local dump_path=""
      dump_path="$(capture_jstack "$coord_pid" "$data/logs" "$now" || true)"
      if restart_coordinator "$coord_pid"; then
        restarted=true
        new_outbox_first_seen='{}'
        starvation_since=0
        recent_restarts="$(jq -c --argjson a "$recent_restarts" --argjson at "$now" \
          --arg reason "$reason_summary" --arg jstack "$dump_path" \
          '$a + [{at: $at, reason: $reason, jstack: (if $jstack == "" then null else $jstack end)}]' <<< 'null')"
        restarts_last_hour="$(jq 'length' <<< "$recent_restarts")"
        last_restart_at="$now"
        last_restart_reason="$(jq -cn --arg s "$reason_summary" '$s')"
        if [[ -n "$dump_path" ]]; then
          last_jstack="$(jq -cn --arg s "$dump_path" '$s')"
        else
          last_jstack="null"
        fi
      else
        add_error "failed to restart nomad-coordinator pid $coord_pid"
      fi
    fi
  fi

  # Persist updated state and report atomically.
  # shellcheck disable=SC2174 # only the maintenance directory itself is private
  mkdir -p -m 700 "$directory" 2>/dev/null || fail "cannot create $directory"
  local new_state
  new_state="$(jq -n \
    --argjson restarts "$recent_restarts" \
    --argjson downNodes "$new_down_nodes" \
    --argjson ineligibleNodes "$new_ineligible_nodes" \
    --argjson outboxFirstSeen "$new_outbox_first_seen" \
    --argjson starvationSince "$starvation_since" \
    --arg starvationWatermark "$starvation_wm" \
    --argjson idleCloudSince "$idle_cloud_since" \
    --argjson lastScalerNudgeAt "$last_scaler_nudge" \
    '{restarts: $restarts, downNodes: $downNodes, ineligibleNodes: $ineligibleNodes, outboxFirstSeen: $outboxFirstSeen,
      starvationSince: $starvationSince, starvationWatermark: $starvationWatermark,
      idleCloudSince: $idleCloudSince, lastScalerNudgeAt: $lastScalerNudgeAt}')"
  atomic_write "$state_file" "$new_state" || fail "cannot write $state_file"

  local ok_flag=true err_count
  err_count="$(jq 'length' <<< "$errors_json")"
  if (( stall_count > 0 || err_count > 0 )); then ok_flag=false; fi

  local report
  report="$(jq -n \
    --argjson at "$now" \
    --argjson ok "$ok_flag" \
    --arg pid "$coord_pid" \
    --argjson stalls "$stalls_json" \
    --argjson purgedNodes "$purged_json" \
    --argjson recoveredNodes "$recovered_json" \
    --argjson scalerNudged "$scaler_nudged" \
    --argjson restarted "$restarted" \
    --arg restartSkipped "$restart_skipped" \
    --argjson restartsLastHour "$restarts_last_hour" \
    --argjson lastRestartAt "$last_restart_at" \
    --argjson lastRestartReason "$last_restart_reason" \
    --argjson lastJstack "$last_jstack" \
    --argjson errors "$errors_json" \
    '{
      at: $at,
      ok: $ok,
      coordinatorPid: (if $pid == "" then null else ($pid | tonumber) end),
      stalls: $stalls,
      purgedNodes: $purgedNodes,
      recoveredNodes: $recoveredNodes,
      scalerNudged: $scalerNudged,
      restarted: $restarted,
      restartSkipped: (if $restartSkipped == "" then null else $restartSkipped end),
      restartsLastHour: $restartsLastHour,
      lastRestartAt: $lastRestartAt,
      lastRestartReason: $lastRestartReason,
      lastJstack: $lastJstack,
      errors: $errors
    }')"
  atomic_write "$report_file" "$report" || fail "cannot write $report_file"

  local purged_count recovered_count
  purged_count="$(jq 'length' <<< "$purged_json")"
  recovered_count="$(jq 'length' <<< "$recovered_json")"
  if [[ -z "$quiet" || "$restarted" == true || "$scaler_nudged" == true || "$purged_count" -gt 0 || "$recovered_count" -gt 0 || "$err_count" -gt 0 ]]; then
    jq -c . <<< "$report"
  fi
  return 0
}

main() {
  parse "$@"
  local directory="$data/maintenance" status
  # shellcheck disable=SC2174 # only the maintenance directory itself is private
  mkdir -p -m 700 "$directory" || exit 1
  : >> "$directory/watchdog.lock" || exit 1
  with_lock "$directory/watchdog.lock" "$BASH" "$self" __run "$@"
  status=$?
  if (( status == locked_status )); then
    [[ -n "$quiet" ]] || echo '{"skipped":"watchdog already running"}'
    exit 0
  fi
  exit "$status"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  case "${1:-}" in
  __run) shift; run_watchdog "$@" ;;
  *) main "$@" ;;
  esac
fi
