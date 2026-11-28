#!/bin/bash
# Run with sudo on the lab Mac: serve https://<domain> from the Mac itself with Caddy, which gets and renews its own
# Let's Encrypt certificate and forwards to the lab's 127.0.0.1:$LAB_PORT (8420), and cloud workers' /worker/v1 calls to the
# coordinator's worker API on 127.0.0.1:8091. The home router forwards TCP 80 and 443 to the
# Mac and the domain's A record points at the home address; the lab's own password gate guards everything behind it.
#   sudo deploy/proxy/install-proxy.sh [domain] [user]     default lab.eignex.com; user defaults to the one running sudo
set -euo pipefail
domain="${1:-lab.eignex.com}"
user="${2:-${SUDO_USER:?run with sudo, or name the user}}"
here="$(cd "$(dirname "$0")/.." && pwd)"
# shellcheck disable=SC1091 # release.sh and launchd.sh are checked on their own
. "$here/release.sh"
# shellcheck disable=SC1091
. "$here/launchd.sh"
home="$(dscl . -read "/Users/$user" NFSHomeDirectory | awk '{print $2}')"
caddy="$(command -v caddy || echo /opt/homebrew/bin/caddy)"
[[ -x "$caddy" ]] || { echo "install Caddy first: brew install caddy"; exit 1; }
label=com.eignex.lab.proxy
dir="$home/eignex-lab-data/proxy"
# The API port: LAB_PORT from the user's lab.env, read as data rather than sourced as root.
# shellcheck disable=SC2034 # read by lab_port
LAB_PORT="$(sed -n 's/^LAB_PORT=["'\'']\{0,1\}\([0-9]*\).*/\1/p' "$home/.config/eignex-lab/lab.env" 2>/dev/null | tail -n 1 || true)"
port="$(lab_port)"
sudo -u "$user" mkdir -p "$dir" "$home/eignex-lab-data/logs"
sudo -u "$user" tee "$dir/Caddyfile" >/dev/null <<CADDY
$domain {
	encode gzip
	# Browsers then go straight to https, so a first http:// visit cannot be downgraded to read the Basic password.
	header Strict-Transport-Security "max-age=31536000"
	handle /worker/v1/* {
		reverse_proxy 127.0.0.1:8091
	}
	handle {
		reverse_proxy 127.0.0.1:$port
	}
}
CADDY
"$caddy" validate --config "$dir/Caddyfile" --adapter caddyfile >/dev/null
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
# macOS lets an ordinary user listen on 80 and 443, so Caddy runs as the lab's user and keeps its certificates in $dir.
printf 'HOME=%s\nXDG_DATA_HOME=%s\nXDG_CONFIG_HOME=%s\n' "$home" "$dir/data" "$dir/config" |
  launchd_plist "$label" "$user" "$dir" "$home/eignex-lab-data/logs/proxy.log" true "" \
    "$caddy" run --config "$dir/Caddyfile" --adapter caddyfile > "$stage/$label.plist"
reload_daemon "$label" "$stage/$label.plist"
sleep 3
launchctl print "system/$label" | grep -E '^\s*(state|pid) ='
