#!/bin/bash

# ==============================================================================
# RYA scaling across nodes: 8 -> 16 -> 32 workers = 1 -> 2 -> 4 executors on each of the 8 worker nodes
#
# For every step the Worker daemons of every node are restarted with that many instances (one core and
# one executor each), so every node runs the same number of executors and nothing depends on how the
# Master would place 8 or 16 executors over 32 slots. At the end, also after an error or Ctrl-C, the
# nodes are put back to SPARK_WORKER_INSTANCES from spark-env.sh.
#
# Results: result_plot/result_scaling.csv.
# Options that are not explained here are explained in run_Rya_Jobs_Clusters.sh.
# ==============================================================================

# =============== [CONFIGURATION SECTION] ================
EXEC_MODE="sgx"
export VERIFY_ENCLAVES="true"     # sgx: verify-enclaves.sh in every step (it checks k executors per node)
export RE_BUILD="true"

export INPUT_DIRECTORY="/opt/rya/data/"
export INPUT_FILES="yellow_tripdata_20152026_Rya_Input_2^26.csv,Enron_Exploded_Rya_Input_2^26.csv"
export KEY_COLUMN_NAMES="pulocationid,Word"

# Executors per worker node, one step each. NUM_WORKERS of a step = this x number of worker nodes.
EXECUTORS_PER_NODE="1 2 4"

export OSORT_ALGO="bitonic"
export OCOMPACT_ALGO="orcompact"
export OSHUFFLE_ALGO="orshuffle"
export OHIST_METHOD="OHIST"
export BITONIC_BLOCK_KB="256"
export BATCH_SIZE="numUniqueKeys"
export ALPHA="2"

# "" = Rya MapReduce shuffle only (Figure 7). Reducer jobs can be added, e.g. ",globalsort,median,invertedindex".
export REDUCER_JOBS=""
export DOC_ID_COLUMN_INDEX="1"
export VALUE_COLUMN_INDEX="8"     # median only, an integer column (NY Taxi: 8); ignored by the other jobs

export SPARK_COMPRESSION="false"
# Spark's default 0.6 / 0.5 assigns 60% of the heap to Spark's own storage/execution pools, leaving
# only 40% for the algorithm's own arrays (a task materialises its whole partition as Java objects).
# We can manually assign the max memory for Spark, like 0.1 -> 10%, leaving 90% for the algorithm.
# Keep "false" to use Spark's own defaults (memory.fraction 0.6, storageFraction 0.5).
# Set it to "true" ONLY when a run dies with OutOfMemoryError.
export MANUALLY_SET_SPARK_MEMORY="false"
export SPARK_MEMORY_FRACTION="0.1"
export SPARK_MEMORY_STORAGE_FRACTION="0.5"
# MEMORY_MONITOR - "true" prints [5] MEMORY BREAKDOWN at the end of every repetition: a sampler thread in
# every executor (every 250 ms, -DMEM_PROBE_MS) records where the memory went - Java heap, Spark's pools,
# Netty, the JVM's reservations and, in sgx, Gramine. Off by default: the thread costs a little CPU.
export MEMORY_MONITOR="false"
export STORE_IN_CACHE="false"
export CHECK_CORRECTNESS="false"
export SAVE_RESULT="false"
export REPETITIONS="1"            # 4 = 1 warm-up + median of 3
export SLEEPING_TIME="20000"
# --------------------------------------------------------


# ===================================================================
# Start Running Experiment
# ===================================================================
source "$(dirname "${BASH_SOURCE[0]}")/cmds_Rya_Jobs_Clusters.sh"

# Restart the Worker daemons of every node with $1 instances and wait until the Master sees all of them.
# spark-env.sh sets SPARK_WORKER_INSTANCES, which start-worker.sh would read, so the instances are
# started one by one the way start-worker.sh starts them.
set_executors_per_node() {
    local k=$1 n=$(( $1 * ${#WORKERS[@]} )) state=""
    all_workers "$SPARK_HOME/sbin/stop-worker.sh > /dev/null; for i in \$(seq $k); do $SPARK_HOME/sbin/spark-daemon.sh start org.apache.spark.deploy.worker.Worker \$i --webui-port \$((8080 + i)) spark://$MASTER_IP:7077 > /dev/null; done" \
        || die "Restarting the Worker daemons failed."
    for _ in $(seq 60); do
        state="$(curl -s "http://$MASTER_IP:8080/json/" | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["aliveworkers"], d["cores"])')"
        [[ "$state" == "$n $n" ]] && { echo "  [✓] $k executor(s) on each of ${#WORKERS[@]} worker nodes: $n Worker daemons alive"; return 0; }
        sleep 5
    done
    die "Expected $n alive Worker daemons with $n cores, the Master reports '$state' (alive, cores)."
}
DEFAULT_PER_NODE="$(sed -n 's/^export SPARK_WORKER_INSTANCES=//p' "$SPARK_HOME/conf/spark-env.sh")"

echo -e "\n===================================================================="
echo "0. Copying Input Files to All Workers..."
sync_inputs "$INPUT_FILES" "$KEY_COLUMN_NAMES"
echo "===================================================================="

echo -e "\n===================================================================="
echo "1. Building RyaJobs.jar and Copying it to All Nodes..."
build_and_distribute_jar
echo "===================================================================="

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^}..."
prepare_mode
echo "===================================================================="

# RyaJobs appends to result_plot/result.csv: start this experiment with an empty one.
[[ -f result_plot/result.csv ]] && mv result_plot/result.csv "result_plot/result_before_scaling_$(date +%m%d-%H%M).csv"
trap 'echo -e "\nRestoring $DEFAULT_PER_NODE executor(s) per node ..."; set_executors_per_node "$DEFAULT_PER_NODE"' EXIT

for k in $EXECUTORS_PER_NODE; do
    workers=$(( k * ${#WORKERS[@]} ))
    echo -e "\n===================================================================="
    echo "3. $workers workers = $k executor(s) per worker node"
    echo "   Input Files: $INPUT_FILES"
    echo "   Reducer Jobs: ${REDUCER_JOBS:-"Skip Reducer Jobs (Only Rya MapReduce Shuffle)"}"
    echo "===================================================================="
    clean_spark_local
    set_executors_per_node "$k"
    check_cluster "$workers"
    run_rya "$INPUT_FILES" "$KEY_COLUMN_NAMES" "$REDUCER_JOBS" "$workers" || echo "  [!] $workers workers: driver exit code $?"
done

mv result_plot/result.csv result_plot/result_scaling.csv
echo -e "\nDone. The three steps are in result_plot/result_scaling.csv (one Median row per dataset and worker count)."
