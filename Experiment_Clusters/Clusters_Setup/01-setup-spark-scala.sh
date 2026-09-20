#!/usr/bin/env bash
# =============================================================================
# Rya cluster setup 1/2: Spark configuration and shell environment.
#
#     ./01-setup-spark-scala.sh
#
# Run on EVERY node, after 00-install-prereqs.sh. Installs nothing and touches
# no package: it only writes configuration. Topology comes from master.txt
# / workers.txt next to this script, so the command is identical everywhere;
# the script works out whether it is the master by comparing its own address
# against master.txt.
#
# Owns, and fully regenerates on every run:
#   ~/.bashrc            the "rya cluster env" block
#   $SPARK_HOME/conf/spark-env.sh
#   $SPARK_HOME/conf/spark-defaults.conf
#   $SPARK_HOME/conf/workers            (master only)
#
# Idempotent.
# =============================================================================

set -euo pipefail

# --- What 00 installed -------------------------------------------------------
# Paths and version pins come from 00-install-prereqs.sh rather than being
# repeated here. Two copies of a path is how a version bump ends up applied on
# one side only, with the mismatch surfacing much later as a build failure.
PREREQS="/opt/rya/prereqs.env"
[[ -f "$PREREQS" ]] || {
    echo "ERROR: $PREREQS not found - run ./00-install-prereqs.sh on this node first." >&2
    exit 1
}
# shellcheck disable=SC1090
. "$PREREQS"

for v in SPARK_VERSION SPARK_DIR SBT_DIR JDK_HOME RYA_ROOT; do
    [[ -n "${!v:-}" ]] || { echo "ERROR: $v missing from $PREREQS; re-run 00." >&2; exit 1; }
done

# --- Ports -------------------------------------------------------------------
# Pinned so a connectivity failure names a known port instead of a random one.
MASTER_PORT=7077; WEBUI_PORT=8080; DRIVER_PORT=7078; BLOCKMGR_PORT=7079

# --- Resource budget ---------------------------------------------------------
# Tune once, then freeze: these values are part of the experimental environment
# and must be identical across all arms.
#
# EPC budget per worker node, measured: ~127 GiB, as two ~64 GiB per-socket
# sections. Enclave creation was measured to scale linearly with enclave_size
# (8G/18.6s, 32G/62.7s, 128G/246s), the sizes of concurrent enclaves add up
# against the EPC rather than being virtual reservations.
#
# Four executors per node, each its own enclave:
#
#   4 x 32 GiB enclave = 128 GiB EPC
#
# EXECUTOR_MEM is the executor heap (-Xmx). It shares the 32G enclave with
# everything else the JVM and Gramine map - metaspace, code cache, direct
# buffers, thread stacks and native allocations - so it has to stay well below
# the enclave size.
#
# Measured with tune-executor-memory.sh at 4 concurrent 32G enclaves, JDK 17,
# executor flag -XX:ActiveProcessorCount=2 (see run-sparkpi.sh):
#   24g 4/4 147.9s   25g 4/4 150.8s   26g 4/4 153.4s   27g 4/4 155.8s
#   28g 4/4 162.3s   29g 4/4 185.5s   30g 0/4
# Without that flag the JVM sizes its GC thread pools for all 160 host CPUs and
# the ceiling drops to 22g (23g fails with "Could not allocate compressed class
# space").
#
# 29g still starts but its time jumps by 23 s, so 28g is the last clean point.
# That test only pre-touches the heap; a real executor also fills Netty direct
# buffers (up to 2g), grows metaspace and runs far more threads. 25g keeps
# ~3 GiB below 28g.
EXECUTOR_MEM="25g"

# DRIVER_MEM is the driver heap. It matters for jobs that bring data back to
# the driver: Rya's PageRank collects the whole graph there, and
# checkCorrectness collects every key. RyaJobs sets spark.driver.maxResultSize
# to 0, so the heap is the only limit.
#
# It is written to spark-defaults.conf as spark.driver.memory. spark-submit
# turns that into -Xmx when the driver runs natively; run-sparkpi.sh starts the
# driver JVM itself, the only way to run it inside an enclave, and reads the
# same setting. The cross-node Rya and baseline run scripts must give their
# drivers this heap too.
#
# The driver enclave on the master is 128G (build.sh).
DRIVER_MEM="96g"

# One core per executor, i.e. one core per Rya worker.
#
# Rya partitions with HashPartitioner(numWeavers), so numWeavers is the task
# count: 32 weavers means exactly 32 tasks. A task occupies one core slot, so
# with 8 cores per executor a single executor could accept 8 tasks and eight
# Rya workers would end up sharing one enclave. The job would still finish and
# still be correct, and the per-worker isolation the threat model depends on
# would be gone with nothing in the output to say so. One core makes
# one worker = one executor = one enclave a property of the configuration
# rather than something to hope the scheduler does.
#
# It also matches what the single-node runs already measured: RyaJobs uses
# local[SPARK_CORES] with SPARK_CORES = NUM_WORKERS, so a worker has always
# been one thread on one core. Keeping that makes the old and new numbers
# comparable.
#
# The cost is CPU utilisation: 8 nodes x 4 executors x 1 core = 32 of the
# ~1280 hardware threads available. That is fine for a controlled comparison,
# where what matters is that every arm gets identical resources, not that the
# machines are saturated. Raise this only if a run turns out to be too slow to
# fit the lease, and then re-run every arm.
EXECUTOR_CORES="1"
WORKER_INSTANCES="4"

# --- Topology ----------------------------------------------------------------
# Read master & workers IPs
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
read_hosts() { sed -e 's/#.*//' -e 's/\r$//' -e '/^[[:space:]]*$/d' "$1"; }

for f in master.txt workers.txt; do
    [[ -f "${SCRIPT_DIR}/$f" ]] || { echo "ERROR: ${SCRIPT_DIR}/$f not found" >&2; exit 1; }
done

MASTER_IP="$(read_hosts "${SCRIPT_DIR}/master.txt" | head -1)"
[[ -n "$MASTER_IP" ]] || { echo "ERROR: master.txt is empty" >&2; exit 1; }

# Local address on the interface that routes to the master. Correct on the
# master itself too.
LOCAL_IP="$(ip -4 route get "$MASTER_IP" | grep -oP 'src \K\S+' | head -1)"
[[ -n "$LOCAL_IP" ]] || { echo "ERROR: no local address routes to $MASTER_IP" >&2; exit 1; }

if [[ "$LOCAL_IP" == "$MASTER_IP" ]]; then
    ROLE="master"
else
    ROLE="worker"
    read_hosts "${SCRIPT_DIR}/workers.txt" | grep -qx "$LOCAL_IP" \
        || echo "WARNING: $LOCAL_IP is not in workers.txt; start-workers.sh will skip it"
fi

echo "=== Rya setup 1/2 | $(hostname) | $ROLE $LOCAL_IP | master $MASTER_IP | Spark $SPARK_VERSION ==="

# --- RPC authentication secret -----------------------------------------------
# Every arm sets spark.network.crypto.enabled (AES on RPC and shuffle traffic),
# which requires spark.authenticate. A standalone cluster has no way to hand out
# a per-application secret, so the Master, every Worker and every driver must
# share one: a driver cannot even register with a Master that does not
# authenticate, and executors get the secret from the Worker that launches them.
# Generated once on the master; sync_workers carries it to the workers with the
# rest of this folder. Keep it out of git.
SECRET_FILE="${SCRIPT_DIR}/spark-auth.secret"
if [[ ! -s "$SECRET_FILE" ]]; then
    [[ "$ROLE" == "master" ]] || {
        echo "ERROR: $SECRET_FILE not found. Run this script on the master first, then sync_workers." >&2
        exit 1
    }
    (umask 077; openssl rand -hex 32 > "$SECRET_FILE")
fi
AUTH_SECRET="$(cat "$SECRET_FILE")"

# --- Shell environment -------------------------------------------------------
# The block is deleted and rewritten on every run, never appended only when
# absent. An append-if-absent guard keys on the marker, so a node that already
# ran an earlier version of this script keeps its stale block forever and every
# later change to the environment is skipped without a word. That is how sbt
# once disappeared: the apt package was removed, /opt/sbt was installed, and
# the PATH entry pointing at it was never written because the marker was
# already there.
MARKER_BEGIN="# >>> rya cluster env >>>"
MARKER_END="# <<< rya cluster env <<<"
touch ~/.bashrc
sed -i "/^${MARKER_BEGIN}\$/,/^${MARKER_END}\$/d" ~/.bashrc
cat >> ~/.bashrc <<EOF
$MARKER_BEGIN
# One JDK (17) for Spark, Rya_Jobs and Client_Data_Process.
export JAVA_HOME=$JDK_HOME
export SPARK_HOME=$SPARK_DIR
export RYA_ROOT=$RYA_ROOT
export SBT_HOME=$SBT_DIR
# sbt first: an apt-installed sbt would otherwise shadow the pinned one.
export PATH=\$SBT_HOME/bin:\$PATH:\$SPARK_HOME/bin:\$SPARK_HOME/sbin
export SPARK_LOCAL_IP=$LOCAL_IP
$MARKER_END
EOF

# --- spark-env.sh ------------------------------------------------------------
# SPARK_LOCAL_IP is the one setting that must not be left to Spark's guesswork:
# these nodes have five interfaces, four of them DOWN plus a floating IP, and
# binding to the wrong one makes executors unable to reach the driver.
cat > "$SPARK_DIR/conf/spark-env.sh" <<EOF
#!/usr/bin/env bash
# Generated by 01-setup-spark-scala.sh - do not edit by hand.
export JAVA_HOME=$JDK_HOME
export SPARK_LOCAL_IP=$LOCAL_IP
export SPARK_MASTER_HOST=$MASTER_IP
export SPARK_MASTER_PORT=$MASTER_PORT
export SPARK_MASTER_WEBUI_PORT=$WEBUI_PORT
export SPARK_WORKER_INSTANCES=$WORKER_INSTANCES
export SPARK_WORKER_CORES=$EXECUTOR_CORES
export SPARK_WORKER_MEMORY=$EXECUTOR_MEM

# Under Gramine every file and socket an enclave opens costs a descriptor in the UNTRUSTED host
# process, and that process keeps the soft RLIMIT_NOFILE of the shell that started it (1024 in a
# login shell). The JVM cannot fix it from inside: -XX:+MaxFDLimit raises only Gramine's emulated
# limit, never the host's. The Worker daemons pass this limit on to the executor enclaves they
# launch, so it has to be right here, before start-all.sh.
_h="\$(ulimit -Hn)"; [ "\$_h" = unlimited ] && _h=1048576; ulimit -n "\$_h" 2>/dev/null || true

# Enclave settings live in their own file, owned by Test_Gramine_SparkPi/build.sh.
# This script regenerates spark-env.sh from scratch every run, so anything
# appended here would be silently lost - and losing it would make executors
# quietly fall back to plain JVMs while the job still succeeds. Sourcing a
# separate file keeps the two concerns apart and makes both scripts safe to
# re-run in any order.
[ -f $RYA_ROOT/enclave-env.sh ] && . $RYA_ROOT/enclave-env.sh
EOF
chmod +x "$SPARK_DIR/conf/spark-env.sh"

# --- spark-defaults.conf -----------------------------------------------------
cat > "$SPARK_DIR/conf/spark-defaults.conf" <<EOF
# Generated by 01-setup-spark-scala.sh - do not edit by hand.
spark.master                spark://${MASTER_IP}:${MASTER_PORT}

# Driver runs on the master; both must be the PRIVATE address, never the
# floating IP, or executors cannot call back.
spark.driver.host           ${MASTER_IP}
spark.driver.bindAddress    ${MASTER_IP}
spark.driver.port           ${DRIVER_PORT}
spark.blockManager.port     ${BLOCKMGR_PORT}

spark.driver.memory         ${DRIVER_MEM}
spark.executor.memory       ${EXECUTOR_MEM}
spark.executor.cores        ${EXECUTOR_CORES}

# Shuffle spill on the local NVMe, not the default /tmp, so shuffle I/O is
# measured against real disk consistently on every node.
spark.local.dir             /var/tmp/spark-local

spark.serializer            org.apache.spark.serializer.KryoSerializer

# Read by the Master and Worker daemons too; see "RPC authentication secret".
spark.authenticate          true
spark.authenticate.secret   ${AUTH_SECRET}

# Event logging must stay OFF for anything that runs inside an enclave.
# Spark asks Hadoop to chmod the log file; with no native-hadoop library
# Hadoop forks /bin/chmod, sys.disallow_subprocesses rejects the fork, and
# because it happens inside SparkContext.<init> the context fails to
# initialise outright. RyaJobs collects its metrics through a custom
# SparkListener, which needs no external process, so nothing is lost.
spark.eventLog.enabled      false
EOF

# --- conf/workers (master only) ----------------------------------------------
# start-workers.sh reads this to decide where to launch worker daemons.
if [[ "$ROLE" == "master" ]]; then
    read_hosts "${SCRIPT_DIR}/workers.txt" > "$SPARK_DIR/conf/workers"
fi

# --- Verification ------------------------------------------------------------
echo
JAVA_REPORTED="$("$JDK_HOME/bin/java" -version 2>&1 | head -1)"
JDK_MAJOR="$(echo "$JAVA_REPORTED" | grep -oP '"\K[0-9]+' || echo '?')"
echo "java (JAVA_HOME) : $JAVA_REPORTED"
echo "sbt              : $("$SBT_DIR/bin/sbt" --script-version 2>/dev/null || echo unknown)"

# What a NEW login shell will resolve, which is what actually builds Rya_Jobs.
# It cannot be checked with `command -v sbt`, because this script exports its
# own PATH and that would pass even when ~/.bashrc never got the entry. It also
# cannot be checked with `bash -ic`: an interactive bash tries to take over the
# terminal's process group, gets stopped by SIGTTOU when started from a script,
# and then never dies to timeout's SIGTERM because a stopped process does not
# run signal handlers. So the block just written is evaluated on its own, in a
# non-interactive subshell starting from the distro's default PATH.
DEFAULT_PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
LOGIN_SBT="$(sed -n "/^${MARKER_BEGIN}\$/,/^${MARKER_END}\$/p" ~/.bashrc \
    | PATH="$DEFAULT_PATH" /bin/bash -c '. /dev/stdin >/dev/null 2>&1; command -v sbt' \
    || true)"
echo "sbt after login  : ${LOGIN_SBT:-(none)}"
[[ "$LOGIN_SBT" == "$SBT_DIR/bin/sbt" ]] || {
    echo "  ERROR: a new login shell would not resolve sbt to $SBT_DIR/bin/sbt." >&2
    echo "         Inspect the '$MARKER_BEGIN' block in ~/.bashrc." >&2
    exit 1
}

echo "SUMMARY: $(hostname) | $ROLE | local $LOCAL_IP | master $MASTER_IP | spark $SPARK_VERSION | jdk$JDK_MAJOR | driver $DRIVER_MEM | heap $EXECUTOR_MEM x $WORKER_INSTANCES workers x $EXECUTOR_CORES core"
echo "=== 1/2 done. Run 'source ~/.bashrc', then ./02-setup-sgx-gramine.sh ==="
