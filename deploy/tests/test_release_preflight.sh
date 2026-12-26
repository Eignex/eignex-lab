#!/usr/bin/env bash
# Exercise deployment with a built distribution and fake service manager hooks.
# bash deploy/tests/test_release_preflight.sh [test name...]
# shellcheck disable=SC2016 # literal shell text for the fixtures
set -uo pipefail
deploy="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
distribution="$deploy/../lab-app/build/install/eignex-lab"
java_home="${JAVA_HOME:?set JAVA_HOME to the lab JDK used to build installDist}"
[[ -x "$distribution/bin/eignex-lab" ]] || { echo 'Build the lab distribution with ./gradlew :lab-app:installDist first' >&2; exit 1; }

# shellcheck source=/dev/null
. "$deploy/tests/harness.sh"

setup() {
  root="$(mktemp -d)"
  root="$(cd "$root" && pwd -P)"
  project="$root/checkout"
  data="$root/data"
  envfile="$root/home/.config/eignex-lab/lab.env"
  mkdir -p "$project/deploy" "$root/bin" "$(dirname "$envfile")" "$data/releases/previous" \
    "$project/lab-app/build/install"
  ln -s previous "$data/releases/current"
  cp "$deploy/"{install,update,release,preflight,launchd}.sh "$project/deploy/"
  cp -R "$distribution/." "$project/lab-app/build/install/eignex-lab"
  launcher="$project/lab-app/build/install/eignex-lab/bin/eignex-lab"
  mv "$launcher" "$launcher.real"
  cat > "$launcher" <<'LAUNCHER'
#!/bin/bash
set -euo pipefail
printf '%s|%s|%s\n' "$1" "$(readlink "$LAB_DATA/releases/current")" "$0" >> "$LAB_DATA/../checks"
[[ "$1" == check || "${!#}" == --check-config ]]
exec "$0.real" "$@"
LAUNCHER
  cat > "$project/gradlew" <<'GRADLE'
#!/bin/bash
if [[ "$*" == *printJavaHome* ]]; then printf '%s\n' "$LAB_TEST_JDK"; else [[ "$*" == *"clean installDist"* ]]; fi
GRADLE
  chmod +x "$launcher" "$project/gradlew"
  git init -q "$project"
  git -C "$project" -c user.name=Fixture -c user.email=fixture@example.com commit --allow-empty -qm 'test: fixture'
  jq '.targets = [.targets[1]]' "$deploy/nomad/queue.example.json" > "$data/queue settings.json"
  jq '.pools[0] += {nodeClass: "linux-amd64-spot", vcpus: 8, memoryMiB: 32768}' \
    "$deploy/nomad/capacity.example.json" > "$data/capacity settings.json"
  jq '.localCores = 8 | .localPressureHours = 1 | .pools[0].reserveCpuMillis = 1000' \
    "$data/capacity settings.json" > "$data/retired capacity.json"
  jq '.capacity = {settingsFile: "capacity settings.json", inventoryFiles: [], healthTokenFile: "/private/unused"}' \
    "$deploy/nomad/coordinator.example.json" > "$data/coordinator settings.json"
  printf 'LAB_DATA="%s"\nLAB_NOMAD_QUEUE_SETTINGS="%s"\nLAB_DOCKER=none\nLAB_HOST=192.0.2.1\n' \
    "$data" 'queue settings.json' > "$envfile"
  printf '%s\n' '[]' > "$root/systemd-environment.json"
  : > "$root/hooks"
  cat > "$root/bin/systemctl" <<'SYSTEMCTL'
#!/bin/bash
set -euo pipefail
[[ "$1" == --user ]]
if [[ "$2" == is-enabled ]]; then [[ "$3" == eignex-lab-nomad-coordinator ]]; exit; fi
printf '%s|%s\n' "${*:2}" "$(readlink "$LAB_TEST_ROOT/data/releases/current")" >> "$LAB_TEST_ROOT/hooks"
SYSTEMCTL
  cat > "$root/bin/loginctl" <<'LOGINCTL'
#!/bin/bash
set -euo pipefail
printf '%s|%s\n' "$1" "$(readlink "$LAB_TEST_ROOT/data/releases/current")" >> "$LAB_TEST_ROOT/hooks"
LOGINCTL
  cat > "$root/bin/busctl" <<'BUSCTL'
#!/bin/bash
set -euo pipefail
[[ "${*:1:3}" == '--user --json=short --no-pager' ]]
case "$4:$7" in
call:org.freedesktop.systemd1.Manager)
  [[ "$8" == LoadUnit && "$9" == s ]]
  jq -cn --arg unit "${10}" '{type:"o",data:[("/fixture/" + $unit)]}' ;;
get-property:org.freedesktop.systemd1.Manager)
  case "$8" in
  Environment)
    jq -c '{type:"as",data:.}' "$LAB_TEST_ROOT/systemd-environment.json" ;;
  UnitPath)
    jq -cn --arg path "$LAB_TEST_ROOT/systemd-user" '{type:"as",data:[$path]}' ;;
  *) exit 1 ;;
  esac ;;
get-property:org.freedesktop.systemd1.Service)
  [[ "${*:8}" == 'WorkingDirectory Environment EnvironmentFiles UnsetEnvironment ExecStart' ]]
  jq -cn --arg root "$LAB_TEST_ROOT" --arg java "$LAB_TEST_JDK" '
    {type:"s",data:($root + "/data")},
    {type:"as",data:[("LAB_DATA=" + $root + "/data"), ("JAVA_HOME=" + $java),
      "LAB_NOMAD_QUEUE_SETTINGS=queue settings.json", "LAB_HOST=192.0.2.1", "PATH=/usr/bin:/bin"]},
    {type:"a(sb)",data:[]},
    {type:"as",data:["LAB_PORT"]},
    {type:"a(sasbttttuii)",data:[["/fixture/current", ["/fixture/current", "nomad-coordinator", "coordinator settings.json"], false]]}' ;;
*) exit 1 ;;
esac
BUSCTL
  chmod +x "$root/bin/"{systemctl,loginctl,busctl}
}

run_deployment() {
  env -i PATH="$root/bin:$PATH" HOME="$root/home" LAB_TEST_ROOT="$root" LAB_TEST_JDK="$java_home" LAB_UPDATE_PULLED=1 \
    bash "$project/deploy/$1.sh" > "$root/output" 2>&1
}

check_refused_release() {
  equal previous "$(readlink "$data/releases/current")" 'the previous release is still current'
  check 'never calls a restart or registration hook' test ! -s "$root/hooks"
  check 'never opens the job database' test ! -e "$data/lab.db"
}

test_update_uses_installed_coordinator_capacity_settings() {
  setup
  jq '.capacity.settingsFile = "retired capacity.json"' "$data/coordinator settings.json" > "$data/coordinator.new"
  mv "$data/coordinator.new" "$data/coordinator settings.json"
  # Neither lab.env nor the API and runner unit environments specify the coordinator's capacity file.
  run_deployment update && { cat "$root/output"; echo '  failed: update succeeded' >&2; exit 1; }
  check 'reports all retired keys and their file' grep -F 'localCores, localPressureHours, reserveCpuMillis from retired capacity.json' "$root/output"
  check_refused_release
}

test_install_rejects_retired_api_and_runner_capacity_settings() {
  setup
  printf 'LAB_NOMAD_CAPACITY_SETTINGS="retired capacity.json"\n' >> "$envfile"
  run_deployment install && { cat "$root/output"; echo '  failed: install succeeded' >&2; exit 1; }
  check 'reports all retired keys and their file' grep -F 'localCores, localPressureHours, reserveCpuMillis from retired capacity.json' "$root/output"
  check_refused_release
}

test_install_rejects_retired_capacity_settings_inherited_from_systemd() {
  setup
  printf '%s\n' '["LAB_NOMAD_CAPACITY_SETTINGS=retired capacity.json"]' > "$root/systemd-environment.json"
  run_deployment install && { cat "$root/output"; echo '  failed: install succeeded' >&2; exit 1; }
  check 'reports the inherited capacity settings error' grep -F \
    'localCores, localPressureHours, reserveCpuMillis from retired capacity.json' "$root/output"
  check_refused_release
}

test_install_refuses_unverified_systemd_startup_overrides() {
  setup
  local dropin="$root/systemd-user/eignex-lab-api.service.d/10-fixture.conf"
  mkdir -p "$(dirname "$dropin")"
  printf '[Service]\nEnvironment="LAB_NOMAD_CAPACITY_SETTINGS=retired capacity.json"\n' > "$dropin"
  run_deployment install && { cat "$root/output"; echo '  failed: install succeeded' >&2; exit 1; }
  check 'reports where the startup override lives' grep -F "$dropin" "$root/output"
  check_refused_release
}

test_update_rejects_inconsistent_queue_and_capacity_pool() {
  setup
  jq '.pools[0].vcpus = 7' "$data/capacity settings.json" > "$data/capacity.new"
  mv "$data/capacity.new" "$data/capacity settings.json"
  run_deployment update && { cat "$root/output"; echo '  failed: update succeeded' >&2; exit 1; }
  check 'runs the queue and capacity cross-check' grep -F 'queue target linux-amd64-spot counts 8 CPUs, pool general-spot has 7' "$root/output"
  check_refused_release
}

check_accepted_release() {
  local current roles="$1"
  current="$(readlink "$data/releases/current")"
  check 'promotes the new release' test "$current" != previous
  check 'never opens the job database' test ! -e "$data/lab.db"
  check 'the checks used the immutable staged binary before promotion' grep -Fqx \
    "$roles|previous|$data/releases/$current/bin/eignex-lab" "$root/checks"
  check 'uses the installed service hooks after promotion' grep -Fqx "restart eignex-lab-api eignex-lab-runner|$current" "$root/hooks"
}

test_valid_update_checks_every_service_then_activates_and_restarts() {
  setup
  printf '%s\n' '["LAB_NOMAD_QUEUE_SETTINGS=unused-overridden.json","LAB_PORT=bad-unset"]' > "$root/systemd-environment.json"
  check 'update succeeds' run_deployment update
  check_accepted_release nomad-coordinator
  equal $'api\nrunner\nnomad-coordinator' "$(cut -d'|' -f1 "$root/checks")" 'checks all affected services'
  equal 2 "$(wc -l < "$root/hooks" | tr -d ' ')" 'restarts the API and runner, then only the coordinator'
  check 'restarts the coordinator on the candidate' grep -Fqx \
    "restart eignex-lab-nomad-coordinator|$(readlink "$data/releases/current")" "$root/hooks"
}

test_valid_install_checks_every_service_then_activates_and_registers() {
  setup
  local dropin="$root/systemd-user/service.d/10-fixture.conf"
  mkdir -p "$(dirname "$dropin")"
  printf '[Service]\nRestartSec=30\n' > "$dropin"
  printf 'LAB_NOMAD_CAPACITY_SETTINGS="capacity settings.json"\n' >> "$envfile"
  check 'install succeeds' run_deployment install
  check_accepted_release api
  equal $'api\nrunner\nnomad-coordinator' "$(cut -d'|' -f1 "$root/checks")" 'checks the new units and existing coordinator'
  check 'calls the ordinary registration hooks' grep -Fqx \
    "enable eignex-lab-api eignex-lab-runner|$(readlink "$data/releases/current")" "$root/hooks"
}

setup_native_services() {
  setup
  cp "$deploy/"{host-maintenance,public-address,worker-rollout,lab-watchdog}.sh "$project/deploy/"
  mkdir -p "$project/deploy/nomad"
  cp "$deploy/nomad/"{native-services,hashicorp}.sh "$project/deploy/nomad/"
  cp "$deploy/nomad/server.example.json" "$data/server.json"
  cp "$deploy/nomad/client.example.json" "$data/client.json"
  jq --arg root "$root" --arg data "$data" --arg java "$java_home" \
    '. + {dataDir: $data, home: ($root + "/home"), javaHome: $java, path: "/usr/bin:/bin", user: "lab",
      localLock: ($data + "/native.lock"), serverConfig: ($data + "/server.json"), clientConfig: ($data + "/client.json"),
      coordinatorConfig: ($data + "/coordinator settings.json"), labEnvironment: {LAB_NOMAD_QUEUE_SETTINGS: "queue settings.json"}}' \
    "$deploy/nomad/native-services.example.json" > "$data/native.json"
  printf 'LAB_PATH="%s/bin"\nLAB_NOMAD_NATIVE_CONFIG="%s/native.json"\n' "$root" "$data" >> "$envfile"
  cat > "$root/bin/launchctl" <<'LAUNCHCTL'
#!/bin/bash
[[ "$1" == print && "$2" =~ ^system/com\.eignex\.lab\.(nomad-server|nomad-client|process-supervisor)$ ]]
LAUNCHCTL
  cat > "$root/bin/cmp" <<'CMP'
#!/bin/bash
[[ "$1" == -s && "$2" =~ ^/Library/LaunchDaemons/com\.eignex\.lab\.(nomad-server|nomad-client|process-supervisor)\.plist$ ]]
CMP
  cat > "$root/bin/sudo" <<'SUDO'
#!/bin/bash
set -euo pipefail
case "$1:$2" in
launchctl:print) shift; exec "${0%/*}/launchctl" "$@" ;;
launchctl:bootstrap|install:-m|pmset:-a)
  printf '%s|%s\n' "$*" "$(readlink "$LAB_TEST_ROOT/data/releases/current")" >> "$LAB_TEST_ROOT/hooks" ;;
*) echo "Unexpected command: $*" >&2; exit 1 ;;
esac
SUDO
  chmod +x "$root/bin/"{launchctl,cmp,sudo}
}

test_native_install_uses_the_rendered_coordinator_environment() {
  setup_native_services
  jq '.labEnvironment.LAB_NOMAD_CAPACITY_SETTINGS = "retired capacity.json"' \
    "$data/native.json" > "$data/native.new"
  mv "$data/native.new" "$data/native.json"
  run_deployment install && { cat "$root/output"; echo '  failed: install succeeded' >&2; exit 1; }
  check 'reports all retired keys and their file' grep -F 'localCores, localPressureHours, reserveCpuMillis from retired capacity.json' "$root/output"
  equal $'api\nrunner\nnomad-coordinator' "$(cut -d'|' -f1 "$root/checks")" 'reaches the coordinator preflight'
  check_refused_release
}

test_valid_native_install_keeps_pinned_services_running() {
  setup_native_services
  if ! run_deployment install; then cat "$root/output" >&2; exit 1; fi
  local current
  current="$(readlink "$data/releases/current")"
  check 'promotes the candidate' test "$current" != previous
  check 'uses the immutable candidate to check the coordinator before promotion' grep -Fqx \
    "nomad-coordinator|previous|$data/releases/$current/bin/eignex-lab" "$root/checks"
  check 'registers the coordinator after promotion' grep -Fqx \
    "launchctl bootstrap system /Library/LaunchDaemons/com.eignex.lab.nomad-coordinator.plist|$current" "$root/hooks"
  check 'does not re-register the agents or supervisor' test -z "$(grep -E 'nomad-server|nomad-client|process-supervisor' "$root/hooks")"
  check 'never opens the job database' test ! -e "$data/lab.db"
}

if (( $# )); then
  run_tests "$@"
elif [[ "$(uname -s)" == Darwin ]]; then
  run_tests test_native_install_uses_the_rendered_coordinator_environment test_valid_native_install_keeps_pinned_services_running
else
  run_tests test_install_rejects_retired_api_and_runner_capacity_settings test_install_rejects_retired_capacity_settings_inherited_from_systemd \
    test_install_refuses_unverified_systemd_startup_overrides test_update_rejects_inconsistent_queue_and_capacity_pool \
    test_update_uses_installed_coordinator_capacity_settings test_valid_install_checks_every_service_then_activates_and_registers \
    test_valid_update_checks_every_service_then_activates_and_restarts
fi
