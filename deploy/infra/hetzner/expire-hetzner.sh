#!/usr/bin/env bash
# Independent Hetzner Cloud server expiry watchdog (curl + jq, no JVM/SDK required).
# Deletes any eignex-managed=true server of --deployment whose eignex-lease-until label has expired
# (or is missing/implausibly far ahead) OR whose age exceeds --max-age-hours (default 6h).
#
# Usage:
#   HCLOUD_TOKEN=... bash deploy/infra/hetzner/expire-hetzner.sh --deployment ID [--pool POOL] [--max-age-hours 6]
#   bash deploy/infra/hetzner/expire-hetzner.sh --deployment ID --token-file FILE
set -euo pipefail

fail() { printf 'expire-hetzner: %s\n' "$*" >&2; exit 1; }

deployment=""
pool=""
max_age_hours=6
token_file=""
api_base="${HETZNER_API_BASE:-https://api.hetzner.cloud/v1}"
now_epoch="${HETZNER_NOW_EPOCH:-}"

while (($# > 0)); do
  case "$1" in
  --deployment) shift; (($# > 0)) || fail "--deployment requires a value"; deployment="$1" ;;
  --pool) shift; (($# > 0)) || fail "--pool requires a value"; pool="$1" ;;
  --max-age-hours) shift; (($# > 0)) || fail "--max-age-hours requires a value"; max_age_hours="$1" ;;
  --token-file) shift; (($# > 0)) || fail "--token-file requires a value"; token_file="$1" ;;
  *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ -n "$deployment" ]] || fail "usage: expire-hetzner.sh --deployment ID [--pool POOL] [--max-age-hours 6] [--token-file FILE]"
[[ "$deployment" =~ ^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$ ]] || fail "invalid deployment label"
if [[ -n "$pool" ]]; then
  [[ "$pool" =~ ^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$ ]] || fail "invalid pool label"
fi
[[ "$max_age_hours" =~ ^[1-9][0-9]*$ ]] || fail "--max-age-hours must be a positive integer"

if [[ -n "$token_file" ]]; then
  token="$(tr -d '\r\n' < "$token_file")"
else
  token="$(printf '%s' "${HCLOUD_TOKEN:-}" | tr -d '\r\n')"
fi
[[ -n "$token" ]] || fail "provide --token-file or HCLOUD_TOKEN"

max_age_seconds=$((max_age_hours * 3600))
# Match CapacityGrants.LEASE_SECONDS (1800) + CapacityWire.CLOCK_SKEW_MS / 1000 (5).
max_lease_ahead=1805

selector="eignex-managed=true,eignex-deployment=$deployment"
[[ -z "$pool" ]] || selector="$selector,eignex-pool=$pool"
encoded_selector="$(jq -rn --arg s "$selector" '$s|@uri')"

# Keep bearer token in curl config on stdin, never argv.
hcloud_call() {
  local method="$1" url="$2"
  printf 'header = "Authorization: Bearer %s"\n' "$token" |
    curl -fsS -m 15 -X "$method" -K - "$url"
}

# Collect all pages before issuing any DELETE so numbered pagination cannot shift and skip servers.
# Refresh the clock after each page fetch so a lease renewed during a slow API call is not mistaken for future skew.
checked=0
pending_ids=()
page=1
while true; do
  response="$(hcloud_call GET "${api_base%/}/servers?label_selector=${encoded_selector}&per_page=50&page=${page}")"
  page_now="${now_epoch:-$(date +%s)}"
  page_count="$(jq '.servers | length' <<< "$response")"
  checked=$((checked + page_count))
  while IFS= read -r id; do
    [[ -n "$id" ]] || continue
    pending_ids+=("$id")
  done < <(jq -r \
    --arg deployment "$deployment" \
    --arg pool "$pool" \
    --argjson now "$page_now" \
    --argjson max_age "$max_age_seconds" \
    --argjson max_ahead "$max_lease_ahead" '
    .servers[]
    | select((.labels["eignex-managed"] // "") == "true" and (.labels["eignex-deployment"] // "") == $deployment)
    | select($pool == "" or (.labels["eignex-pool"] // "") == $pool)
    | ((.labels["eignex-lease-until"] // "") | tonumber? // 0) as $until
    | (($now < $until) and ($until <= ($now + $max_ahead))) as $lease_valid
    | ((.created // "") | sub("\\.[0-9]+"; "") | sub("\\+00:00$"; "Z") | (try fromdateiso8601 catch null)) as $created
    | ($created != null and ($now - $created) >= $max_age) as $too_old
    | select(($lease_valid | not) or $too_old)
    | .id
  ' <<< "$response")
  next_page="$(jq -r '.meta.pagination.next_page // empty' <<< "$response")"
  [[ -n "$next_page" && "$next_page" -gt "$page" ]] || break
  page="$next_page"
done

deleted_ids=()
if ((${#pending_ids[@]} > 0)); then
  while IFS= read -r id; do
    [[ -n "$id" ]] || continue
    status="$(printf 'header = "Authorization: Bearer %s"\n' "$token" |
      curl -sS -m 15 -o /dev/null -w '%{http_code}' -X DELETE -K - "${api_base%/}/servers/${id}")"
    if [[ "$status" == 2* || "$status" == "404" ]]; then
      deleted_ids+=("$id")
    else
      fail "failed to delete Hetzner server $id (HTTP $status)"
    fi
  done < <(printf '%s\n' "${pending_ids[@]}" | awk '!seen[$0]++')
fi

if ((${#deleted_ids[@]} == 0)); then
  deleted_json='[]'
else
  deleted_json="$(printf '%s\n' "${deleted_ids[@]}" | jq -s '.')"
fi
jq -nc \
  --arg deployment "$deployment" \
  --arg pool "$pool" \
  --argjson checked "$checked" \
  --argjson deleted "$deleted_json" '
  {deployment: $deployment, checked: $checked, expired: ($deleted | length), deleted: $deleted}
  + (if $pool != "" then {pool: $pool} else {} end)
'
