#!/usr/bin/env bash
# Measurement round of the load profiles (LoadTest, load.bndrun of the TCK run projects), #54.
#
#   performance/load-round.sh [rounds]        default 3
#
# Runs every setup once per round, the setups in turn (never one setup three times in a row), and
# writes one result file per setup and round to performance/results/<date>/. summary.py turns
# them into a table with median and range. Needs the brokers: ./gradlew brokerUp.
#
# Environment:
#   SETUPS      setups to run, "binding[:instance]" each; default: all below
#   TEST_CPUS   cores of the test JVM (taskset), default: no pinning
#   BROKER_CPUS cores of the broker containers of docker/brokers.sh (gecko-msg-*, podman update),
#               default: no pinning
#   RUN_TIMEOUT seconds one setup may take, default 900: a profile that hangs ends the run, not the round
#   LOAD_SCALE, LOAD_PAYLOAD as in load.bndrun
#
# Known to hang, left out until fixed (docs/review.md): the session echo on the edge instance of
# MQTT. The buffer of the responder fills, the callback thread of the client waits in it, the
# keep-alive ends the connection and the close of the stream then waits without a deadline.
#
# Requester, responder and subscriber are in the one test JVM: the numbers are those of a whole
# round trip on one machine, not of one side. Times vary with the machine; compare medians of
# runs on the same machine only, and keep the machine quiet meanwhile.
set -euo pipefail
cd "$(dirname "$0")/.."

rounds="${1:-3}"
setups="${SETUPS:-memory mqtt mqtt:tck-load-edge mqtt:tck-load-high mqtt3 amqp amqp:tck-load-edge amqp:tck-load-high websocket}"
out="performance/results/$(date +%Y-%m-%d-%H%M)"
mkdir -p "$out"

if [ -n "${BROKER_CPUS:-}" ]; then
	# only where the cpuset controller is delegated: without it the update fails, but stays in the
	# configuration of the container, which then does not start again
	if grep -qw cpuset "/sys/fs/cgroup/user.slice/user-$(id -u).slice/user@$(id -u).service/cgroup.subtree_control" 2>/dev/null; then
		for c in $(podman ps --format '{{.Names}}' | grep -E '^gecko-msg-' || true); do
			podman update --cpuset-cpus "$BROKER_CPUS" "$c" >/dev/null && echo "broker $c on cores $BROKER_CPUS"
		done
	else
		echo "brokers not bound to cores: the cpuset controller is not delegated to this user"
		BROKER_CPUS=""
	fi
fi
run=()
if [ -n "${TEST_CPUS:-}" ]; then
	run=(taskset -c "$TEST_CPUS")
fi

{
	echo "date: $(date -Is)"
	echo "commit: $(git rev-parse --short HEAD)$(git diff --quiet || echo ' (modified)')"
	echo "machine: $(nproc) cores, $(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2 | xargs)"
	echo "java: $(java -version 2>&1 | head -1)"
	echo "test cores: ${TEST_CPUS:-not pinned}, broker cores: ${BROKER_CPUS:-not pinned}"
	echo "scale: ${LOAD_SCALE:-1}, payload: ${LOAD_PAYLOAD:-1024}"
	echo "load average at start: $(cut -d' ' -f1-3 /proc/loadavg)"
} > "$out/environment.txt"

skip_for() {
	case "$1" in
		*) echo "" ;;
	esac
}

failed=0
for round in $(seq 1 "$rounds"); do
	for setup in $setups; do
		binding="${setup%%:*}"
		instance="tck-load"
		[ "$setup" != "$binding" ] && instance="${setup#*:}"
		file="$PWD/$out/$binding-$instance-r$round.jsonl"
		echo "round $round: $binding $instance"
		if ! LOAD_INSTANCE="$instance" LOAD_RESULTS="$file" LOAD_SKIP="${LOAD_SKIP:-$(skip_for "$setup")}" \
				timeout "${RUN_TIMEOUT:-900}" "${run[@]}" ./gradlew -q \
				":org.gecko.messaging.$binding.tck:testrun.load" > "$out/$binding-$instance-r$round.log" 2>&1; then
			echo "  FAILED, see $out/$binding-$instance-r$round.log"
			failed=1
		fi
	done
done
echo "load average at end: $(cut -d' ' -f1-3 /proc/loadavg)" >> "$out/environment.txt"
python3 performance/summary.py "$out" | tee "$out/summary.md"
exit $failed
