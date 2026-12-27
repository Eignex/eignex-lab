#!/usr/bin/env bash
# Tests of the cloud worker host scripts: deploy/infra/common/{bootstrap,interruption}.sh and the provider wrapper
# gcp/bootstrap-gcp.sh, against stub host commands and a stub metadata service. Needs jq and GNU coreutils.
# bash deploy/infra/tests/test_host_scripts.sh [test name...]
# shellcheck disable=SC1091,SC2016,SC2154,SC2329 # sourced script and its values; literal shell text in stubs; tests called indirectly
set -uo pipefail
infra="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
. "$infra/common/bootstrap.sh"

# shellcheck source=/dev/null # the shared test harness, checked on its own
. "$infra/../tests/harness.sh"
refuses() {  # refuses <reason> <command...>: the command fails and says why
  local reason="$1"
  shift
  if "$@" > "$root/out" 2> "$root/err"; then echo "  failed: accepted, expected: $reason" >&2; exit 1; fi
  grep -qF "$reason" "$root/err" || { printf '  failed: expected %s, said: %s\n' "$reason" "$(cat "$root/err")" >&2; exit 1; }
}

secret='{"ca": "-----BEGIN CERTIFICATE-----", "certificate": "-----BEGIN CERTIFICATE-----",
  "privateKey": "-----BEGIN PRIVATE KEY-----"}'
probe=$'detected=1\narch=x86_64\nfeatures=avx avx2 \nmodel=CPU'
setup() {
  [[ -z "${root:-}" ]] || rm -rf "$root"
  root="$(mktemp -d)"
  root="$(cd "$root" && pwd -P)"
  jq -n '{architecture: "x86_64", minimumFeatures: ["avx2"], vcpus: 16, memoryMiB: 65536,
    servers: ["100.64.0.10:4647"], pool: "general", nodeClass: "general", datacenter: "lab",
    workerImage: ("registry/worker@sha256:" + ("a" * 64))}' > "$root/config.json"
}
edit() {  # edit <file> <jq filter>
  jq "$2" "$1" > "$1.new" && mv "$1.new" "$1"
}
render() {  # render [instance] [probe] [cpus] [memory] [secret]
  printf '%s' "${5:-$secret}" | bootstrap_render "$root/config.json" "${1:-i-instance}" "${2:-$probe}" "${3:-16}" "${4:-64000}"
}

test_draining_tls_and_cloud_identity_are_host_only() {
  setup
  check "renders" render > "$root/agent.json"
  equal "$(jq -S . <<'EOF'
{"data_dir": "/var/lib/nomad", "datacenter": "lab", "bind_addr": "0.0.0.0", "name": "general-i-instance",
 "leave_on_terminate": true, "acl": {"enabled": true},
 "tls": {"http": true, "rpc": true, "verify_server_hostname": true, "verify_https_client": true,
   "ca_file": "/etc/eignex-lab/ca.pem", "cert_file": "/etc/eignex-lab/client.pem",
   "key_file": "/etc/eignex-lab/client-key.pem"},
 "client": {"enabled": true, "servers": ["100.64.0.10:4647"], "node_class": "general",
   "meta": {"lab_capacity_id": "i-instance", "lab_pool": "general", "lab_cpu_model": "CPU", "lab_cpu_family": ""},
   "reserved": {"cpu": 2000, "memory": 1024},
   "host_volume": {"lab-status": {"path": "/run/eignex-lab/status", "read_only": true}},
   "drain_on_shutdown": {"deadline": "60s", "force": false, "ignore_system_jobs": false}},
 "consul": {"auto_advertise": false, "server_auto_join": false, "client_auto_join": false},
 "plugin": [{"raw_exec": {"config": [{"enabled": false}]}},
   {"docker": {"config": [{"allow_privileged": false, "volumes": {"enabled": false}}]}}]}
EOF
)" "$(jq -S . "$root/agent.json")" "the Nomad client configuration"
  check "carries no token" test -z "$(grep -i token "$root/agent.json")"
  check "carries no key material" test -z "$(grep -- '-----BEGIN' "$root/agent.json")"
  equal "10.1.2.3 1500" "$(edit "$root/config.json" '.reservedMHz = 1500'
    render i-instance "$probe" 16 64000 "$(jq '.bindAddress = "10.1.2.3"' <<< "$secret")" |
    jq -r '"\(.bind_addr) \(.client.reserved.cpu)"')" "explicit bind address and reserve"
  equal "general-instance-7" "$(render projects/p/zones/z/instances/instance-7 | jq -r .name)" "name from a GCP path"
  equal "projects/p/zones/z/instances/instance-7" \
    "$(render projects/p/zones/z/instances/instance-7 | jq -r .client.meta.lab_capacity_id)" "full capacity id"
  local oci_id="oci/ocid1.instance.oc1.eu-frankfurt-1.antheljrq4mtfwqctapkicdnnhrwpgp3g2jenaozndrtvsbofypbynazhbfa"
  equal "general-ynazhbfa" "$(render "$oci_id" | jq -r .name)" "short Nomad name from an OCI OCID"
  equal "$oci_id" "$(render "$oci_id" | jq -r .client.meta.lab_capacity_id)" "full OCI capacity id preserved"
}

test_capacity_id_meta_is_the_shared_wire_format() {
  equal "$(jq -r .capacityIdMeta "$infra/../capacity-wire.json")" "$capacity_id_meta" "capacity id meta"
}

test_incompatible_hardware_and_mutable_images_never_enable_scheduling() {
  setup
  refuses "capability detection mismatch" render i-instance "${probe/detected=1/detected=0}"
  refuses "capability detection mismatch" render i-instance "${probe/detected=1/}"
  refuses "SIMD capability mismatch" render i-instance "${probe/features=avx avx2/features=avx}"
  refuses "differs from the homogeneous pool" render i-instance "$probe" 8
  refuses "differs from the homogeneous pool" render i-instance "$probe" 16 32000
  render i-instance "$probe" 16 62260 > /dev/null || { echo "  failed: refused 95% of the memory" >&2; exit 1; }
  refuses "differs from the homogeneous pool" render i-instance "$probe" 16 62259
  edit "$root/config.json" '.workerImage = "worker:latest"'
  refuses "immutable worker image required" render
  edit "$root/config.json" '.workerImage = "registry/worker@sha256:\("a" * 64)\nother"'
  refuses "immutable worker image required" render
  setup
  edit "$root/config.json" '.servers = []'
  refuses "explicit servers" render
  setup
  refuses "mutual TLS material required" render i-instance "$probe" 16 64000 "$(jq 'del(.privateKey)' <<< "$secret")"
  refuses "mutual TLS material required" render i-instance "$probe" 16 64000 "$(jq '.ca = "ca"' <<< "$secret")"
  refuses "mutual TLS material required" render i-instance "$probe" 16 64000 '[]'
  if printf '' | bootstrap_render "$root/config.json" i-instance "$probe" 16 64000 > "$root/out" 2>&1; then
    echo "  failed: rendered without a secret" >&2; exit 1
  fi
}

test_a_declared_cpu_family_admits_only_hosts_reporting_it() {
  setup
  local graviton=$'detected=1\narch=aarch64\nfeatures=asimd sve\nmodel=\nfamily=graviton3'
  edit "$root/config.json" '.architecture = "arm64" | .minimumFeatures = ["asimd", "sve"]'
  equal graviton3 "$(render i-arm "$graviton" | jq -r .client.meta.lab_cpu_family)" "each node's own family without a declaration"
  edit "$root/config.json" '.cpuFamily = null'
  render i-arm "${graviton/graviton3/graviton4}" > /dev/null || { echo "  failed: a null family declared one" >&2; exit 1; }
  edit "$root/config.json" '.cpuFamily = "graviton3"'
  equal graviton3 "$(render i-arm "$graviton" | jq -r .client.meta.lab_cpu_family)" "family meta"
  refuses "worker CPU family is not the declared pool family cpu:graviton3" render i-arm "${graviton/graviton3/graviton4}"
  refuses "worker CPU family is not the declared pool family cpu:graviton3" render i-arm "${graviton/family=graviton3/family=}"
  # An older probe reports no family: a pool that declares one cannot admit it.
  refuses "worker CPU family is not the declared pool family cpu:graviton3" render i-arm "${graviton/$'\nfamily=graviton3'/}"
}

test_linux_arm64_alias_retains_hardware_validation() {
  setup
  edit "$root/config.json" '.architecture = "arm64" | .minimumFeatures = ["asimd", "sve2"]'
  local arm=$'detected=1\narch=aarch64\nfeatures=asimd sve sve2\nmodel=CPU'
  equal general "$(render i-arm "$arm" | jq -r .client.node_class)" "node class"
  refuses "capability detection mismatch" render i-arm "${arm/aarch64/x86_64}"
  refuses "SIMD capability mismatch" render i-arm "${arm/ sve2/}"
}

# host: a root for LAB_HOST_ROOT with stub host commands on $root/bin that log to $root/calls.
host() {
  setup
  mkdir -p "$root/host/opt/eignex-lab" "$root/host/usr/local/bin" "$root/host/proc" "$root/host/etc" \
    "$root/host/run" "$root/bin"
  printf 'MemTotal:       65536000 kB\n' > "$root/host/proc/meminfo"
  printf 'printf "%%s\\n" detected=1 arch=x86_64 "features=avx avx2" model=CPU\n' \
    > "$root/host/opt/eignex-lab/node-capabilities.sh"
  edit "$root/config.json" ".vcpus = $(getconf _NPROCESSORS_ONLN)"
  local name
  for name in docker iptables systemctl "../host/usr/local/bin/nomad"; do
    printf '#!/usr/bin/env bash\necho "%s $*" >> "%s/calls"\n' "${name##*/}" "$root" > "$root/bin/$name"
    chmod +x "$root/bin/$name"
  done
  # The DOCKER-USER rules are not there yet.
  printf '#!/usr/bin/env bash\necho "iptables $*" >> "%s/calls"\n[[ "$1" != -C ]]\n' "$root" > "$root/bin/iptables"
  printf '#!/usr/bin/env bash\nprintf "%%s|" "$@" > "%s/joined"\n' "$root" > "$root/join"
  chmod +x "$root/join" "$root/bin/iptables"
}
install_host() {  # install_host [secret]: bootstrap.sh on the stub host
  printf '%s' "${1:-$secret}" | env LAB_HOST_ROOT="$root/host" PATH="$root/bin:$PATH" \
    bash "$infra/common/bootstrap.sh" "$root/config.json" i-instance
}

test_install_writes_private_identity_blocks_metadata_and_starts_services() {
  host
  mkdir -p "$root/host/run/eignex-lab/status"
  : > "$root/host/run/eignex-lab/status/draining"
  check "installs" install_host "$(jq --arg join "$root/join" '.networkCommand = [$join, "a b", "c"]' <<< "$secret")"
  local etc="$root/host/etc/eignex-lab" name
  equal 700 "$(stat -c %a "$etc")" "private directory"
  for name in ca.pem client.pem client-key.pem client.json; do
    equal 600 "$(stat -c %a "$etc/$name")" "private $name"
  done
  equal "-----BEGIN PRIVATE KEY-----" "$(cat "$etc/client-key.pem")" "key bytes"
  equal 27 "$(wc -c < "$etc/client-key.pem")" "key written without a newline"
  equal "i-instance" "$(jq -r .client.meta.lab_capacity_id "$etc/client.json")" "client configuration"
  equal "a b|c|" "$(cat "$root/joined")" "network join arguments"
  equal 755 "$(stat -c %a "$root/host/run/eignex-lab/status")" "status directory"
  check "clears stale draining marker on boot" test ! -e "$root/host/run/eignex-lab/status/draining"
  equal "nomad version
docker image inspect registry/worker@sha256:$(printf 'a%.0s' {1..64})
iptables -C DOCKER-USER -d 169.254.169.254/32 -p tcp --dport 80 -j REJECT
iptables -I DOCKER-USER 1 -d 169.254.169.254/32 -p tcp --dport 80 -j REJECT
iptables -C DOCKER-USER -d 169.254.169.254/32 -p tcp --dport 443 -j REJECT
iptables -I DOCKER-USER 1 -d 169.254.169.254/32 -p tcp --dport 443 -j REJECT
systemctl enable --now nomad-client.service lab-interruption.service lab-lifetime.timer" "$(cat "$root/calls")" "host calls"
}

test_install_refuses_before_writing_or_starting_anything() {
  host
  edit "$root/config.json" '.vcpus = 1000'
  refuses "differs from the homogeneous pool" install_host
  check "writes nothing" test ! -e "$root/host/etc/eignex-lab"
  check "starts nothing" test ! -e "$root/calls"
  host
  refuses "explicit trusted executable argv" install_host "$(jq '.networkCommand = ["relative"]' <<< "$secret")"
  check "starts nothing" test -z "$(grep systemctl "$root/calls")"
  host
  refuses "explicit trusted executable argv" install_host "$(jq '.networkCommand = "/bin/true"' <<< "$secret")"
  host
  check "skips an empty network join" install_host "$(jq '.networkCommand = []' <<< "$secret")"
}

# metadata_stub <script>: a curl on $root/bin that logs its argv and stdin config, then runs <script> with $url set.
metadata_stub() {
  mkdir -p "$root/bin"
  { printf '#!/usr/bin/env bash\nroot=%q\n' "$root"
    printf '%s\n' 'url="${*: -1}"; printf "%s\n" "$*" >> "$root/argv"' \
      'for a in "$@"; do [[ "$a" != -K ]] || { cat >> "$root/config"; break; }; done'
    printf '%s\n' "$1"; } > "$root/bin/curl"
  printf '#!/usr/bin/env bash\necho "systemctl $*" >> %q/calls\n' "$root" > "$root/bin/systemctl"
  printf '#!/usr/bin/env bash\necho "sleep $*" >> %q/calls\n' "$root" > "$root/bin/sleep"
  chmod +x "$root/bin/curl" "$root/bin/systemctl" "$root/bin/sleep"
}
interruption() {  # interruption <provider>
  mkdir -p "$root/host/etc/eignex-lab" "$root/host/run/eignex-lab/status"
  jq -n --arg provider "$1" '{provider: $provider}' > "$root/host/etc/eignex-lab/node.json"
  env LAB_HOST_ROOT="$root/host" PATH="$root/bin:$PATH" timeout 10 bash "$infra/common/interruption.sh"
}

test_unanswered_metadata_holds_and_gcp_preemption_drains() {
  setup
  metadata_stub 'n=$(cat "$root/polls" 2>/dev/null || echo 0); echo $((n + 1)) > "$root/polls"
    case "$n" in 0) exit 7 ;; 1) printf "FALSE" ;; *) printf " TRUE\n" ;; esac'
  interruption gcp > "$root/out"
  check "drains" test -f "$root/host/run/eignex-lab/status/draining"
  equal "interruption adapter held: metadata unavailable" "$(cat "$root/out")" "held once"
  check "asks GCP metadata" grep -q 'Metadata-Flavor: Google .*/computeMetadata/v1/instance/preempted' "$root/argv"
  setup
  metadata_stub 'echo token'
  check "fails without a node configuration" test ! -e "$root/host/etc/eignex-lab/node.json"
  if env LAB_HOST_ROOT="$root/host" PATH="$root/bin:$PATH" timeout 10 bash "$infra/common/interruption.sh" 2> /dev/null; then
    echo "  failed: ran without a node configuration" >&2; exit 1
  fi
  metadata_stub 'exit 0'
  mkdir -p "$root/host/etc/eignex-lab"
  echo '{"provider": "other"}' > "$root/host/etc/eignex-lab/node.json"
  # A stub sleep that ends the loop after the first held poll.
  printf '#!/usr/bin/env bash\nkill "$PPID"\n' > "$root/bin/sleep"
  { env LAB_HOST_ROOT="$root/host" PATH="$root/bin:$PATH" timeout 10 bash "$infra/common/interruption.sh" > "$root/out"; } \
    2> /dev/null
  equal "interruption adapter held: unknown infrastructure interruption adapter" "$(cat "$root/out")" "unknown provider"
}

# wrapper <provider dir> <script>: the provider wrapper installed beside a stub bootstrap.sh that records its input.
wrapper() {
  mkdir -p "$root/opt"
  cp "$infra/$1/$2" "$root/opt/"
  printf '#!/usr/bin/env bash\ncat > %q/stdin\nprintf "%%s\\n" "$@" > %q/args\n' "$root" "$root" > "$root/opt/bootstrap.sh"
  chmod +x "$root/opt/bootstrap.sh"
}

test_gcp_secret_reaches_bootstrap_on_stdin_with_metadata_credentials() {
  setup
  wrapper gcp bootstrap-gcp.sh
  printf '%s' "$secret" > "$root/secret"
  metadata_stub 'case "$url" in
    */project/project-id) printf lab-project ;;
    */instance/zone) printf projects/123/zones/europe-north1-a ;;
    */instance/name) printf worker-7 ;;
    */service-accounts/default/token) echo "{\"access_token\": \"BEARER\"}" ;;
    https://secretmanager.googleapis.com/v1/projects/p/secrets/s/versions/latest:access)
      jq -n --arg data "$(base64 -w0 < "$root/secret")" "{payload: {data: \$data}}" ;;
    *) exit 22 ;;
    esac'
  check "bootstraps" env PATH="$root/bin:$PATH" "$root/opt/bootstrap-gcp.sh" projects/p/secrets/s /etc/node.json
  equal "$secret" "$(cat "$root/stdin")" "secret on stdin"
  equal $'/etc/node.json\nprojects/lab-project/zones/europe-north1-a/instances/worker-7' "$(cat "$root/args")" \
    "configuration and instance"
  check "keeps the token out of argv" test -z "$(grep BEARER "$root/argv")"
  check "passes the token as config" grep -qx 'header = "Authorization: Bearer BEARER"' "$root/config"
}

test_hetzner_secret_reaches_bootstrap_on_stdin_with_one_time_token() {
  setup
  wrapper hetzner bootstrap-hetzner.sh
  printf '%s' "$secret" > "$root/secret"
  mkdir -p "$root/host/var/lib/cloud/instance"
  printf 'cached-userdata' > "$root/host/var/lib/cloud/instance/user-data.txt"
  metadata_stub 'case "$url" in
    http://169.254.169.254/hetzner/v1/metadata/instance-id) printf "1234567\n" ;;
    https://lab.eignex.com/worker/v1/host-bootstrap) cat "$root/secret" ;;
    *) exit 22 ;;
    esac'
  check "bootstraps" bash -c 'printf "ONE-TIME-SECRET-TOKEN\n" | env LAB_HOST_ROOT="$1" PATH="$2:$PATH" "$3" https://lab.eignex.com/worker/v1 /etc/node.json' \
    _ "$root/host" "$root/bin" "$root/opt/bootstrap-hetzner.sh"
  equal "$secret" "$(cat "$root/stdin")" "secret on stdin"
  equal $'/etc/node.json\nhetzner/1234567' "$(cat "$root/args")" "configuration and Hetzner instance id"
  check "keeps the one-time token out of argv" test -z "$(grep ONE-TIME-SECRET-TOKEN "$root/argv")"
  check "passes the one-time token as curl config" grep -qx 'header = "Authorization: Bearer ONE-TIME-SECRET-TOKEN"' "$root/config"
  check "scrubs cached cloud-init user-data" test ! -e "$root/host/var/lib/cloud/instance/user-data.txt"

  # Refuses when the coordinator rejects the token.
  setup
  wrapper hetzner bootstrap-hetzner.sh
  metadata_stub 'case "$url" in
    http://169.254.169.254/hetzner/v1/metadata/instance-id) printf "1234567\n" ;;
    */host-bootstrap) exit 22 ;;
    *) exit 22 ;;
    esac'
  if printf 'USED-TOKEN\n' | env PATH="$root/bin:$PATH" "$root/opt/bootstrap-hetzner.sh" https://lab.eignex.com/worker/v1 /etc/node.json 2> /dev/null; then
    echo "  failed: bootstrapped after rejected token" >&2; exit 1
  fi
  check "never bootstraps without secret" test ! -e "$root/stdin"
}

test_hetzner_interruption_adapter_stays_quiet_and_independent_expiry_deletes_unrenewed_servers() {
  setup
  metadata_stub 'case "$url" in
    http://169.254.169.254/hetzner/v1/metadata/instance-id) printf "77\n" ;;
    *) exit 22 ;;
    esac'
  printf '#!/usr/bin/env bash\nkill "$PPID"\n' > "$root/bin/sleep"
  chmod +x "$root/bin/sleep"
  { interruption hetzner > "$root/out"; } 2> /dev/null || true
  equal "" "$(cat "$root/out")" "hetzner interruption loop emits no errors"
  check "does not drain healthy hetzner server" test ! -e "$root/host/run/eignex-lab/status/draining"

  # Independent expiry watchdog deletes expired and over-age servers, keeps fresh ones.
  setup
  # 2026-12-21T08:00:00Z = 1797840000
  local now=1797840000
  local fresh_created="2026-12-21T07:00:00Z"
  local old_created="2026-12-21T00:00:00Z"
  metadata_stub 'case "$url" in
    *"/servers?label_selector="*)
      cat <<JSON
{"servers": [
  {"id": 10, "created": "'"$fresh_created"'", "labels": {"eignex-managed": "true", "eignex-deployment": "lab-prod", "eignex-pool": "hetzner-cx43", "eignex-lease-until": "'"$((now + 900))"'"}},
  {"id": 11, "created": "'"$fresh_created"'", "labels": {"eignex-managed": "true", "eignex-deployment": "lab-prod", "eignex-pool": "hetzner-cx43", "eignex-lease-until": "'"$((now - 10))"'"}},
  {"id": 12, "created": "'"$old_created"'", "labels": {"eignex-managed": "true", "eignex-deployment": "lab-prod", "eignex-pool": "hetzner-cx43", "eignex-lease-until": "'"$((now + 900))"'"}}
], "meta": {"pagination": {"page": 1, "next_page": null}}}
JSON
      ;;
    *"/servers/11"|*"/servers/12") printf "200" ;;
    *) exit 22 ;;
    esac'
  local summary
  summary="$(env PATH="$root/bin:$PATH" HCLOUD_TOKEN=HCLOUD-SECRET HETZNER_NOW_EPOCH="$now" \
    bash "$infra/hetzner/expire-hetzner.sh" --deployment lab-prod)"
  equal '{"deployment":"lab-prod","checked":3,"expired":2,"deleted":[11,12]}' "$summary" "expired summary"
  check "keeps HCLOUD_TOKEN out of argv" test -z "$(grep HCLOUD-SECRET "$root/argv")"
  check "passes HCLOUD_TOKEN via curl config" grep -qx 'header = "Authorization: Bearer HCLOUD-SECRET"' "$root/config"

  # Multi-page inventory completes all GETs before any DELETE, and refreshes clock after each page fetch.
  setup
  mkdir -p "$root/bin"
  cat > "$root/bin/date" <<'DATE'
#!/usr/bin/env bash
c=$(cat "${ROOT_DIR}/date_calls" 2>/dev/null || echo 0)
c=$((c + 1))
echo "$c" > "${ROOT_DIR}/date_calls"
# Simulate clock advancing 10s by the time page 1 finishes (lease renewed during the slow fetch).
echo $((1797840000 + c * 10))
DATE
  sed -i "s|\${ROOT_DIR}|$root|g" "$root/bin/date"
  chmod +x "$root/bin/date"
  metadata_stub 'case "$url" in
    *"page=1"*)
      echo "GET-1" >> "$root/order"
      # Lease is 1797840010 + 1800 = 1797841810, valid at post-fetch clock 1797840010 (would fail at pre-fetch 1797840000).
      cat <<JSON
{"servers": [
  {"id": 20, "created": "2026-12-21T07:59:00Z", "labels": {"eignex-managed": "true", "eignex-deployment": "lab-prod", "eignex-pool": "hetzner-cx43", "eignex-lease-until": "1797841810"}},
  {"id": 21, "created": "2026-12-21T07:00:00Z", "labels": {"eignex-managed": "true", "eignex-deployment": "lab-prod", "eignex-pool": "hetzner-cx43", "eignex-lease-until": "1797839000"}}
], "meta": {"pagination": {"page": 1, "next_page": 2}}}
JSON
      ;;
    *"page=2"*)
      echo "GET-2" >> "$root/order"
      cat <<JSON
{"servers": [
  {"id": 22, "created": "2026-12-21T07:00:00Z", "labels": {"eignex-managed": "true", "eignex-deployment": "lab-prod", "eignex-pool": "hetzner-cx43", "eignex-lease-until": "1797839000"}}
], "meta": {"pagination": {"page": 2, "next_page": null}}}
JSON
      ;;
    *"/servers/21") echo "DELETE-21" >> "$root/order"; printf "200" ;;
    *"/servers/22") echo "DELETE-22" >> "$root/order"; printf "200" ;;
    *) exit 22 ;;
    esac'
  summary="$(env PATH="$root/bin:$PATH" HCLOUD_TOKEN=HCLOUD-SECRET \
    bash "$infra/hetzner/expire-hetzner.sh" --deployment lab-prod)"
  equal '{"deployment":"lab-prod","checked":3,"expired":2,"deleted":[21,22]}' "$summary" "paginated expiry summary"
  equal $'GET-1\nGET-2\nDELETE-21\nDELETE-22' "$(cat "$root/order")" "all pages fetched before any delete"
}

test_oci_secret_reaches_bootstrap_on_stdin_with_one_time_token() {
  setup
  wrapper oci bootstrap-oci.sh
  printf '%s' "$secret" > "$root/secret"
  mkdir -p "$root/host/var/lib/cloud/instance"
  printf 'cached-userdata' > "$root/host/var/lib/cloud/instance/user-data.txt"
  local ocid="ocid1.instance.oc1.eu-frankfurt-1.aaaaaaaworker1"
  metadata_stub 'case "$url" in
    http://169.254.169.254/opc/v2/instance/id) printf "%s\n" "'"$ocid"'" ;;
    https://lab.eignex.com/worker/v1/host-bootstrap) cat "$root/secret" ;;
    *) exit 22 ;;
    esac'
  check "bootstraps" bash -c 'printf "OCI-ONE-TIME-TOKEN\n" | env LAB_HOST_ROOT="$1" PATH="$2:$PATH" "$3" https://lab.eignex.com/worker/v1 /etc/node.json' \
    _ "$root/host" "$root/bin" "$root/opt/bootstrap-oci.sh"
  equal "$secret" "$(cat "$root/stdin")" "secret on stdin"
  equal $'/etc/node.json\noci/'"$ocid" "$(cat "$root/args")" "configuration and OCI instance OCID"
  check "uses IMDSv2 header" grep -q 'Authorization: Bearer Oracle' "$root/argv"
  check "keeps the one-time token out of argv" test -z "$(grep OCI-ONE-TIME-TOKEN "$root/argv")"
  check "passes the one-time token as curl config" grep -qx 'header = "Authorization: Bearer OCI-ONE-TIME-TOKEN"' "$root/config"
  check "scrubs cached cloud-init user-data" test ! -e "$root/host/var/lib/cloud/instance/user-data.txt"
}

test_oci_interruption_adapter_drains_on_preemption_and_independent_expiry_terminates_unrenewed() {
  setup
  metadata_stub 'n=$(cat "$root/polls" 2>/dev/null || echo 0); echo $((n + 1)) > "$root/polls"
    case "$n" in
      0) exit 7 ;;
      1) printf "{\"id\":\"ocid1.instance.oc1.eu-frankfurt-1.aaa\"}" ;;
      *) printf "{\"id\":\"ocid1.instance.oc1.eu-frankfurt-1.aaa\",\"instancePreemptionAction\":{\"type\":\"TERMINATE\"}}" ;;
    esac'
  interruption oci > "$root/out"
  check "drains on OCI preemption" test -f "$root/host/run/eignex-lab/status/draining"
  equal "interruption adapter held: metadata unavailable" "$(cat "$root/out")" "held once on OCI metadata miss"
  check "asks OCI IMDSv2" grep -q 'Authorization: Bearer Oracle .*/opc/v2/instance/' "$root/argv"

  # Independent OCI expiry watchdog signs requests, paginates opc-next-page before DELETE, and sets preserveBootVolume=false.
  setup
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$root/oci.pem" 2>/dev/null
  local now=1797840000
  local comp="ocid1.compartment.oc1..aaaaaaacomp"
  local ten="ocid1.tenancy.oc1..aaaaaaaten"
  local usr="ocid1.user.oc1..aaaaaaausr"
  local fp="aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"
  local i1="ocid1.instance.oc1.eu-frankfurt-1.aaaaaaa1"
  local i2="ocid1.instance.oc1.eu-frankfurt-1.aaaaaaa2"
  local i3="ocid1.instance.oc1.eu-frankfurt-1.aaaaaaa3"
  local i4="ocid1.instance.oc1.eu-frankfurt-1.aaaaaaa4"
  metadata_stub 'hdr=""; prev=""
    for a in "$@"; do
      if [[ "$prev" == -D ]]; then hdr="$a"; break; fi
      prev="$a"
    done
    case "$url" in
      *"/instances?compartmentId="*"&page=p2")
        echo "GET-2" >> "$root/order"
        cat <<JSON
[
  {"id":"'"$i3"'","lifecycleState":"RUNNING","timeCreated":"2026-12-21T00:00:00Z","freeformTags":{"eignex-managed":"true","eignex-deployment":"lab-prod","eignex-pool":"oci-e4","eignex-lease-until":"'"$((now + 900))"'"}},
  {"id":"'"$i4"'","lifecycleState":"TERMINATED","timeCreated":"2026-12-21T00:00:00Z","freeformTags":{"eignex-managed":"true","eignex-deployment":"lab-prod","eignex-pool":"oci-e4","eignex-lease-until":"0"}}
]
JSON
        ;;
      *"/instances?compartmentId="*)
        echo "GET-1" >> "$root/order"
        [[ -z "$hdr" ]] || printf "HTTP/1.1 200 OK\r\nopc-next-page: p2\r\n\r\n" > "$hdr"
        cat <<JSON
[
  {"id":"'"$i1"'","lifecycleState":"RUNNING","timeCreated":"2026-12-21T07:00:00.500Z","freeformTags":{"eignex-managed":"true","eignex-deployment":"lab-prod","eignex-pool":"oci-e4","eignex-lease-until":"'"$((now + 900))"'"}},
  {"id":"'"$i2"'","lifecycleState":"RUNNING","timeCreated":"2026-12-21T07:00:00Z","freeformTags":{"eignex-managed":"true","eignex-deployment":"lab-prod","eignex-pool":"oci-e4","eignex-lease-until":"'"$((now - 10))"'"}}
]
JSON
        ;;
      *"/instances/'"$i2"'?preserveBootVolume=false") echo "DELETE-2" >> "$root/order"; printf "204" ;;
      *"/instances/'"$i3"'?preserveBootVolume=false") echo "DELETE-3" >> "$root/order"; printf "204" ;;
      *) exit 22 ;;
    esac'
  local summary
  summary="$(env PATH="$root/bin:$PATH" OCI_TENANCY_OCID="$ten" OCI_USER_OCID="$usr" OCI_FINGERPRINT="$fp" \
    OCI_PRIVATE_KEY_FILE="$root/oci.pem" OCI_NOW_EPOCH="$now" \
    bash "$infra/oci/expire-oci.sh" --deployment lab-prod --compartment "$comp" --region eu-frankfurt-1)"
  equal '{"deployment":"lab-prod","checked":3,"expired":2,"deleted":["'"$i2"'","'"$i3"'"]}' "$summary" "OCI expiry summary"
  equal $'GET-1\nGET-2\nDELETE-2\nDELETE-3' "$(cat "$root/order")" "all OCI pages fetched before any terminate"
  check "keeps signature out of argv" test -z "$(grep 'Signature version' "$root/argv")"
  check "passes escaped OCI Signature via curl config" grep -qF 'header = "Authorization: Signature version=\"1\",headers=\"date (request-target) host\",keyId=\"'"$ten/$usr/$fp"'\",algorithm=\"rsa-sha256\",signature=\"' "$root/config"

  # Exercise real curl -K parsing against a local loopback server to prove embedded quotes survive intact.
  if command -v python3 >/dev/null 2>&1; then
    local port_file="$root/port" auth_log="$root/real_auth" srv_pid
    python3 - "$port_file" "$auth_log" <<'PY' &
import http.server, sys
port_file, auth_log = sys.argv[1], sys.argv[2]
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        with open(auth_log, "a") as f:
            f.write(self.headers.get("Authorization", "") + "\n")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(b"[]")
    def log_message(self, *args): pass
srv = http.server.HTTPServer(("127.0.0.1", 0), H)
with open(port_file, "w") as f:
    f.write(str(srv.server_address[1]))
srv.handle_request()
PY
    srv_pid=$!
    local wait_i=0
    while [[ ! -s "$port_file" && "$wait_i" -lt 50 ]]; do sleep 0.05; wait_i=$((wait_i + 1)); done
    local port
    port="$(cat "$port_file")"
    local real_summary
    real_summary="$(env OCI_TENANCY_OCID="$ten" OCI_USER_OCID="$usr" OCI_FINGERPRINT="$fp" \
      OCI_PRIVATE_KEY_FILE="$root/oci.pem" OCI_API_BASE="http://127.0.0.1:${port}/20160918" OCI_NOW_EPOCH="$now" \
      bash "$infra/oci/expire-oci.sh" --deployment lab-prod --compartment "$comp" --region eu-frankfurt-1)"
    wait "$srv_pid" || true
    equal '{"deployment":"lab-prod","checked":0,"expired":0,"deleted":[]}' "$real_summary" "real curl summary"
    check "real curl sends full OCI Signature header" \
      grep -qE '^Signature version="1",headers="date \(request-target\) host",keyId="'"$ten/$usr/$fp"'",algorithm="rsa-sha256",signature="[A-Za-z0-9+/=]+"$' "$auth_log"
  fi
}

run_tests "$@"
