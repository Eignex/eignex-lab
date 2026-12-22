#!/usr/bin/env bash
# Tests of deploy/nomad/autoscaler.sh. Needs jq.
# bash deploy/nomad/test_autoscaler.sh [test name...]
set -uo pipefail
nomad="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script="$nomad/autoscaler.sh"

# shellcheck source=/dev/null # the shared test harness, checked on its own
. "$nomad/../tests/harness.sh"
setup() {
  root="$(mktemp -d)"
  root="$(cd "$root" && pwd -P)"
  printf 'private-token-private-token-private-token-private-token-' > "$root/key"
  jq -n --arg key "$root/key" '{capacityTokenFile: $key, nomadTokenFile: $key, coordinator: "http://127.0.0.1:8091",
    nomad: {address: "https://nomad:4646"}, targets: [{pool: "general", driver: "gce-mig",
    options: {project: "lab-gcp", zone: "europe-north1-a", mig_name: "group", node_selector_strategy: "least_busy"}}]}' > "$root/settings.json"
  printf '{"pools": [{"id": "general", "nodeClass": "general", "maxNodes": 4}]}' > "$root/capacity.json"
}

test_empty_only_scale_in_and_fail_closed_metrics_are_forced() {
  setup
  check "renders" bash "$script" "$root/settings.json" "$root/capacity.json" "$root/out"
  local policy
  policy="$(jq -c .scaling.general "$root/out/policies/general.json")"
  equal 0 "$(jq .min <<< "$policy")" "min"
  equal 4 "$(jq .max <<< "$policy")" "max"
  equal 10s "$(jq -r .policy.cooldown <<< "$policy")" "cooldown"
  equal fail "$(jq -r .policy.on_check_error <<< "$policy")" "check errors"
  equal empty "$(jq -r '.policy.target["pool-general"].node_selector_strategy' <<< "$policy")" "node selection"
  equal instant "$(jq -r '.policy.check["fresh-demand"].query_window' <<< "$policy")" "query window"
  check "the policy holds no token" test -z "$(grep private-token "$root/out/policies/general.json")"
  equal "Bearer $(cat "$root/key")" "$(jq -r '.apm["lab-demand"].config.header_Authorization' "$root/out/agent.json")" \
    "the agent holds the capacity key"
  local file
  for file in "$root/out" "$root/out/policies" "$root/out/agent.json" "$root/out/policies/general.json"; do
    # shellcheck disable=SC2012 # only the mode column
    equal "" "$(ls -ld "$file" | cut -c5-10 | tr -d -)" "private mode of $file"
  done
  jq '.targets = []' "$root/settings.json" > "$root/none.json"
  bash "$script" "$root/none.json" "$root/capacity.json" "$root/refused" 2> "$root/reason" &&
    { echo "  failed: rendered without a target for a pool" >&2; exit 1; }
  check "explains" grep -q "exactly one target for every capacity pool" "$root/reason"
  check "writes nothing" test ! -e "$root/refused"
}

test_refuses_relative_output_unverified_nomad_and_short_keys() {
  setup
  bash "$script" "$root/settings.json" "$root/capacity.json" relative 2> /dev/null &&
    { echo "  failed: accepted a relative output directory" >&2; exit 1; }
  jq '.nomad.address = "http://nomad:4646"' "$root/settings.json" > "$root/plain.json"
  bash "$script" "$root/plain.json" "$root/capacity.json" "$root/out" 2> /dev/null &&
    { echo "  failed: accepted plain HTTP to Nomad" >&2; exit 1; }
  printf short > "$root/key"
  bash "$script" "$root/settings.json" "$root/capacity.json" "$root/out" 2> /dev/null &&
    { echo "  failed: accepted a short capacity key" >&2; exit 1; }
  check "writes nothing" test ! -e "$root/out"
}

test_queries_the_desired_metric_of_the_shared_wire_format() {
  setup
  check "renders" bash "$script" "$root/settings.json" "$root/capacity.json" "$root/out"
  equal "$(jq -r .desiredMetric "$nomad/../capacity-wire.json")"'{pool="general"}' \
    "$(jq -r '.scaling.general.policy.check["fresh-demand"].query' "$root/out/policies/general.json")" "metric"
}

test_renders_multiple_gcp_targets_and_refuses_unsupported_drivers() {
  setup
  jq -n --arg key "$root/key" '{capacityTokenFile: $key, nomadTokenFile: $key, coordinator: "http://127.0.0.1:8091",
    nomad: {address: "https://nomad:4646"}, targets: [
      {pool: "gcp-general", driver: "gce-mig", config: {credentials: "/private/gcp-general-adc.json"},
       options: {project: "lab-gcp", zone: "europe-north1-a", mig_name: "mig-1"}},
      {pool: "gcp-spot", driver: "gce-mig", config: {credentials: "/private/gcp-scaler-adc.json"},
       options: {project: "lab-gcp", zone: "europe-north1-b", mig_name: "mig-2"}}
    ]}' > "$root/settings.json"
  printf '{"pools": [{"id": "gcp-general", "nodeClass": "gcp-general", "maxNodes": 4}, {"id": "gcp-spot", "nodeClass": "gcp-spot", "maxNodes": 6}]}' \
    > "$root/capacity.json"
  check "renders multiple GCP pools" bash "$script" "$root/settings.json" "$root/capacity.json" "$root/out"
  equal gce-mig "$(jq -r '.target["pool-gcp-general"].driver' "$root/out/agent.json")" "first target driver"
  equal gce-mig "$(jq -r '.target["pool-gcp-spot"].driver' "$root/out/agent.json")" "second target driver"
  equal /private/gcp-scaler-adc.json "$(jq -r '.target["pool-gcp-spot"].config.credentials' "$root/out/agent.json")" "gcp target credentials"
  equal 6 "$(jq '.scaling["gcp-spot"].max' "$root/out/policies/gcp-spot.json")" "gcp pool max"
  jq '.targets[0].driver = "aws-asg"' "$root/settings.json" > "$root/unsupported.json"
  bash "$script" "$root/unsupported.json" "$root/capacity.json" "$root/refused" 2> "$root/reason" &&
    { echo "  failed: accepted unsupported target driver" >&2; exit 1; }
  check "explains unsupported driver" grep -q "unsupported reference target" "$root/reason"
}

test_external_pools_allow_self_scaling_hetzner_pools_alongside_autoscaler() {
  setup
  jq -n --arg key "$root/key" '{capacityTokenFile: $key, nomadTokenFile: $key, coordinator: "http://127.0.0.1:8091",
    nomad: {address: "https://nomad:4646"},
    externalPools: ["hetzner-cx43-hel1"],
    targets: [{pool: "gcp-spot", driver: "gce-mig", options: {project: "lab-gcp", zone: "europe-north1-a", mig_name: "mig-1"}}]}' \
    > "$root/settings.json"
  printf '{"pools": [{"id": "gcp-spot", "nodeClass": "gcp-spot", "maxNodes": 6}, {"id": "hetzner-cx43-hel1", "nodeClass": "hetzner-cx43-hel1", "maxNodes": 4}]}' \
    > "$root/capacity.json"
  check "renders with external hetzner pool" bash "$script" "$root/settings.json" "$root/capacity.json" "$root/out"
  check "creates gcp policy" test -f "$root/out/policies/gcp-spot.json"
  check "skips external hetzner policy" test ! -e "$root/out/policies/hetzner-cx43-hel1.json"
  jq '.externalPools = ["gcp-spot", "hetzner-cx43-hel1"]' "$root/settings.json" > "$root/overlap.json"
  bash "$script" "$root/overlap.json" "$root/capacity.json" "$root/refused" 2> "$root/reason" &&
    { echo "  failed: accepted overlapping target and externalPools" >&2; exit 1; }
  check "explains overlap" grep -q "both targets and externalPools" "$root/reason"
}

run_tests "$@"
