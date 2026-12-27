#!/usr/bin/env bash
# Oracle Cloud Infrastructure (OCI) host identity bootstrap using a single-use, short-lived coordinator bootstrap token
# passed on stdin. Hands the Nomad client mTLS secret JSON to bootstrap.sh on stdin, never through argv, disk or logs.
#
# bootstrap-oci.sh WORKER_ENDPOINT NODE_CONFIG < BOOTSTRAP_TOKEN
#
# WORKER_ENDPOINT is e.g. https://lab.eignex.com/worker/v1. Needs curl and jq.
set -euo pipefail
[[ $# -eq 2 ]] || { echo "usage: bootstrap-oci.sh WORKER_ENDPOINT NODE_CONFIG < BOOTSTRAP_TOKEN" >&2; exit 2; }
endpoint="${1%/}" config="$2"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

token="$(tr -d '\r\n')"
[[ -n "$token" ]] || { echo "bootstrap-oci: missing bootstrap token on stdin" >&2; exit 1; }

instance="$(curl -fsS -m 3 -H 'Authorization: Bearer Oracle' "http://169.254.169.254/opc/v2/instance/id" | tr -d '[:space:]')"
[[ "$instance" =~ ^ocid1\.instance\.[a-z0-9]+\.[a-z0-9-]*\.[a-zA-Z0-9._-]+$ ]] ||
  { echo "bootstrap-oci: invalid OCI instance OCID" >&2; exit 1; }

# The single-use bearer token reaches curl through its config on stdin, never argv.
value="$(printf 'header = "Authorization: Bearer %s"\n' "$token" |
  curl -fsS -m 10 -X POST -K - "$endpoint/host-bootstrap")"
printf '%s' "$value" | "$here/bootstrap.sh" "$config" "oci/$instance"

# Best-effort scrub of cloud-init cached user-data (the one-time token is already consumed on the coordinator).
rm -f "${LAB_HOST_ROOT:-}/var/lib/cloud/instance/user-data.txt" "${LAB_HOST_ROOT:-}/var/lib/cloud/instance/user-data.txt.i" 2>/dev/null || true
