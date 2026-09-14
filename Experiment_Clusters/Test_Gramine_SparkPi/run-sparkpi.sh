#!/usr/bin/env bash
# =============================================================================
# Run SparkPi with the DRIVER inside an SGX enclave on the master. Executors run
# on the worker nodes, inside or outside enclaves according to RYA_ENCLAVE_MODE
# in /opt/rya/enclave-env.sh (written by build.sh).
#
#     ./run-sparkpi.sh sgx      # driver in an enclave (the real test)
#     ./run-sparkpi.sh direct   # driver under Gramine but no SGX hardware
#     ./run-sparkpi.sh native   # no Gramine at all, for a timing baseline
#
# The Spark standalone cluster must already be running (start-all.sh).
#
# Note that this invokes org.apache.spark.deploy.SparkSubmit directly instead
# of the spark-submit shell script. spark-submit is bash that execs java, and
# the manifest sets sys.disallow_subprocesses = true; calling the class
# directly means the enclave never needs to fork.
# =============================================================================

set -euo pipefail

MODE="${1:-sgx}"

# SparkPi partition count. 100 partitions finish in about 2.4 s, which is far
# too short to inspect a running application - by the time the enclaves are all
# up the job is over. Pass a larger value (20000 takes minutes) when the run
# needs to stay alive long enough for verify-enclaves.sh to look at it.
PARTITIONS="${2:-100}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

SPARK_HOME="${SPARK_HOME:-/opt/spark}"
MASTER_IP="$(sed -e 's/#.*//' -e 's/\r$//' -e '/^[[:space:]]*$/d' \
    ../Clusters_Setup/master.txt | head -1)"
SPARK_LOCAL_IP="$(ip -4 route get "$MASTER_IP" | grep -oP 'src \K\S+' | head -1)"

# Driver heap: spark.driver.memory from spark-defaults.conf, i.e. DRIVER_MEM in
# 01-setup-spark-scala.sh. spark-submit would turn that setting into -Xmx; this
# script starts the JVM itself, so it applies it the same way. It has to fit the
# driver enclave that build.sh creates on the master.
DRIVER_MEM="$(awk '$1 == "spark.driver.memory" {print $2}' "$SPARK_HOME/conf/spark-defaults.conf" 2>/dev/null || true)"
if [[ -z "$DRIVER_MEM" ]]; then
    echo "ERROR: spark.driver.memory not found in $SPARK_HOME/conf/spark-defaults.conf." >&2
    echo "       Run Clusters_Setup/01-setup-spark-scala.sh on this node first." >&2
    exit 1
fi

EXAMPLES_JAR="$(ls "$SPARK_HOME"/examples/jars/spark-examples_2.12-*.jar | head -1)"
CLASSPATH="$SPARK_HOME/conf:$SPARK_HOME/jars/*"

# Total cores the cluster is currently offering, read from the standalone
# master. This is required for spark.scheduler.minRegisteredResourcesRatio to
# have any effect at all: StandaloneSchedulerBackend decides it has enough
# resources with
#
#     totalCoreCount >= totalExpectedCores * minRegisteredRatio
#
# and totalExpectedCores is spark.cores.max, which defaults to 0. With 0 on the
# right the test passes immediately no matter what the ratio is, so the ratio
# alone does nothing and the job starts on whichever single executor registered
# first. Reading it from the master keeps it correct when the worker or core
# counts change.
TOTAL_CORES="$(curl -s "http://${MASTER_IP}:8080/json/" 2>/dev/null \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["cores"])' 2>/dev/null || true)"
if [[ -z "$TOTAL_CORES" || "$TOTAL_CORES" == "0" ]]; then
    echo "ERROR: could not read core count from the master at ${MASTER_IP}:8080." >&2
    echo "       Is the cluster running? Start it with \$SPARK_HOME/sbin/start-all.sh" >&2
    exit 1
fi

# The -XX limits are required inside an enclave. A JVM
# derives its default maximum heap and its compressed-class-space reservation
# from the physical RAM it believes it has; inside the enclave that is the
# host's 125 GiB, far larger than the ELRANGE, and startup fails with
# "Could not allocate metaspace". These mirror the limits the existing
# single-node Rya runs already pass in run_Rya_Jobs.sh.
ARGS=(
    -cp "$CLASSPATH"
    -Xms1g
    "-Xmx${DRIVER_MEM}"
    -XX:+UseG1GC
    -XX:MaxMetaspaceSize=512m
    -XX:CompressedClassSpaceSize=512m
    -XX:ReservedCodeCacheSize=256m
    -XX:MaxDirectMemorySize=2g
    # Kryo and Spark reach into JDK internals. JDK 17 enforces module
    # encapsulation, so without these Spark 3.2 fails at startup with
    # IllegalAccessError (e.g. on sun.nio.ch.DirectBuffer).
    --add-opens=java.base/java.nio=ALL-UNNAMED
    --add-opens=java.base/sun.nio.ch=ALL-UNNAMED
    --add-opens=java.base/java.lang.invoke=ALL-UNNAMED
    --add-opens=java.base/java.util=ALL-UNNAMED
    --add-opens=java.base/java.lang=ALL-UNNAMED
    # Mutes the shutdown-time "rm" stack traces. The forks fail because
    # sys.disallow_subprocesses rejects them, Spark falls back to pure-Java
    # deletion and succeeds, so only the noise needs suppressing. Same file the
    # single-node Rya runs use.
    "-Dlog4j.configuration=file:${SCRIPT_DIR}/spark-log4j.properties"
    org.apache.spark.deploy.SparkSubmit
    --master "spark://${MASTER_IP}:7077"
    --class org.apache.spark.examples.SparkPi
    --conf "spark.driver.host=${SPARK_LOCAL_IP}"
    --conf "spark.driver.bindAddress=${SPARK_LOCAL_IP}"
    # The Spark UI is a Jetty server whose QueuedThreadPool spawns hundreds of
    # threads. Inside an enclave that hits Gramine's thread ceiling and kills
    # SparkContext initialisation with "unable to create native thread". The
    # single-node RyaJobs.scala already disables it for the same reason.
    # Placement is recoverable afterwards from the event log; see
    # check-placement.sh.
    --conf "spark.ui.enabled=false"
    # Event logging is fatal inside an enclave. Spark asks Hadoop to chmod the
    # log file, and with no native-hadoop library Hadoop forks /bin/chmod;
    # sys.disallow_subprocesses rejects the fork, and because this happens
    # inside SparkContext.<init> the whole context fails to initialise.
    # The single-node Rya runs never enabled it either - they collect metrics
    # through a custom SparkListener, which needs no external process.
    --conf "spark.eventLog.enabled=false"
    # Wait for every executor before starting the job. In standalone mode the
    # default ratio is 0.0, so Spark begins as soon as ONE executor registers.
    # Outside enclaves that is harmless - executors appear in a second. With
    # 32 GiB enclaves they take around 160 s each to create, without this every repetition would
    # start with a different, random number of executors and the timings would
    # not be comparable.
    --conf "spark.cores.max=${TOTAL_CORES}"
    --conf "spark.scheduler.minRegisteredResourcesRatio=1.0"
    --conf "spark.scheduler.maxRegisteredResourcesWaitingTime=600s"
    # Executor JVM flags, passed here rather than in spark-defaults.conf.
    #
    # -XX:ActiveProcessorCount=2: inside Gramine the JVM sees all 160 host CPUs
    # and sizes G1's worker, marking and refinement pools for them, about 230
    # threads. Their stacks and native allocations take up the fixed enclave
    # address space: with 4 x 32G enclaves on JDK 17 the largest heap that
    # started was 22g without this flag and 29g with it (tune-executor-memory.sh;
    # below that ceiling the JVM failed with "Could not allocate compressed class
    # space"). Each executor runs one task (spark.executor.cores=1), so two CPUs
    # cover the task thread plus GC and JIT. Keep it identical in every arm and
    # every mode, native included, and in tune-executor-memory.sh.
    --conf "spark.executor.extraJavaOptions=-XX:ActiveProcessorCount=2 -XX:+UseG1GC -XX:MaxMetaspaceSize=512m -XX:CompressedClassSpaceSize=512m -XX:ReservedCodeCacheSize=256m -XX:MaxDirectMemorySize=2g --add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.lang=ALL-UNNAMED -Dlog4j.configuration=file:/opt/rya/spark-log4j.properties"
    "$EXAMPLES_JAR" "$PARTITIONS"
)

echo "mode        : $MODE"
echo "partitions  : $PARTITIONS"
echo "cores.max   : $TOTAL_CORES  (waiting for all of them before starting)"
echo "driver host : $SPARK_LOCAL_IP"
echo "driver heap : $DRIVER_MEM"
echo "master      : spark://${MASTER_IP}:7077"
echo

LOG="run-${MODE}.log"

case "$MODE" in
    sgx)
        [[ -f sparkpi.manifest.sgx ]] || { echo "run ./build.sh first" >&2; exit 1; }
        { time gramine-sgx sparkpi "${ARGS[@]}"; } > "$LOG" 2>&1
        ;;
    direct)
        [[ -f sparkpi.manifest ]] || { echo "run ./build.sh first" >&2; exit 1; }
        { time gramine-direct sparkpi "${ARGS[@]}"; } > "$LOG" 2>&1
        ;;
    native)
        { time java "${ARGS[@]}"; } > "$LOG" 2>&1
        ;;
    *)
        echo "usage: $0 [sgx|direct|native]" >&2; exit 1
        ;;
esac
STATUS=$?

# Summarise from the captured log. With the event log disabled,
# check-placement.sh has nothing to read, so task placement is recovered from
# the driver's own "Finished task ... on <host>" lines instead.
echo
grep -E "^Pi is|^real" "$LOG" || true
echo
echo "tasks per host:"
grep -oP 'Finished task.* on \K[0-9.]+' "$LOG" | sort | uniq -c | sed 's/^/ /' \
    || echo "  (none - the job did not run)"

if [[ $STATUS -ne 0 ]]; then
    echo
    echo "FAILED (exit $STATUS). First error in $LOG:"
    grep -m3 -nE "ERROR|Exception|error:" "$LOG" | sed 's/^/  /'
fi
echo
echo "full log: $SCRIPT_DIR/$LOG"
exit $STATUS
