#!/usr/bin/env bash
# Tests of `deploy/lab publish`: uploads content-addressed zstd blobs, publishes an immutable index, and validates inputs before HTTP.
# Needs jq. bash deploy/tests/test_lab_publish.sh [test name...]
# shellcheck disable=SC2016 # literal shell text for the fake curl
set -uo pipefail
deploy="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# shellcheck source=/dev/null # the shared test harness, checked on its own
. "$deploy/tests/harness.sh"

setup() {
  root="$(mktemp -d)"
  root="$(cd "$root" && pwd -P)"
  mkdir "$root/bin" "$root/stage"
  cat > "$root/bin/curl" << 'EOF'
#!/usr/bin/env bash
method="GET"
output=""
data=""
while (($# > 1)); do
  case "$1" in
    -X) method="$2"; shift ;;
    -o) output="$2"; shift ;;
    --data-binary) data="$2"; shift ;;
  esac
  shift
done
url="$1"
printf '%s %s\n' "$method" "$url" >> "$CALLS"
if [[ "$url" == */corpus/blobs/* ]]; then
  sha="${url##*/}"
  bytes=$(wc -c < "${data#@}" | tr -d '[:space:]')
  if [[ -n "${BLOB_FAIL:-}" ]]; then
    printf '{"error":"blob rejected"}' > "$output"
    printf %s "$BLOB_FAIL"
    exit 0
  fi
  printf '{"key":"input-blobs/%s","sha256":"%s","bytes":%s,"decodedSha256":"%s","decodedBytes":10,"created":true}' \
    "$sha" "$sha" "$bytes" "$sha" > "$output"
  printf '200'
  exit 0
fi
if [[ "$url" == */corpus/indexes/* ]]; then
  cp "${data#@}" "$INDEX_BODY"
  if [[ -n "${INDEX_FAIL:-}" ]]; then
    printf '{"error":"corpus index already exists"}' > "$output"
    printf %s "$INDEX_FAIL"
    exit 0
  fi
  collection="${url##*/}"
  printf '{"version":1,"collection":"%s","indexKey":"corpus-packs/%s.index.tar","indexBytes":99,"indexSha256":"%s","files":[]}' \
    "$collection" "$collection" "$(printf '0%.0s' {1..64})" > "$output"
  printf '200'
  exit 0
fi
printf '404'
EOF
  chmod 755 "$root/bin/curl"
}

run_publish() {
  rm -f "$root/calls" "$root/index.json"
  PATH="$root/bin:$PATH" LAB_PASSWORD=fixture LAB_URL=https://lab.invalid \
    CALLS="$root/calls" INDEX_BODY="$root/index.json" \
    BLOB_FAIL="${BLOB_FAIL:-}" INDEX_FAIL="${INDEX_FAIL:-}" \
    bash "$deploy/lab" publish "$@" > "$root/out" 2> "$root/err"
}

test_publishes_deduplicated_blobs_and_sorted_index() {
  setup
  mkdir -p "$root/stage/sub"
  printf 'fake-zst-a' > "$root/stage/a.opb.zst"
  printf 'fake-zst-b' > "$root/stage/sub/b.opb.zst"
  # Identical content to a.opb.zst should upload the blob only once while listing both paths.
  printf 'fake-zst-a' > "$root/stage/sub/a-copy.opb.zst"
  run_publish cohort-1 "$root/stage"
  equal 0 "$?" "status"
  equal 3 "$(wc -l < "$root/calls" | tr -d '[:space:]')" "2 unique blobs + 1 index PUT"
  equal cohort-1 "$(jq -r .collection "$root/out")" "receipt collection"
  equal '["a.opb.zst","sub/a-copy.opb.zst","sub/b.opb.zst"]' "$(jq -c '[.files[].path]' "$root/index.json")" "sorted index paths"
  equal 1 "$(jq -r .version "$root/index.json")" "index version"
}

test_refuses_invalid_inputs_before_http() {
  setup
  # Empty directory
  run_publish cohort-1 "$root/stage"
  equal 2 "$?" "empty dir exits 2"
  check "no HTTP for empty dir" test ! -e "$root/calls"

  # Non-.zst file
  printf 'plain' > "$root/stage/plain.opb"
  run_publish cohort-1 "$root/stage"
  equal 2 "$?" "non-zst exits 2"
  check "no HTTP for non-zst" test ! -e "$root/calls"
  rm -f "$root/stage/plain.opb"

  # Symlink
  printf 'fake-zst' > "$root/stage/a.opb.zst"
  ln -s "$root/stage/a.opb.zst" "$root/stage/link.opb.zst"
  run_publish cohort-1 "$root/stage"
  equal 2 "$?" "symlink exits 2"
  check "no HTTP for symlink" test ! -e "$root/calls"
  rm -f "$root/stage/link.opb.zst"

  # Invalid collection name
  run_publish "../bad" "$root/stage"
  equal 2 "$?" "invalid collection exits 2"
  check "no HTTP for invalid collection" test ! -e "$root/calls"
}

test_propagates_blob_and_index_server_errors() {
  setup
  printf 'fake-zst-a' > "$root/stage/a.opb.zst"
  BLOB_FAIL=400 run_publish cohort-1 "$root/stage"
  equal 1 "$?" "blob error exits 1"
  equal "" "$(cat "$root/out")" "no stdout on blob error"

  INDEX_FAIL=409 run_publish cohort-1 "$root/stage"
  equal 1 "$?" "index conflict exits 1"
  equal "" "$(cat "$root/out")" "no stdout on index conflict"
}

test_fails_when_source_tree_scan_encounters_unreadable_subdir() {
  setup
  if [[ "$(id -u)" -eq 0 ]]; then return 0; fi
  printf 'fake-zst-a' > "$root/stage/a.opb.zst"
  mkdir "$root/stage/locked"
  printf 'fake-zst-b' > "$root/stage/locked/b.opb.zst"
  chmod 000 "$root/stage/locked"
  run_publish cohort-1 "$root/stage"
  local status=$?
  chmod 700 "$root/stage/locked"
  equal 1 "$status" "unreadable subdir fails scan"
  check "no HTTP calls on failed scan" test ! -e "$root/calls"
}

run_tests "$@"
