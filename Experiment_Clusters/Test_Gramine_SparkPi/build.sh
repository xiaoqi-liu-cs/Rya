#!/usr/bin/env bash
# =============================================================================
# Build the Gramine enclave for this node from the single spark.manifest.template.
# Role-aware: run the same command everywhere.
#
#     ./build.sh                       # role defaults
#     ./build.sh 32G                   # override this node's enclave size
#     ./build.sh 32G debug             # ...and Gramine log level
#
#   on the master : renders and signs the DRIVER manifest  -> ./sparkpi.manifest.sgx
#   on a worker   : renders and signs the EXECUTOR manifest -> /opt/rya/manifests/,
#                   installs the enclave-java launcher, and points the Worker
#                   daemon's JAVA_HOME at it
#
# Must run on every node. Neither manifest can be copied: each embeds that
# node's SPARK_LOCAL_IP and each signature uses that node's own key.
# =============================================================================

set -euo pipefail

SPARK_HOME="${SPARK_HOME:-/opt/spark}"
RYA_ROOT="${RYA_ROOT:-/opt/rya}"
WORKER_DIR="${SPARK_WORKER_DIR:-$SPARK_HOME/work}"
MANIFEST_DIR="$RYA_ROOT/manifests"
FAKE_JAVA_HOME="$RYA_ROOT/enclave-java"
ARCH_LIBDIR="/lib/x86_64-linux-gnu"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

read_hosts() { sed -e 's/#.*//' -e 's/\r$//' -e '/^[[:space:]]*$/d' "$1"; }
MASTER_IP="$(read_hosts ../Clusters_Setup/master.txt | head -1)"
SPARK_LOCAL_IP="$(ip -4 route get "$MASTER_IP" | grep -oP 'src \K\S+' | head -1)"

# JAVA_HOME may already point at the launcher from an earlier run, which would
# make the manifest entrypoint the wrapper script rather than the real JVM.
JAVA_HOME="${JAVA_HOME_REAL:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}"
if [[ "$JAVA_HOME" == "$FAKE_JAVA_HOME"* ]]; then
    echo "ERROR: JAVA_HOME points at the launcher ($JAVA_HOME)." >&2
    echo "       Rerun with JAVA_HOME_REAL=/usr/lib/jvm/java-17-openjdk-amd64" >&2
    exit 1
fi

if [[ "$SPARK_LOCAL_IP" == "$MASTER_IP" ]]; then ROLE="master"; else ROLE="worker"; fi

# --- Sizing ------------------------------------------------------------------
# Master: one driver enclave, with the master's whole EPC to itself. Its size
# follows the driver heap, DRIVER_MEM in 01-setup-spark-scala.sh (96g). Enclave
# sizes must be powers of two and 64G cannot hold a 96g heap plus the JVM's
# non-heap memory, so 128G; a 96g heap pre-touched with -XX:+AlwaysPreTouch was
# measured to start in it on JDK 17. Creating a 128G enclave takes about four
# minutes, once per driver JVM.
#
# Worker: four executors per node, each its own enclave:
#
#   4 x 32 GiB enclave = 128 GiB EPC
#
# Executor Memory is the executor heap. It must leave room in the enclave for
# the JVM's non-heap memory and for Gramine: at 32G the last clean heap measured
# with tune-executor-memory.sh is 28g, and EXECUTOR_MEM in
# 01-setup-spark-scala.sh is 25g.
# If you changed Enclave Size, you should also go to 01-setup-spark-scala.sh to change 
# Executor Memory, then redo 01-setup, build and restart workers
DEFAULT_SIZE=$([[ "$ROLE" == "master" ]] && echo "128G" || echo "32G")
ENCLAVE_SIZE="${1:-$DEFAULT_SIZE}"
LOG_LEVEL="${2:-error}"

# Per enclave, not per node. Four executors per worker. SGX puts the TCS
# pages in the measured layout, so an unused ceiling still costs memory.
MAX_THREADS="${MAX_THREADS:-1024}"

if [[ "$ROLE" == "master" ]]; then
    START_DIR="$SCRIPT_DIR"
    OUT_BASE="$SCRIPT_DIR/sparkpi"
else
    START_DIR="$WORKER_DIR"
    OUT_BASE="$MANIFEST_DIR/executor"
fi

echo "=== build | $(hostname) | $ROLE $SPARK_LOCAL_IP ==="
echo "  JAVA_HOME     : $JAVA_HOME"
echo "  enclave_size  : $ENCLAVE_SIZE"
echo "  max_threads   : $MAX_THREADS"
echo "  start_dir     : $START_DIR"
echo "  output        : ${OUT_BASE}.manifest.sgx"
if [[ "$ROLE" == "worker" ]]; then
    echo "  EPC budget    : 4 concurrent executors x $ENCLAVE_SIZE per node"
fi

mkdir -p "$MANIFEST_DIR" "$FAKE_JAVA_HOME/bin" "$WORKER_DIR" \
         /var/tmp/spark-local "$RYA_ROOT/logs" "$RYA_ROOT/jars" "$RYA_ROOT/data"

# Executors need the log4j file at a path that exists on every node; the copy
# beside this script is not present on workers.
install -m 644 spark-log4j.properties "$RYA_ROOT/spark-log4j.properties"

gramine-manifest \
    -Dlog_level="$LOG_LEVEL" \
    -Djava_home="$JAVA_HOME" \
    -Dspark_home="$SPARK_HOME" \
    -Drya_root="$RYA_ROOT" \
    -Dworker_dir="$WORKER_DIR" \
    -Dscript_dir="$SCRIPT_DIR" \
    -Dstart_dir="$START_DIR" \
    -Dspark_local_ip="$SPARK_LOCAL_IP" \
    -Darch_libdir="$ARCH_LIBDIR" \
    -Denclave_size="$ENCLAVE_SIZE" \
    -Dmax_threads="$MAX_THREADS" \
    spark.manifest.template "${OUT_BASE}.manifest"

gramine-sgx-sign --manifest "${OUT_BASE}.manifest" --output "${OUT_BASE}.manifest.sgx"

if [[ "$ROLE" == "worker" ]]; then
    # Installed verbatim - no in-place editing. Everything the wrapper needs to
    # know is passed as environment from enclave-env.sh below.
    install -m 755 enclave-java "$FAKE_JAVA_HOME/bin/java"

    # This script owns enclave-env.sh outright and never touches spark-env.sh.
    cat > "$RYA_ROOT/enclave-env.sh" <<EOF
#!/usr/bin/env bash
# Generated by Test_Gramine_SparkPi/build.sh - do not edit by hand.
# Sourced from \$SPARK_HOME/conf/spark-env.sh.

# Launch executors inside SGX enclaves. The wrapper forwards non-executor
# commands to the real JVM, so the Worker daemon itself still starts normally
# and can still fork - which it must, since forking executors is its whole job.
export JAVA_HOME=$FAKE_JAVA_HOME

# Where the real JVM lives. The wrapper cannot derive this from JAVA_HOME any
# more, because JAVA_HOME now points at the wrapper itself - deriving it there
# would make the wrapper call itself forever.
export RYA_REAL_JAVA=$JAVA_HOME/bin/java

# sgx | direct (Gramine LibOS, no SGX) | off (plain JVM, no Gramine)
export RYA_ENCLAVE_MODE=${RYA_ENCLAVE_MODE:-sgx}
EOF
    chmod +x "$RYA_ROOT/enclave-env.sh"
    echo "  enclave-env   : $RYA_ROOT/enclave-env.sh (mode=${RYA_ENCLAVE_MODE:-sgx})"
    echo "  launcher      : $FAKE_JAVA_HOME/bin/java"
fi

echo "=== done on $(hostname) ($ROLE) ==="
