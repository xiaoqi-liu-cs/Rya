#!/usr/bin/env bash
# =============================================================================
# Compile Echo.java and build the Gramine manifest for this node.
#
#     ./build.sh              # SGX, quiet
#     ./build.sh debug        # SGX, verbose Gramine logging
#
# Run on every node that will host an enclave: signing is per node.
# =============================================================================

set -euo pipefail

LOG_LEVEL="${1:-error}"
ENCLAVE_SIZE="${2:-8G}"   # power of two; see the note in jvm.manifest.template
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

JAVA_HOME="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}"
ARCH_LIBDIR="/lib/x86_64-linux-gnu"

# Echo.class must exist before signing: it is listed as a trusted file, so the
# signature covers its hash.
javac Echo.java

gramine-manifest \
    -Dlog_level="$LOG_LEVEL" \
    -Djava_home="$JAVA_HOME" \
    -Darch_libdir="$ARCH_LIBDIR" \
    -Dentry_dir="$SCRIPT_DIR" \
    -Denclave_size="$ENCLAVE_SIZE" \
    jvm.manifest.template jvm.manifest

gramine-sgx-sign --manifest jvm.manifest --output jvm.manifest.sgx

echo "built on $(hostname): jvm.manifest (direct) and jvm.manifest.sgx (sgx)"
