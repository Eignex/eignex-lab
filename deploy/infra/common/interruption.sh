#!/usr/bin/env bash
# Host-only interruption adapter. Drain through the client's RPC identity; no node-write ACL on workers.
#
# Every five seconds asks the provider's metadata service whether this Spot host is being reclaimed. When it is,
# writes the drain marker workers see through the read-only lab-status volume and stops the Nomad client, whose
# drain_on_shutdown gives the current iteration 60 seconds, then exits. Needs curl and jq. LAB_HOST_ROOT prefixes
# every host path (tests only).
set -uo pipefail
root="${LAB_HOST_ROOT:-}"
metadata=http://169.254.169.254

# interrupted <provider>: status 0 when the host is being reclaimed, 1 when not; anything else is printed as why the
# answer is unknown, with status 2.
interrupted() {
  local status
  case "$1" in
  gcp)
    status="$(curl -fsS -m 2 -H 'Metadata-Flavor: Google' "$metadata/computeMetadata/v1/instance/preempted")" ||
      { echo "metadata unavailable"; return 2; }
    status="${status#"${status%%[![:space:]]*}"}"
    status="$(printf '%s' "${status%"${status##*[![:space:]]}"}" | tr '[:upper:]' '[:lower:]')"
    [[ "$status" == true ]]
    ;;
  hetzner)
    # Hetzner Cloud does not preempt servers; confirm the metadata service responds and remain healthy (status 1).
    curl -fsS -m 2 "$metadata/hetzner/v1/metadata/instance-id" > /dev/null ||
      { echo "metadata unavailable"; return 2; }
    return 1
    ;;
  oci)
    # OCI IMDSv2 exposes instancePreemptionAction ~2 minutes before terminating a preemptible instance.
    status="$(curl -fsS -m 2 -H 'Authorization: Bearer Oracle' "$metadata/opc/v2/instance/")" ||
      { echo "metadata unavailable"; return 2; }
    jq -e 'type == "object"' <<< "$status" > /dev/null 2>&1 ||
      { echo "metadata unavailable"; return 2; }
    jq -e '(.instancePreemptionAction // null) != null' <<< "$status" > /dev/null 2>&1
    ;;
  *) echo "unknown infrastructure interruption adapter"; return 2 ;;
  esac
}

provider="$(jq -er .provider "$root/etc/eignex-lab/node.json")" || exit 1
while true; do
  reason="$(interrupted "$provider")"
  case $? in
  0)
    if touch "$root/run/eignex-lab/status/draining" &&
      # Nomad drain_on_shutdown disables scheduling immediately, then gives the current iteration 60s.
      timeout 90 systemctl stop nomad-client.service; then
      exit 0
    fi
    echo "interruption adapter held: drain failed"
    ;;
  2) echo "interruption adapter held: $reason" ;;
  esac
  sleep 5
done
