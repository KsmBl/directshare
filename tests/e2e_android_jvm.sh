#!/usr/bin/env bash
# End-to-end test of the Android app's engine (run on the desktop JVM) against the Linux app,
# in two network namespaces joined by a veth pair. Build first:
#   (cd android && ./gradlew :jvmpeer:installDist)
# Needs JAVA_HOME (or java on PATH) and sudo for the namespaces.
set -euo pipefail
SUDO="${SUDO:-sudo}"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ME="$(id -un)"
JVMPEER="$ROOT/android/jvmpeer/build/install/jvmpeer/bin/jvmpeer"
[ -x "$JVMPEER" ] || { echo "build the harness first: (cd android && ./gradlew :jvmpeer:installDist)"; exit 2; }
JAVA_HOME="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}"
WORK="$(mktemp -d)"
trap 'cleanup' EXIT

cleanup() {
    for d in "$WORK"/*/mnt/*; do [ -d "$d" ] && fusermount3 -uz "$d" 2>/dev/null || true; done
    $SUDO ip netns del dsA 2>/dev/null || true
    $SUDO ip netns del dsB 2>/dev/null || true
    rm -rf "$WORK"
}

$SUDO ip netns del dsA 2>/dev/null || true
$SUDO ip netns del dsB 2>/dev/null || true
$SUDO ip netns add dsA
$SUDO ip netns add dsB
$SUDO ip link add dsa0 type veth peer name dsb0
$SUDO ip link set dsa0 netns dsA
$SUDO ip link set dsb0 netns dsB
for ns in dsA dsB; do $SUDO ip -n $ns link set lo up; done
$SUDO ip -n dsA link set dsa0 up
$SUDO ip -n dsB link set dsb0 up
sleep 3
mkdir -p "$WORK/A" "$WORK/B" "$WORK/markers"

linux() {  # linux <args...>  (namespace dsA)
    $SUDO nsenter --net=/run/netns/dsA $SUDO -u "$ME" env DIRECTSHARE_HOME="$WORK/A" DIRECTSHARE_IFACES=dsa0 \
        python3 "$ROOT/tests/headless_peer.py" "$@"
}
phone() {  # phone <args...>  (namespace dsB)
    $SUDO nsenter --net=/run/netns/dsB $SUDO -u "$ME" env DIRECTSHARE_HOME="$WORK/B" DIRECTSHARE_IFACES=dsb0 \
        JAVA_HOME="$JAVA_HOME" "$JVMPEER" "$@"
}

status=0
echo "== PC asks, phone accepts =="
phone --role responder --marker-dir "$WORK/markers" & P=$!
sleep 2
linux --role initiator --marker-dir "$WORK/markers" || status=1
wait $P || status=1

echo "== phone asks, PC accepts =="
linux --role responder --marker-dir "$WORK/markers" & P=$!
sleep 1
phone --role initiator --marker-dir "$WORK/markers" || status=1
wait $P || status=1

echo "== phone asks, PC declines =="
linux --role responder --decline --marker-dir "$WORK/markers" & P=$!
sleep 1
phone --role initiator --decline --marker-dir "$WORK/markers" || status=1
wait $P || status=1

[ $status -eq 0 ] && echo "E2E-ANDROID: PASS" || echo "E2E-ANDROID: FAIL"
exit $status
