#!/usr/bin/env bash
# =============================================================================
# Smoke tests for a JVM inside an enclave.
#
#   ./run.sh version [sgx|direct|native]
#   ./run.sh server  <bind-ip>   [sgx|direct|native] [megabytes]
#   ./run.sh client  <server-ip> [sgx|direct|native] [megabytes]
#
# Default transfer is 64 MB, which finishes in hundredths of a second at
# 25 GbE and is therefore dominated by startup noise. Pass 2048 or more for a
# figure worth reporting.
#
# Every invocation passes the same explicit JVM limits. This is not tuning; it
# is required. A JVM reserves address space for its maximum heap and for the
# compressed class space at startup, and its defaults are derived from the
# host's physical RAM, which inside an enclave is wildly larger than the
# ELRANGE. Without these flags the VM fails to initialise with
# "Could not allocate metaspace" or a heap reservation error.
# =============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

JVM_FLAGS=(
    -Xms128m
    -Xmx512m
    -XX:MaxMetaspaceSize=256m
    -XX:CompressedClassSpaceSize=256m
    -XX:ReservedCodeCacheSize=128m
    -XX:MaxDirectMemorySize=512m
)

pick_runner() {
    case "${1:-sgx}" in
        sgx)    echo "gramine-sgx jvm" ;;
        direct) echo "gramine-direct jvm" ;;
        native) echo "java" ;;
        *)      echo "unknown mode: $1" >&2; exit 1 ;;
    esac
}

case "${1:-}" in
    version)
        RUNNER=$(pick_runner "${2:-sgx}")
        $RUNNER "${JVM_FLAGS[@]}" -version
        ;;
    server|client)
        [[ $# -ge 2 ]] || { echo "usage: $0 $1 <ip> [sgx|direct|native] [megabytes]" >&2; exit 1; }
        RUNNER=$(pick_runner "${3:-sgx}")
        $RUNNER "${JVM_FLAGS[@]}" -cp . Echo "$1" "$2" "${4:-64}"
        ;;
    *)
        echo "usage: $0 {version|server <ip>|client <ip>} [sgx|direct|native] [megabytes]" >&2
        exit 1
        ;;
esac
