#!/usr/bin/env bash
# Tests of deploy/proxy/install-proxy.sh with sudo, dscl, caddy, launchctl and sleep stubbed: nothing is registered
# with launchd, and the daemon's plist lands in the scratch directory instead of /Library/LaunchDaemons.
# bash deploy/tests/test_install_proxy.sh [test name...]
# shellcheck disable=SC2016 # literal shell text for the stubs
set -uo pipefail
deploy="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# shellcheck source=/dev/null # the shared test harness, checked on its own
. "$deploy/tests/harness.sh"
label=com.eignex.lab.proxy

# setup: a scratch root with the lab user's home and stubs that log their calls to $root/calls.
setup() {
  root="$(mktemp -d)"
  root="$(cd "$root" && pwd -P)"
  home="$root/home"
  mkdir -p "$root/bin" "$root/daemons" "$home"
  # sudo: -u <user> runs the command as this user; install, which reload_daemon uses, copies into $root/daemons.
  printf '#!/bin/bash\nif [[ "$1" == -u ]]; then echo "sudo -u $2 $3" >> %q/calls; shift 2; fi\n%s\n%s\nexec "$@"\n' \
    "$root" 'if [[ "$1" == install ]]; then echo "install ${*:2:6}" >> '"$root"'/calls' \
    '  cp "${@: -2:1}" '"$root"'/daemons/; exit; fi' > "$root/bin/sudo"
  printf '#!/bin/bash\n[[ "$*" == ". -read /Users/lab NFSHomeDirectory" ]] || exit 1\necho "NFSHomeDirectory: %s"\n' \
    "$home" > "$root/bin/dscl"
  printf '#!/bin/bash\necho "caddy $*" >> %q/calls\n[[ ! -f %q/caddy-fails ]]\n' "$root" "$root" > "$root/bin/caddy"
  # launchctl: the job counts as loaded while $root/loaded exists.
  printf '#!/bin/bash\necho "launchctl $*" >> %q/calls\ncase "$1" in\n%s\n%s\n%s\nesac\n' "$root" \
    "print) [[ -f $root/loaded ]] || exit 113; printf '\\tstate = running\\n\\tpid = 42\\n' ;;" \
    "bootout) rm $root/loaded ;;" "bootstrap) touch $root/loaded ;;" > "$root/bin/launchctl"
  printf '#!/bin/bash\n' > "$root/bin/sleep"
  chmod 755 "$root"/bin/*
}

# install_proxy: run install-proxy.sh for lab.example.test and the user lab; its output goes to $root/out.
install_proxy() {
  env -u SUDO_USER PATH="$root/bin:$PATH" bash "$deploy/proxy/install-proxy.sh" lab.example.test lab \
    > "$root/out" 2>&1
}

# expected_plist: the daemon's plist, byte for byte.
expected_plist() {
  local dir="$home/eignex-lab-data/proxy"
  cat <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>EnvironmentVariables</key>
	<dict>
		<key>HOME</key>
		<string>$home</string>
		<key>XDG_CONFIG_HOME</key>
		<string>$dir/config</string>
		<key>XDG_DATA_HOME</key>
		<string>$dir/data</string>
	</dict>
	<key>KeepAlive</key>
	<true/>
	<key>Label</key>
	<string>$label</string>
	<key>ProgramArguments</key>
	<array>
		<string>$root/bin/caddy</string>
		<string>run</string>
		<string>--config</string>
		<string>$dir/Caddyfile</string>
		<string>--adapter</string>
		<string>caddyfile</string>
	</array>
	<key>RunAtLoad</key>
	<true/>
	<key>StandardErrorPath</key>
	<string>$home/eignex-lab-data/logs/proxy.log</string>
	<key>StandardOutPath</key>
	<string>$home/eignex-lab-data/logs/proxy.log</string>
	<key>ThrottleInterval</key>
	<integer>30</integer>
	<key>UserName</key>
	<string>lab</string>
	<key>WorkingDirectory</key>
	<string>$dir</string>
</dict>
</plist>
PLIST
}

test_fresh_install_writes_the_caddyfile_and_daemon_and_starts_it() {
  setup
  local dir="$home/eignex-lab-data/proxy"
  mkdir -p "$home/.config/eignex-lab"
  printf 'LAB_DATA=/elsewhere\nLAB_PORT="8500"\n' > "$home/.config/eignex-lab/lab.env"
  install_proxy || { cat "$root/out" >&2; echo "  failed: install-proxy.sh" >&2; exit 1; }
  check "creates the log directory" test -d "$home/eignex-lab-data/logs"
  check "serves the domain" grep -qxF 'lab.example.test {' "$dir/Caddyfile"
  check "forwards to LAB_PORT" grep -qxF $'\t\treverse_proxy 127.0.0.1:8500' "$dir/Caddyfile"
  check "forwards workers to the coordinator" grep -qxF $'\t\treverse_proxy 127.0.0.1:8091' "$dir/Caddyfile"
  equal "$(expected_plist)" "$(cat "$root/daemons/$label.plist")" "daemon plist"
  if [[ "$(uname -s)" == Darwin ]]; then check "plist lints" plutil -lint -s "$root/daemons/$label.plist"; fi
  equal "sudo -u lab mkdir
sudo -u lab tee
caddy validate --config $dir/Caddyfile --adapter caddyfile
launchctl print system/$label
install -m 644 -o root -g wheel
launchctl bootstrap system /Library/LaunchDaemons/$label.plist
launchctl print system/$label" "$(cat "$root/calls")" "calls"
  check "reports the running job" grep -qxF $'\tstate = running' "$root/out"
}

test_loaded_proxy_is_booted_out_and_defaults_to_the_lab_port() {
  setup
  touch "$root/loaded"
  install_proxy || { cat "$root/out" >&2; echo "  failed: install-proxy.sh" >&2; exit 1; }
  check "forwards to the default port" grep -qxF $'\t\treverse_proxy 127.0.0.1:8420' \
    "$home/eignex-lab-data/proxy/Caddyfile"
  equal "$(expected_plist)" "$(cat "$root/daemons/$label.plist")" "daemon plist"
  equal "launchctl print system/$label
launchctl bootout system/$label
launchctl print system/$label
install -m 644 -o root -g wheel
launchctl bootstrap system /Library/LaunchDaemons/$label.plist
launchctl print system/$label" "$(grep -v '^sudo -u\|^caddy' "$root/calls")" "calls"
}

test_invalid_caddyfile_leaves_the_daemon_alone() {
  setup
  touch "$root/caddy-fails"
  if install_proxy; then echo "  failed: an invalid Caddyfile passes" >&2; exit 1; fi
  check "installs no daemon" test ! -e "$root/daemons/$label.plist"
  check "calls no launchctl" test -z "$(grep '^launchctl\|^install' "$root/calls")"
}

run_tests "$@"
