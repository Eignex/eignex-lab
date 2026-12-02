# shellcheck shell=sh
# The Nomad Autoscaler as a launchd service. native-services.sh embeds this text in the service's plist, which runs
#   /bin/sh -c TEXT BINARY CONFIG RESTART_FILE HOST...
#
# launchd starts services before the network is up after a boot, and the autoscaler never retries a scaling policy
# whose first provider call failed: it runs on, resizing nothing. So this starts it only once every provider HOST
# resolves, and stops it when RESTART_FILE appears, which the coordinator creates on seeing a pool's desired size not
# applied (capacity.scalerRestartFile in its settings). launchd starts the service again after every exit.
binary="$0" config="$1" restart="$2"
shift 2
poll="${LAB_SCALER_POLL_SECONDS:-5}"

waited=0
for name in "$@"; do
  until host "$name" > /dev/null 2>&1; do
    if [ "$waited" -ge 60 ]; then
      echo "autoscaler service: $name does not resolve yet; starting again" >&2
      exit 1
    fi
    sleep "$poll"
    waited=$((waited + poll))
  done
done

# A request from before this start asks for nothing more.
rm -f "$restart"
"$binary" agent "-config=$config" &
child=$!
trap 'kill "$child" 2> /dev/null; wait "$child"; exit 0' TERM INT
while kill -0 "$child" 2> /dev/null; do
  if [ -e "$restart" ]; then
    rm -f "$restart"
    echo "autoscaler service: restarting the autoscaler at the coordinator's request" >&2
    kill "$child" 2> /dev/null
    wait "$child"
    exit 1
  fi
  sleep "$poll"
done
wait "$child"
