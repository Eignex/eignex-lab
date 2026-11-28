set -eu
# The CPU of this host as key=value lines: arch, model, features, family and detected. Run by the lab on the local
# machine (NodeTags.probeLocal) and by cloud host bootstrap (deploy/infra/common/bootstrap.sh), with sh or bash.
# LAB_HOST_ROOT prefixes /proc (tests only).

# family MODEL CPUID: the one stable CPU family (the cpu:<family> placement tag) of a model name and a CPU identity,
# nothing for an unknown CPU. CPUID is arm:IMPLEMENTER:PART or x86:VENDOR:FAMILY:MODEL from /proc/cpuinfo in lower
# case, empty on macOS. Never derived from instance-type names, so a pool's nodes each report what they are.
family() {
  case "$2" in
  arm:0x41:0xd0c) echo graviton2; return ;; # Arm Neoverse N1
  arm:0x41:0xd40) echo graviton3; return ;; # Arm Neoverse V1
  arm:0x41:0xd4f) echo graviton4; return ;; # Arm Neoverse V2
  x86:genuineintel:6:106 | x86:genuineintel:6:108) echo icelake; return ;; # Ice Lake-SP and -D
  x86:genuineintel:6:143) echo sapphirerapids; return ;; # Sapphire Rapids-SP
  esac
  case "$1" in
  "Apple M"[1-9]*)
    generation=${1#Apple M}
    generation=${generation%% *}
    case "$generation" in *[!0-9]*) ;; *) echo "apple-m$generation" ;; esac
    ;;
  "AMD EPYC "*)
    # EPYC model numbers end in their Zen generation: 7xx1 Naples to 7xx3 Milan, 9xx4 Genoa, 9xx5 Turin.
    number=${1#AMD EPYC }
    case "${number%% *}" in
    7??1) echo zen1 ;; 7??2) echo zen2 ;; 7??3) echo zen3 ;; 9??4) echo zen4 ;; 9??5) echo zen5 ;;
    esac
    ;;
  esac
}

echo "arch=$(uname -m)"
case "$(uname -s)" in
Linux)
  cpuinfo="${LAB_HOST_ROOT:-}/proc/cpuinfo"
  model=$(awk -F: '/^(model name|Hardware|Processor)[[:space:]]*:/ { sub(/^[ \t]+/, "", $2); print $2; exit }' "$cpuinfo")
  echo "model=$model"
  # Keep features common to every reported CPU rather than unioning a heterogeneous machine's flags.
  awk -F: '/^(flags|Features)[[:space:]]*:/ {
    cpus++; delete seen; n=split($2, flags, /[ \t]+/);
    for (i=1; i<=n; i++) if (flags[i] != "" && !seen[flags[i]]++) counts[flags[i]]++;
  } END {
    printf "features="; for (flag in counts) if (counts[flag] == cpus) printf "%s ", flag;
    printf "\ndetected=%d\n", (cpus > 0);
  }' "$cpuinfo"
  # The identity every reported CPU shares, none when they differ (a heterogeneous machine has no one family).
  cpuid=$(awk -F: '{ key = $1; sub(/[ \t]+$/, "", key); value = tolower($2); gsub(/^[ \t]+|[ \t]+$/, "", value) }
    key == "vendor_id" || key == "cpu family" || key == "model" || key == "CPU implementer" || key == "CPU part" {
      if (!((key, value) in seen)) { seen[key, value] = 1; distinct[key]++; found[key] = value }
    } END {
      if (distinct["CPU implementer"] == 1 && distinct["CPU part"] == 1)
        printf "arm:%s:%s", found["CPU implementer"], found["CPU part"];
      else if (distinct["vendor_id"] == 1 && distinct["cpu family"] == 1 && distinct["model"] == 1)
        printf "x86:%s:%s:%s", found["vendor_id"], found["cpu family"], found["model"];
    }' "$cpuinfo")
  echo "family=$(family "$model" "$cpuid")"
  ;;
Darwin)
  model=$(sysctl -n machdep.cpu.brand_string 2>/dev/null || true)
  echo "model=$model"
  features=$(sysctl -n machdep.cpu.features machdep.cpu.leaf7_features machdep.cpu.extfeatures 2>/dev/null || true)
  features=$(printf '%s' "$features" | tr '[:upper:]' '[:lower:]' | sed -e 's/avx1\.0/avx/g' -e 's/avx2\.0/avx2/g' -e 's/sse4\./sse4_/g')
  for feature in neon:hw.optional.neon sve:hw.optional.arm.FEAT_SVE sve2:hw.optional.arm.FEAT_SVE2 sme:hw.optional.arm.FEAT_SME sme2:hw.optional.arm.FEAT_SME2; do
    if [ "$(sysctl -n "${feature#*:}" 2>/dev/null || true)" = 1 ]; then features="$features ${feature%%:*}"; fi
  done
  printf 'features=%s\n' "$(printf '%s' "$features" | tr '\n' ' ')"
  echo "family=$(family "$model" "")"
  if [ -n "$features" ]; then echo detected=1; else echo detected=0; fi
  ;;
*) echo detected=0 ;;
esac
