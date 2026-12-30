#!/usr/bin/env bash
# Tests manual schedule cadence (`manual` -> intervalSec 0) and shard display in `deploy/lab`.
# Needs jq. bash deploy/tests/test_lab_schedules.sh [test name...]
# shellcheck disable=SC2016 # literal shell text for the stubs
set -uo pipefail
deploy="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=/dev/null # the shared test harness, checked on its own
. "$deploy/tests/harness.sh"

setup() {
  root="$(mktemp -d)"
  mkdir "$root/bin"
  cat > "$root/bin/curl" << 'EOF'
#!/usr/bin/env bash
for arg in "$@"; do [[ "$arg" == @- ]] && cat > "$ROOT/body"; done
url="${*: -1}"
echo "$url" >> "$ROOT/calls"
case "$url" in
*/schedules)
  if [[ -f "$ROOT/schedules" && "$*" != *'--data-binary'* ]]; then
    cat "$ROOT/schedules"
  else
    echo '{"id":9}'
  fi ;;
*) echo '{"ok":true}' ;;
esac
EOF
  chmod 755 "$root/bin/curl"
  : > "$root/calls"
}
lab() {
  PATH="$root/bin:$PATH" ROOT="$root" LAB_PASSWORD=fixture LAB_URL=https://lab.invalid \
    bash "$deploy/lab" "$@" > "$root/out" 2> "$root/err"
}

test_schedule_and_reschedule_accept_manual_interval() {
  setup
  printf '{"name":"full","description":"Full corpus"}\n' > "$root/exp.json"
  lab schedule full main "$root/exp.json" manual
  equal 0 "$?" "schedule status"
  equal 0 "$(jq -r '.intervalSec' "$root/body")" "schedule intervalSec"

  lab reschedule 9 - manual
  equal 0 "$?" "reschedule status"
  equal 0 "$(jq -r '.intervalSec' "$root/body")" "reschedule intervalSec"
}

test_schedules_displays_manual_and_shard_counts() {
  setup
  cat > "$root/schedules" << 'EOF'
[
  {"id":4,"name":"klause-regression","ref":"main","intervalSec":21600,"priority":-2,"lastSha":"abcdef123456","lastJob":100,"shards":[]},
  {"id":8,"name":"klause-regression-full","ref":"main","intervalSec":0,"priority":-2,"lastSha":null,"lastJob":null,"shards":[{"label":"a","parameters":{"suite":"s1"}},{"label":"b","parameters":{"suite":"s2"}}]}
]
EOF
  lab schedules
  equal 0 "$?" "schedules status"
  equal $'every 21600s\nmanual' "$(cut -f4 "$root/out")" "cadence column"
  equal $'-\n2 shards' "$(cut -f6 "$root/out")" "shards column"
}

run_tests "$@"
