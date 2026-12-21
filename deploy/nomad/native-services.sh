#!/usr/bin/env bash
# Render or install independent Mac services. Ordinary lab updates never restart Nomad or its supervisor.
#
# native-services.sh --config FILE --output DIR             render the plists into DIR and register nothing
# native-services.sh --config FILE --install [--restart-agents]
#                                                           render into dataDir/nomad/service-files and register them;
#                                                           changed agent or supervisor plists need --restart-agents
# native-services.sh --init-runtime DIR [--server-ip IP]    install the pinned Nomad binary and private TLS files
#
# Besides the Nomad agents, the supervisor and the coordinator, the settings may name an inputSigner, one or more
# capacity adapters (capacityAdapter or capacityAdapters: [{name, launcher, provider, config}]) and an autoscaler:
# {binary, config, restartFile, awaitHosts, environment}. The autoscaler runs under
# scaler-service.sh, which waits for awaitHosts (the provider endpoints it calls) to resolve and restarts it when
# restartFile appears; name the same file as capacity.scalerRestartFile in the coordinator's settings.
#
# Needs jq. Written for macOS's bash 3.2.
# shellcheck disable=SC1091 # launchd.sh and hashicorp.sh are checked on their own
set -uo pipefail
native_here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
. "$native_here/../launchd.sh"
. "$native_here/hashicorp.sh"

fail() { printf 'native-services: %s\n' "$*" >&2; exit 1; }

load_native_settings() {
  command -v jq >/dev/null || fail "native-services.sh needs jq"
  settings="$(jq -e 'if type == "object" then . else error("settings must be an object") end' "$1")" ||
    fail "cannot read settings $1"
}

# The process supervisor JVM's options; worker-entrypoint.sh gives the cloud workers' supervisor the same.
supervisor_jvm="-Xms4m -Xmx48m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1"
# The capacity adapter's small JVM: it only polls provider APIs every ten seconds.
adapter_jvm="-Xms16m -Xmx128m -XX:+UseSerialGC -XX:TieredStopAtLevel=1"

# absolute <variable> <path>: set <variable> to <path> normalised as Python's pathlib writes it; fails unless absolute.
absolute() {
  local path="$2" part normalised="" lead=/ IFS=/
  [[ "$path" == /* ]] || fail "service paths must be absolute"
  [[ "$path" == //* && "$path" != ///* ]] && lead=//
  set -f
  for part in $path; do
    [[ -z "$part" || "$part" == . ]] || normalised+="/$part"
  done
  set +f
  if [[ -n "$normalised" ]]; then normalised="${lead%/}$normalised"; else normalised="$lead"; fi
  printf -v "$1" '%s' "$normalised"
}

# setting <key>: a value from the settings as text; fails when it is missing.
setting() {
  jq -er --arg key "$1" '.[$key] | if type == "string" then . elif . == null then empty else tostring end' \
    <<< "$settings" || fail "settings lack $1"
}

# setting_path <variable> <key>: set <variable> to the setting as an absolute path (see absolute); fails when it is
# missing. setting's own failure ends only its command substitution, so this ends the script after its message.
setting_path() {
  local text
  text="$(setting "$2")" || exit 1
  absolute "$1" "$text"
}

# json_path <variable> <reason> <jq filter> [file]: set <variable> to the filter's text of the file (the settings
# without one) as an absolute path; fails with <reason> when the filter finds nothing.
json_path() {
  local text
  if (( $# > 3 )); then text="$(jq -er "$3" "$4")"; else text="$(jq -er "$3" <<< "$settings")"; fi || fail "$2"
  absolute "$1" "$text"
}

# A jq truthiness that matches Python's.
truthy='def truthy: . != null and . != false and . != 0 and . != "" and . != [] and . != {};'

# check_agent <file>: the reason a Nomad agent configuration is unfit, or nothing.
check_agent() {
  jq -r "$truthy"'
    if (.bind_addr == "127.0.0.1" or .bind_addr == "::1") and ((.advertise // {}).http | truthy | not) then
      "a loopback agent requires an explicit HTTP advertise address"
    elif (.dev_mode | truthy) or ((.acl // {}).enabled | truthy | not) then
      "Nomad must use persistent non-dev state and ACLs"
    elif [(.tls // {}) as $tls | "http", "rpc", "verify_server_hostname", "verify_https_client", "ca_file",
        "cert_file", "key_file" | $tls[.] | truthy] | all | not then
      "Nomad requires mutual TLS for HTTP and RPC"
    else empty end' "$1"
}

# render [output dir]: validate the settings in $settings and write one plist per service into the output directory,
# dataDir/nomad/service-files by default. Sets output, labels (in installation order) and data.
render() {
  output="$1"
  local launcher worker binary supervisor socket local_lock home java environment agent_environment
  local server_path client_path coordinator_config reason file user role signer_config
  local adapter_launcher adapter_provider adapter_config adapter_name adapter_count adapter_index
  local scaler_binary scaler_config scaler_restart scaler_environment scaler_service name
  local -a roles scaler_hosts adapter_roles adapter_launchers adapter_providers adapter_configs
  setting_path data dataDir
  # shellcheck disable=SC2154 # absolute sets it
  local state="$data/nomad"
  [[ -n "$output" ]] || output="$state/service-files"
  setting_path launcher labLauncher
  setting_path worker workerLauncher
  [[ "$worker/" != */current/* ]] || fail "worker launcher must pin an immutable release"
  setting_path binary nomadBinary
  setting_path supervisor supervisorLauncher
  # The supervisor outlives ordinary updates, so it runs from an immutable release, never the moving current one.
  [[ "$supervisor/" != */current/* ]] || fail "supervisor launcher must pin an immutable release"
  setting_path socket supervisorSocket
  setting_path local_lock localLock
  setting_path home home
  setting path > /dev/null
  setting_path java javaHome
  environment="$(jq -c --arg home "$home" --arg java "$java" --arg data "$data" --arg lock "$local_lock" \
    '{HOME: $home, PATH: .path, JAVA_HOME: $java, LAB_DATA: $data, LAB_NATIVE_EXECUTION_LOCK: $lock}
     + (.labEnvironment // {})' <<< "$settings")" || fail "unreadable labEnvironment"
  jq -e --arg data "$data" --arg lock "$local_lock" '.LAB_DATA == $data and .LAB_NATIVE_EXECUTION_LOCK == $lock' \
    <<< "$environment" > /dev/null || fail "native workers and maintenance must use the same data and ownership lock"
  # Supervisor and Nomad agents never inherit the lab's provider/control configuration.
  agent_environment="$(jq -r '{PATH, HOME, JAVA_HOME} | to_entries[] | "\(.key)=\(.value)"' <<< "$environment")"
  environment="$(jq -r 'to_entries[] | "\(.key)=\(.value)"' <<< "$environment")"
  setting_path server_path serverConfig
  setting_path client_path clientConfig
  for file in "$server_path" "$client_path"; do
    jq -e 'type == "object"' "$file" > /dev/null 2>&1 || fail "cannot read Nomad configuration $file"
    reason="$(check_agent "$file")" || fail "cannot read Nomad configuration $file"
    [[ -z "$reason" ]] || fail "$reason"
    json_path reason "Nomad configuration $file lacks data_dir" .data_dir "$file"
  done
  jq -e "$truthy"'((.server // {}).enabled | truthy) and .server.bootstrap_expect == 1' "$server_path" > /dev/null ||
    fail "initial server must be explicitly single-server"
  jq -e "$truthy"'((.client // {}).enabled | truthy) and (.client.servers | truthy)' "$client_path" > /dev/null ||
    fail "native client requires an explicit server route"
  jq -e "$truthy"'[(.plugin // [])[] | ((.raw_exec // {}).config // [{}])[0].enabled | truthy] | any' \
    "$client_path" > /dev/null || fail "native client requires raw_exec"
  jq -e '((.client.reserved // {}).memory // 0) > 0' "$client_path" > /dev/null ||
    fail "native client requires a host memory reserve"
  setting_path coordinator_config coordinatorConfig
  roles=(nomad-server nomad-client process-supervisor nomad-coordinator)
  if jq -e "$truthy"'.inputSigner | truthy' <<< "$settings" > /dev/null; then
    # The signer runs the lab launcher, whose path stays the same across releases: an update never changes its plist.
    jq -e '.inputSigner | type == "object" and (has("python") or has("script")) | not' <<< "$settings" > /dev/null ||
      fail "inputSigner now runs the lab launcher (eignex-lab input-signer): remove its python and script settings"
    json_path signer_config "inputSigner lacks config" .inputSigner.config
    roles+=(input-signer)
  fi
  adapter_roles=()
  adapter_launchers=()
  adapter_providers=()
  adapter_configs=()
  if jq -e "$truthy"'.capacityAdapter | truthy' <<< "$settings" > /dev/null; then
    # Cloud capacity renewal must not change with ordinary updates: it runs from an immutable release, and changes
    # only when its launcher or configuration does.
    jq -e '.capacityAdapter | type == "object" and (has("python") or has("script")) | not' <<< "$settings" > /dev/null ||
      fail "capacityAdapter runs the lab launcher (eignex-lab capacity-adapter): remove its python and script settings"
    json_path adapter_launcher "capacityAdapter lacks launcher" .capacityAdapter.launcher
    [[ "$adapter_launcher/" != */current/* ]] || fail "capacity adapter launcher must pin an immutable release"
    adapter_provider="$(jq -er '.capacityAdapter.provider' <<< "$settings")" || fail "capacityAdapter lacks provider"
    [[ "$adapter_provider" == aws || "$adapter_provider" == gcp || "$adapter_provider" == hetzner ]] || fail "capacityAdapter provider must be aws, gcp or hetzner"
    json_path adapter_config "capacityAdapter lacks config" .capacityAdapter.config
    roles+=(capacity-adapter)
    adapter_roles+=(capacity-adapter)
    adapter_launchers+=("$adapter_launcher")
    adapter_providers+=("$adapter_provider")
    adapter_configs+=("$adapter_config")
  fi
  if jq -e "$truthy"'.capacityAdapters | truthy' <<< "$settings" > /dev/null; then
    jq -e '.capacityAdapters | type == "array" and length > 0' <<< "$settings" > /dev/null ||
      fail "capacityAdapters must be a non-empty array"
    jq -e '.capacityAdapters | all(.[]; type == "object" and (has("python") or has("script") | not))' <<< "$settings" > /dev/null ||
      fail "capacityAdapters entries run the lab launcher (eignex-lab capacity-adapter): remove python and script settings"
    jq -e '.capacityAdapters | all(.[]; (.name | type == "string" and test("^[a-z][a-z0-9-]*$")))
      and ([.[].name] | unique | length) == length' <<< "$settings" > /dev/null ||
      fail "capacityAdapters entries require distinct lowercase names"
    adapter_count="$(jq -r '.capacityAdapters | length' <<< "$settings")"
    for (( adapter_index = 0; adapter_index < adapter_count; adapter_index++ )); do
      adapter_name="$(jq -er --argjson i "$adapter_index" '.capacityAdapters[$i].name' <<< "$settings")" || fail "capacityAdapters entry lacks name"
      json_path adapter_launcher "capacityAdapters[$adapter_name] lacks launcher" ".capacityAdapters[$adapter_index].launcher"
      [[ "$adapter_launcher/" != */current/* ]] || fail "capacity adapter launcher must pin an immutable release"
      adapter_provider="$(jq -er --argjson i "$adapter_index" '.capacityAdapters[$i].provider' <<< "$settings")" ||
        fail "capacityAdapters[$adapter_name] lacks provider"
      [[ "$adapter_provider" == aws || "$adapter_provider" == gcp || "$adapter_provider" == hetzner ]] || fail "capacityAdapter provider must be aws, gcp or hetzner"
      json_path adapter_config "capacityAdapters[$adapter_name] lacks config" ".capacityAdapters[$adapter_index].config"
      roles+=("capacity-adapter-$adapter_name")
      adapter_roles+=("capacity-adapter-$adapter_name")
      adapter_launchers+=("$adapter_launcher")
      adapter_providers+=("$adapter_provider")
      adapter_configs+=("$adapter_config")
    done
  fi
  if jq -e "$truthy"'.autoscaler | truthy' <<< "$settings" > /dev/null; then
    json_path scaler_binary "autoscaler lacks binary" .autoscaler.binary
    json_path scaler_config "autoscaler lacks config" .autoscaler.config
    json_path scaler_restart "autoscaler lacks restartFile" .autoscaler.restartFile
    # Without a host to wait for, a boot before the network is up starts an autoscaler that never scales.
    jq -e '.autoscaler.awaitHosts | type == "array" and length > 0 and all(.[]; type == "string" and test("^[A-Za-z0-9.-]+$"))' \
      <<< "$settings" > /dev/null || fail "autoscaler lacks awaitHosts: the provider endpoints it must resolve before it starts"
    scaler_hosts=()
    while IFS= read -r name; do scaler_hosts+=("$name"); done < <(jq -r '.autoscaler.awaitHosts[]' <<< "$settings")
    scaler_environment="$(jq -er '.autoscaler.environment // {} | if type == "object" and all(.[]; type == "string")
      then to_entries[] | "\(.key)=\(.value)" else error("not text") end' <<< "$settings")" ||
      fail "autoscaler environment must map names to text"
    scaler_service="$(cat "$native_here/scaler-service.sh")" || fail "cannot read scaler-service.sh"
    roles+=(autoscaler)
  fi
  user="$(jq -r 'if has("user") then .user else empty end' <<< "$settings")"
  [[ -n "$user" ]] || user="$(id -un)"
  [[ "$user" != root ]] || fail "native execution must run as the lab user, never root"
  # shellcheck disable=SC2174 # only the output directory itself is private
  mkdir -p -m 700 "$output" || fail "cannot create $output"
  labels=()
  for role in "${roles[@]}"; do
    labels+=("com.eignex.lab.$role")
    # macOS grants an external volume (where releases may live) per responsible program, and a daemon is its own:
    # starting each through /bin/sh lets one Full Disk Access grant to /bin/sh cover every service and its children.
    # shellcheck disable=SC2016 # expanded by that shell
    set -- /bin/sh -c 'exec "$0" "$@"'
    case "$role" in
    nomad-server) set -- "$@" "$binary" agent -config "$server_path" ;;
    nomad-client) set -- "$@" "$binary" agent -config "$client_path" ;;
    process-supervisor) set -- "$@" "$supervisor" process-supervisor --socket "$socket" --local-lock "$local_lock" ;;
    nomad-coordinator) set -- "$@" "$launcher" nomad-coordinator "$coordinator_config" ;;
    input-signer) set -- "$@" "$launcher" input-signer --config "$signer_config" ;;
    capacity-adapter | capacity-adapter-*)
      for (( adapter_index = 0; adapter_index < ${#adapter_roles[@]}; adapter_index++ )); do
        if [[ "${adapter_roles[$adapter_index]}" == "$role" ]]; then
          set -- "$@" "${adapter_launchers[$adapter_index]}" capacity-adapter "${adapter_providers[$adapter_index]}" "${adapter_configs[$adapter_index]}"
          break
        fi
      done ;;
    autoscaler) set -- /bin/sh -c "$scaler_service" "$scaler_binary" "$scaler_config" "$scaler_restart" "${scaler_hosts[@]}" ;;
    esac
    case "$role" in
    nomad-coordinator) printf '%s\n' "$environment" ;;
    # A small heap: the supervisor only relays processes, and every MiB it holds is one the measured work lacks.
    process-supervisor) printf '%s\nEIGNEX_LAB_OPTS=%s\n' "$agent_environment" "$supervisor_jvm" ;;
    capacity-adapter | capacity-adapter-*) printf '%s\nEIGNEX_LAB_OPTS=%s\n' "$agent_environment" "$adapter_jvm" ;;
    # Its provider credentials come from its own environment (a profile name), never from the lab's.
    autoscaler) printf '%s\n%s\n' "$agent_environment" "$scaler_environment" ;;
    *) printf '%s\n' "$agent_environment" ;;
    esac |
      launchd_plist "com.eignex.lab.$role" "$user" "$data" "$data/logs/$role.log" true "" "$@" \
        > "$output/com.eignex.lab.$role.plist" || fail "cannot write $output/com.eignex.lab.$role.plist"
  done
}

check_install_services() {
  local restart_agents="$1" label running="" agent
  [[ "$(uname -s)" == Darwin ]] || fail "service installation requires macOS"
  for label in "${labels[@]}"; do
    launchctl print "system/$label" >/dev/null 2>&1 && running+=" $label "
    agent=""
    [[ "$label" == *nomad-coordinator || "$label" == *input-signer || "$label" == *.capacity-adapter ||
      "$label" == *.capacity-adapter-* || "$label" == *autoscaler || -n "$restart_agents" ]] || agent=1
    if [[ -n "$agent" && "$running" == *" $label "* ]] &&
      ! cmp -s "/Library/LaunchDaemons/$label.plist" "$output/$label.plist"; then
      fail "agent/supervisor changes require explicit --restart-agents maintenance"
    fi
  done
  printf '%s\n' "$running"
}

install_services() {
  local restart_agents="$1" label running
  running="$(check_install_services "$restart_agents")" || return 1
  [[ -d "$data/logs" ]] || mkdir "$data/logs" || fail "cannot create $data/logs"
  for label in "${labels[@]}"; do
    # The signer, the capacity adapter and the autoscaler hold no state: a changed one restarts here, an unchanged one
    # keeps running.
    if [[ ( "$label" == *input-signer || "$label" == *.capacity-adapter || "$label" == *.capacity-adapter-* || "$label" == *autoscaler ) &&
      -z "$restart_agents" && "$running" == *" $label "* ]]; then
      ! cmp -s "/Library/LaunchDaemons/$label.plist" "$output/$label.plist" || continue
    else
      [[ "$label" == *nomad-coordinator || -n "$restart_agents" || "$running" != *" $label "* ]] || continue
    fi
    reload_daemon "$label" "$output/$label.plist" || fail "cannot register $label"
  done
  echo "Native services installed. Ordinary lab updates restart only the coordinator/API/runner."
}

install_runtime() {
  local state="$1" server_ip="$2" version platform binary download role key
  [[ "$state" == /* ]] || state="$PWD/$state"
  # shellcheck disable=SC2174 # only the state directory itself is private
  { mkdir -p -m 700 "$state" && chmod 700 "$state"; } || fail "cannot create $state"
  state="$(cd "$state" && pwd -P)"
  version="$(hashicorp_pin nomad.version)" && platform="$(hashicorp_platform)" || exit 1
  binary="$state/bin/nomad-$version"
  [[ -d "$state/bin" ]] || mkdir "$state/bin" || fail "cannot create $state/bin"
  download="$(mktemp "$state/bin/.nomad-XXXXXX")" || fail "cannot create a download in $state/bin"
  if ! hashicorp_fetch nomad "$platform" "$download"; then
    rm -f "$download"
    exit 1
  fi
  if [[ -e "$binary" ]]; then
    cmp -s "$binary" "$download" || { rm -f "$download"; fail "refusing to overwrite a pinned Nomad binary"; }
    rm -f "$download"
  else
    { chmod 755 "$download" && mv "$download" "$binary"; } || fail "cannot install $binary"
  fi
  tls() {
    local output
    output="$(cd "$state" && "$binary" tls "$@" 2>&1)" || fail "nomad tls $* failed: $output"
  }
  [[ -e "$state/nomad-agent-ca.pem" ]] || tls ca create
  for role in server client cli; do
    [[ ! -e "$state/global-$role-nomad.pem" ]] || continue
    if [[ "$role" == server ]]; then tls cert create -server -additional-ipaddress "$server_ip"
    else tls cert create "-$role"
    fi
  done
  for key in "$state"/*-key.pem; do
    [[ -e "$key" ]] && chmod 600 "$key"
  done
  echo "Verified native Nomad $version and initialized private TLS files in $state"
}

usage() {
  echo "usage: native-services.sh [--config CONFIG] [--output OUTPUT] [--install] [--restart-agents]" >&2
  echo "  [--init-runtime INIT_RUNTIME] [--server-ip SERVER_IP]" >&2
  echo "native-services.sh: error: $1" >&2
  exit 2
}

main() {
  local config="" output="" install="" restart_agents="" init_runtime="" server_ip=127.0.0.1 option value
  while (( $# )); do
    option="$1"
    case "$option" in
    --install) install=1; shift; continue ;;
    --restart-agents) restart_agents=1; shift; continue ;;
    --*=*) value="${option#*=}"; option="${option%%=*}"; shift ;;
    --config | --output | --init-runtime | --server-ip)
      (( $# >= 2 )) || usage "argument $option: expected one argument"
      value="$2"; shift 2 ;;
    *) usage "unrecognized arguments: $option" ;;
    esac
    case "$option" in
    --config) config="$value" ;;
    --output) output="$value" ;;
    --init-runtime) init_runtime="$value" ;;
    --server-ip) server_ip="$value" ;;
    *) usage "unrecognized arguments: $option" ;;
    esac
  done
  if [[ -n "$init_runtime" ]]; then
    [[ "$(uname -s)" == Darwin ]] || fail "native runtime installation requires macOS"
    install_runtime "$init_runtime" "$server_ip"
    return
  fi
  if [[ -z "$config" || ( -n "$output" && -n "$install" ) || ( -z "$output" && -z "$install" ) ]]; then
    usage "provide --config and exactly one of --output or --install"
  fi
  load_native_settings "$config"
  render "$output"
  if [[ -z "$install" ]]; then
    echo "Rendered native service files in $output; registered nothing"
    return
  fi
  install_services "$restart_agents"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  main "$@"
fi
