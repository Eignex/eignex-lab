#!/usr/bin/env bash
# Independent OCI Compute instance expiry watchdog (curl + jq + openssl, no JVM/SDK required).
# Terminates (with preserveBootVolume=false) any non-terminated eignex-managed=true instance of --deployment
# in --compartment whose eignex-lease-until freeform tag has expired (or is missing/implausibly far ahead)
# OR whose age exceeds --max-age-hours (default 6h).
#
# Usage:
#   OCI_TENANCY_OCID=... OCI_USER_OCID=... OCI_FINGERPRINT=... OCI_PRIVATE_KEY_FILE=... \
#     bash deploy/infra/oci/expire-oci.sh --deployment ID --compartment OCID --region REGION [--pool POOL] [--max-age-hours 6]
#   (OCI_PRIVATE_KEY_PEM may be passed instead of OCI_PRIVATE_KEY_FILE for CI secret environments.)
set -euo pipefail

fail() { printf 'expire-oci: %s\n' "$*" >&2; exit 1; }

deployment="${OCI_EXPIRY_DEPLOYMENT_ID:-}"
compartment="${OCI_COMPARTMENT_ID:-}"
region="${OCI_REGION:-}"
pool=""
max_age_hours=6
tenancy="${OCI_TENANCY_OCID:-}"
user="${OCI_USER_OCID:-}"
fingerprint="${OCI_FINGERPRINT:-}"
private_key_file="${OCI_PRIVATE_KEY_FILE:-}"
api_base="${OCI_API_BASE:-}"
now_epoch="${OCI_NOW_EPOCH:-}"

while (($# > 0)); do
  case "$1" in
  --deployment) shift; (($# > 0)) || fail "--deployment requires a value"; deployment="$1" ;;
  --compartment) shift; (($# > 0)) || fail "--compartment requires a value"; compartment="$1" ;;
  --region) shift; (($# > 0)) || fail "--region requires a value"; region="$1" ;;
  --pool) shift; (($# > 0)) || fail "--pool requires a value"; pool="$1" ;;
  --max-age-hours) shift; (($# > 0)) || fail "--max-age-hours requires a value"; max_age_hours="$1" ;;
  --tenancy) shift; (($# > 0)) || fail "--tenancy requires a value"; tenancy="$1" ;;
  --user) shift; (($# > 0)) || fail "--user requires a value"; user="$1" ;;
  --fingerprint) shift; (($# > 0)) || fail "--fingerprint requires a value"; fingerprint="$1" ;;
  --private-key-file) shift; (($# > 0)) || fail "--private-key-file requires a value"; private_key_file="$1" ;;
  *) fail "unknown option: $1" ;;
  esac
  shift
done

[[ -n "$deployment" && -n "$compartment" && -n "$region" ]] ||
  fail "usage: expire-oci.sh --deployment ID --compartment OCID --region REGION [--pool POOL] [--max-age-hours 6]"
[[ "$deployment" =~ ^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$ ]] || fail "invalid deployment tag"
if [[ -n "$pool" ]]; then
  [[ "$pool" =~ ^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$ ]] || fail "invalid pool tag"
fi
[[ "$compartment" =~ ^ocid1\.[a-z0-9]+\.[a-z0-9]+\.[a-z0-9-]*\.[a-zA-Z0-9._-]+$ ]] || fail "invalid compartment OCID"
[[ "$region" =~ ^[a-z0-9-]+$ ]] || fail "invalid region"
[[ "$max_age_hours" =~ ^[1-9][0-9]*$ ]] || fail "--max-age-hours must be a positive integer"
[[ -n "$tenancy" && -n "$user" && -n "$fingerprint" ]] ||
  fail "provide tenancy, user and fingerprint via flags or OCI_TENANCY_OCID / OCI_USER_OCID / OCI_FINGERPRINT"
[[ "$tenancy" =~ ^ocid1\.[a-z0-9]+\.[a-z0-9]+\.[a-z0-9-]*\.[a-zA-Z0-9._-]+$ ]] || fail "invalid tenancy OCID"
[[ "$user" =~ ^ocid1\.[a-z0-9]+\.[a-z0-9]+\.[a-z0-9-]*\.[a-zA-Z0-9._-]+$ ]] || fail "invalid user OCID"
[[ "$fingerprint" =~ ^[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){15}$ ]] || fail "invalid API key fingerprint"

tmp_dir="$(mktemp -d)"
chmod 700 "$tmp_dir"
trap 'rm -rf "$tmp_dir"' EXIT

if [[ -n "$private_key_file" ]]; then
  [[ -r "$private_key_file" ]] || fail "cannot read private key file"
  key_path="$private_key_file"
elif [[ -n "${OCI_PRIVATE_KEY_PEM:-}" ]]; then
  key_path="$tmp_dir/oci_api_key.pem"
  (umask 077 && printf '%s\n' "$OCI_PRIVATE_KEY_PEM" > "$key_path")
else
  fail "provide --private-key-file, OCI_PRIVATE_KEY_FILE, or OCI_PRIVATE_KEY_PEM"
fi

if [[ -z "$api_base" ]]; then
  api_base="https://iaas.${region}.oraclecloud.com/20160918"
fi
api_base="${api_base%/}"

# Extract host[:port] and base path for OCI HTTP Signature v1.
no_scheme="${api_base#*://}"
api_host="${no_scheme%%/*}"
if [[ "$no_scheme" == */* ]]; then
  base_path="/${no_scheme#*/}"
else
  base_path=""
fi
key_id="${tenancy}/${user}/${fingerprint}"

max_age_seconds=$((max_age_hours * 3600))
# Match CapacityGrants.LEASE_SECONDS (1800) + CapacityWire.CLOCK_SKEW_MS / 1000 (5).
max_lease_ahead=1805

uri_encode() {
  jq -rn --arg v "$1" '$v|@uri'
}

# Build signed curl config lines on stdout for GET or DELETE (no request body).
oci_sign_config() {
  local method="$1" target="$2" date_hdr signing_str sig auth_hdr escaped_auth
  date_hdr="$(LC_ALL=C date -u '+%a, %d %b %Y %H:%M:%S GMT')"
  signing_str="$(printf 'date: %s\n(request-target): %s %s\nhost: %s' \
    "$date_hdr" "$(printf '%s' "$method" | tr '[:upper:]' '[:lower:]')" "$target" "$api_host")"
  sig="$(printf '%s' "$signing_str" | openssl dgst -sha256 -sign "$key_path" | openssl base64 -A)" ||
    fail "failed to sign OCI request"
  auth_hdr="Signature version=\"1\",headers=\"date (request-target) host\",keyId=\"${key_id}\",algorithm=\"rsa-sha256\",signature=\"${sig}\""
  # curl -K treats unescaped double quotes inside a double-quoted value as closing the string.
  escaped_auth="${auth_hdr//\\/\\\\}"
  escaped_auth="${escaped_auth//\"/\\\"}"
  printf 'header = "Date: %s"\nheader = "Authorization: %s"\n' "$date_hdr" "$escaped_auth"
}

encoded_compartment="$(uri_encode "$compartment")"

# Collect all pages before issuing any DELETE so pagination cannot shift and skip instances.
# Refresh the clock after each page fetch so a lease renewed during a slow API call is not mistaken for future skew.
checked=0
pending_ids=()
seen_pages="|"
page=""
hdr_file="$tmp_dir/headers"

while true; do
  query="compartmentId=${encoded_compartment}&limit=100"
  if [[ -n "$page" ]]; then
    query="${query}&page=$(uri_encode "$page")"
  fi
  target="${base_path}/instances?${query}"
  : > "$hdr_file"
  response="$(oci_sign_config GET "$target" |
    curl -fsS -m 15 -D "$hdr_file" -X GET -K - "${api_base}/instances?${query}")"
  page_now="${now_epoch:-$(date +%s)}"

  page_checked="$(jq \
    --arg deployment "$deployment" \
    --arg pool "$pool" '
    [ .[]
      | select((.lifecycleState // "") != "TERMINATING" and (.lifecycleState // "") != "TERMINATED")
      | select((.freeformTags["eignex-managed"] // "") == "true" and (.freeformTags["eignex-deployment"] // "") == $deployment)
      | select($pool == "" or (.freeformTags["eignex-pool"] // "") == $pool)
    ] | length
  ' <<< "$response")"
  checked=$((checked + page_checked))

  while IFS= read -r id; do
    [[ -n "$id" ]] || continue
    pending_ids+=("$id")
  done < <(jq -r \
    --arg deployment "$deployment" \
    --arg pool "$pool" \
    --argjson now "$page_now" \
    --argjson max_age "$max_age_seconds" \
    --argjson max_ahead "$max_lease_ahead" '
    .[]
    | select((.lifecycleState // "") != "TERMINATING" and (.lifecycleState // "") != "TERMINATED")
    | select((.freeformTags["eignex-managed"] // "") == "true" and (.freeformTags["eignex-deployment"] // "") == $deployment)
    | select($pool == "" or (.freeformTags["eignex-pool"] // "") == $pool)
    | ((.freeformTags["eignex-lease-until"] // "") | tonumber? // 0) as $until
    | (($now < $until) and ($until <= ($now + $max_ahead))) as $lease_valid
    | ((.timeCreated // "") | sub("\\.[0-9]+"; "") | sub("\\+00:00$"; "Z") | (try fromdateiso8601 catch null)) as $created
    | ($created != null and ($now - $created) >= $max_age) as $too_old
    | select(($lease_valid | not) or $too_old)
    | .id
  ' <<< "$response")

  next_page="$(awk -F': *' 'tolower($1)=="opc-next-page" { gsub(/\r$/, "", $2); print $2; exit }' "$hdr_file")"
  if [[ -z "$next_page" || "$seen_pages" == *"|${next_page}|"* ]]; then
    break
  fi
  seen_pages="${seen_pages}${next_page}|"
  page="$next_page"
done

deleted_ids=()
if ((${#pending_ids[@]} > 0)); then
  while IFS= read -r id; do
    [[ -n "$id" ]] || continue
    [[ "$id" =~ ^ocid1\.instance\.[a-z0-9]+\.[a-z0-9-]*\.[a-zA-Z0-9._-]+$ ]] || fail "unexpected OCI instance OCID: $id"
    encoded_id="$(uri_encode "$id")"
    target="${base_path}/instances/${encoded_id}?preserveBootVolume=false"
    status="$(oci_sign_config DELETE "$target" |
      curl -sS -m 15 -o /dev/null -w '%{http_code}' -X DELETE -K - "${api_base}/instances/${encoded_id}?preserveBootVolume=false")"
    if [[ "$status" == 2* || "$status" == "404" ]]; then
      deleted_ids+=("$id")
    else
      fail "failed to terminate OCI instance $id (HTTP $status)"
    fi
  done < <(printf '%s\n' "${pending_ids[@]}" | awk '!seen[$0]++')
fi

if ((${#deleted_ids[@]} == 0)); then
  deleted_json='[]'
else
  deleted_json="$(printf '%s\n' "${deleted_ids[@]}" | jq -R . | jq -s '.')"
fi
jq -nc \
  --arg deployment "$deployment" \
  --arg pool "$pool" \
  --argjson checked "$checked" \
  --argjson deleted "$deleted_json" '
  {deployment: $deployment, checked: $checked, expired: ($deleted | length), deleted: $deleted}
  + (if $pool != "" then {pool: $pool} else {} end)
'
