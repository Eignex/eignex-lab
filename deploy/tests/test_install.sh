#!/usr/bin/env bash
# Tests of deploy/install.sh, with an isolated home and distribution and no service registration, and of
# deploy/release.sh. Needs git and jq, and plutil on the Mac.
# bash deploy/tests/test_install.sh [test name...]
# shellcheck disable=SC2016 # literal shell text for the stubs
set -uo pipefail
deploy="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# shellcheck source=/dev/null # the shared test harness, checked on its own
. "$deploy/tests/harness.sh"
setup() {
  root="$(mktemp -d)"
  root="$(cd "$root" && pwd -P)"
}
# without_lab <command...>: the command without any LAB_* variable from the caller.
without_lab() {
  local variable removed=()
  for variable in $(compgen -e); do [[ "$variable" == LAB_* ]] && removed+=(-u "$variable"); done
  env ${removed[@]+"${removed[@]}"} "$@"
}
plist_json() { plutil -convert json -o - "$1"; }  # plist_json <plist>: the plist as JSON

# install <configured data: yes|no>: run install.sh in a dry run and check the service files it writes.
install() {
  setup
  local project="$root/checkout" home="$root/home" name launcher expected units role unit plist
  mkdir -p "$project/deploy" "$home/.config/eignex-lab"
  for name in install.sh release.sh preflight.sh launchd.sh lab.env.example host-maintenance.sh public-address.sh lab-watchdog.sh; do
    cp -p "$deploy/$name" "$project/deploy/$name"
  done
  # An indented comment with a setting in it stays a comment.
  printf 'LAB_DOCKER=none\n\t  # LAB_COMMENTED=1\n' > "$home/.config/eignex-lab/lab.env"
  if [[ "$1" == yes ]]; then printf 'LAB_DATA="%s"\n' "$root/custom-data" >> "$home/.config/eignex-lab/lab.env"; fi
  printf '#!/bin/bash\nif [[ "$*" == *printJavaHome* ]]; then echo /test-jdk; else [[ "$*" == *"clean installDist"* ]] || exit 1; fi\n' \
    > "$project/gradlew"
  chmod 755 "$project/gradlew"
  launcher="$project/lab-app/build/install/eignex-lab/bin/eignex-lab"
  mkdir -p "$(dirname "$launcher")"
  printf '#!/bin/bash\nprintf "checked data: %%s\\n" "$LAB_DATA"\n' > "$launcher"
  chmod 755 "$launcher"
  without_lab HOME="$home" LAB_INSTALL_DRY_RUN=1 bash "$project/deploy/install.sh" > "$root/out" 2> "$root/err" ||
    { cat "$root/err" >&2; echo "  failed: install.sh" >&2; exit 1; }
  units="$(sed -n 's/^dry run: service files in //p' "$root/out")"
  check "names its service files" test -d "$units"
  if [[ "$1" == yes ]]; then expected="$root/custom-data"; else expected="$home/eignex-lab-data"; fi
  check "checks the host with its data" grep -qF "checked data: $expected" "$root/out"
  for role in api runner; do
    if [[ "$(uname -s)" == Darwin ]]; then
      plist="$units/com.eignex.lab.$role.plist"
      equal "$expected" "$(plist_json "$plist" | jq -r .EnvironmentVariables.LAB_DATA)" "$role LAB_DATA"
      equal 1 "$(grep -c '<key>LAB_DATA</key>' "$plist")" "$role sets LAB_DATA once"
      equal "$expected" "$(plist_json "$plist" | jq -r .WorkingDirectory)" "$role working directory"
      equal "[\"$launcher\",\"$role\"]" "$(plist_json "$plist" | jq -c '.ProgramArguments[-2:]')" "$role command"
    else
      unit="$units/eignex-lab-$role.service"
      check "$role LAB_DATA" grep -qF "Environment=\"LAB_DATA=$expected\"" "$unit"
      equal 1 "$(grep -c 'Environment="LAB_DATA=' "$unit")" "$role sets LAB_DATA once"
      check "$role working directory" grep -qF "WorkingDirectory=$expected" "$unit"
      check "$role command" grep -qF "ExecStart=$launcher $role" "$unit"
    fi
  done
  check "comments stay out of the services" test -z "$(grep -rl LAB_COMMENTED "$units")"
  if [[ "$(uname -s)" == Darwin ]]; then
    plist="$(plist_json "$units/com.eignex.lab.gradle-maintenance.plist")"
    equal 300 "$(jq .StartInterval <<< "$plist")" "maintenance interval"
    equal false "$(jq .KeepAlive <<< "$plist")" "maintenance is not kept alive"
    equal true "$(jq .RunAtLoad <<< "$plist")" "maintenance runs at load"
    check "maintenance runs an existing script" test -f "$(jq -r '.ProgramArguments[1]' <<< "$plist")"
    equal "$(jq -cn --arg script "$project/deploy/host-maintenance.sh" --arg data "$expected" \
      '["/bin/bash", $script, "--data", $data, "--quiet", "--cache-gib", "2", "--log-mib", "20"]')" \
      "$(jq -c .ProgramArguments <<< "$plist")" "maintenance command"
    plist="$(plist_json "$units/com.eignex.lab.watchdog.plist")"
    equal 60 "$(jq .StartInterval <<< "$plist")" "watchdog interval"
    equal false "$(jq .KeepAlive <<< "$plist")" "watchdog is not kept alive"
    equal true "$(jq .RunAtLoad <<< "$plist")" "watchdog runs at load"
    check "watchdog runs an existing script" test -f "$(jq -r '.ProgramArguments[1]' <<< "$plist")"
    equal "$(jq -cn --arg script "$project/deploy/lab-watchdog.sh" --arg data "$expected" \
      '["/bin/bash", $script, "--data", $data, "--quiet"]')" \
      "$(jq -c .ProgramArguments <<< "$plist")" "watchdog command"
    plist="$(plist_json "$units/com.eignex.lab.spotlight-off.plist")"
    equal "root" "$(jq -r .UserName <<< "$plist")" "spotlight guard runs as root"
    equal "/" "$(jq -r .WorkingDirectory <<< "$plist")" "spotlight guard working directory"
    equal 3600 "$(jq .StartInterval <<< "$plist")" "spotlight guard interval"
    equal false "$(jq .KeepAlive <<< "$plist")" "spotlight guard is not kept alive"
    equal true "$(jq .RunAtLoad <<< "$plist")" "spotlight guard runs at load"
    equal "$expected" "$(jq -r '.ProgramArguments[-1]' <<< "$plist")" "spotlight guard includes LAB_DATA"
  fi
  rm -rf "$units"
}

test_spotlight_guard_persists_disabled_state_after_drop() {
  setup
  mkdir -p "$root/bin" "$root/data"
  cat > "$root/bin/df" <<EOF
#!/bin/sh
case "\$2" in
  /) printf 'Filesystem 512-blocks Used Available Capacity Mounted on\n/dev/disk3s1s1 1 1 1 1%% /\n' ;;
  *) printf 'Filesystem 512-blocks Used Available Capacity Mounted on\n/dev/disk3s5 1 1 1 1%% /System/Volumes/Data\n' ;;
esac
EOF
  cat > "$root/bin/mdutil" <<EOF
#!/bin/sh
if [ "\$1" = "-s" ]; then
  printf '%s:\n\tIndexing enabled.\n' "\$2"
else
  printf '%s\n' "\$*" >> "$root/mdutil.calls"
fi
EOF
  chmod 755 "$root/bin/df" "$root/bin/mdutil"
  local guard
  guard="$(awk "/<<'SPOTLIGHT_GUARD'/ { on=1; next } on { if (/^SPOTLIGHT_GUARD\$/) exit; print }" "$deploy/install.sh")"
  PATH="$root/bin:/usr/bin:/bin" /bin/sh -c "$guard" spotlight-off / "$root/data" "$root/data"
  equal 0 "$?" "guard exits cleanly"
  equal $'-i off /\n-i off /System/Volumes/Data\n-X /System/Volumes/Data\n-i off /System/Volumes/Data\n-d /System/Volumes/Data' \
    "$(cat "$root/mdutil.calls")" "mdutil order persists disabled state after -X"
}

test_spotlight_guard_disables_fsevents_logging_on_external_archive_volume() {
  setup
  mkdir -p "$root/bin" "$root/archive-vol/jobs"
  cat > "$root/bin/df" <<EOF
#!/bin/sh
printf 'Filesystem 512-blocks Used Available Capacity Mounted on\n/dev/disk7s1 1 1 1 1%% %s\n' "$root/archive-vol"
EOF
  cat > "$root/bin/mdutil" <<EOF
#!/bin/sh
if [ "\$1" = "-s" ]; then
  printf '%s:\n\tIndexing and searching disabled.\n' "\$2"
fi
EOF
  chmod 755 "$root/bin/df" "$root/bin/mdutil"
  local guard
  guard="$(awk "/<<'SPOTLIGHT_GUARD'/ { on=1; next } on { if (/^SPOTLIGHT_GUARD\$/) exit; print }" "$deploy/install.sh")"
  PATH="$root/bin:/usr/bin:/bin" /bin/sh -c "$guard" spotlight-off "$root/archive-vol/jobs"
  equal 0 "$?" "guard exits cleanly"
  check "creates .fseventsd/no_log on external archive volume" test -f "$root/archive-vol/.fseventsd/no_log"
}

test_default_data_is_exported_to_host_check_and_services() { install no; }

test_explicit_data_is_preserved_without_duplicate_environment() { install yes; }

test_release_activation_retains_immutable_releases() {
  setup
  local project="$root/checkout" data="$root/data" index release
  check "creates a repository" git init -q "$project"
  check "commits" git -C "$project" -c user.name=Fixture -c user.email=fixture@example.com commit --allow-empty -qm "test: fixture"
  mkdir -p "$project/lab-app/build/install/eignex-lab/bin"
  printf fixture > "$project/lab-app/build/install/eignex-lab/bin/eignex-lab"
  chmod +x "$project/lab-app/build/install/eignex-lab/bin/eignex-lab"
  for index in 0 1 2 3; do
    mkdir -p "$data/releases/previous-$index"
    TZ=UTC touch -t "20000101000$index" "$data/releases/previous-$index"
  done
  ln -s previous-3 "$data/releases/current"
  # shellcheck source=/dev/null
  . "$deploy/release.sh"
  release="$(stage_release "$project" "$data")" || { echo "  failed: staging" >&2; exit 1; }
  equal previous-3 "$(readlink "$data/releases/current")" "staging keeps the previous release active"
  check "the staged launcher is a file" test -f "$release/bin/eignex-lab"
  check "activates the release" activate_release "$release"
  equal "${release##*/}" "$(readlink "$data/releases/current")" "current points at the staged release"
  for index in 0 1 2 3; do check "keeps previous-$index" test -d "$data/releases/previous-$index"; done
}

test_restart_without_running_services_succeeds_on_the_mac() {
  setup
  mkdir -p "$root/bin"
  printf '#!/bin/sh\necho Darwin\n' > "$root/bin/uname"
  printf '#!/bin/sh\nexit 1\n' > "$root/bin/pgrep"
  chmod 755 "$root/bin/uname" "$root/bin/pgrep"
  PATH="$root/bin:$PATH" bash -c 'set -e; . "$1"; restart_services' fixture "$deploy/release.sh" ||
    { echo "  failed: restart_services with nothing running" >&2; exit 1; }
}

run_tests "$@"
