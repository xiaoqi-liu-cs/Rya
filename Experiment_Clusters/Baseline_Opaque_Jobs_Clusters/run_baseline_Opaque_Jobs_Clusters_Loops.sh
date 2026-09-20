#!/bin/bash

# ==============================================================================
# Baseline Opaque Config & Run -- cross-node, several groups of experiments in a row
#   driver on the master, NUM_WORKERS executors (= reducers) on the workers
#
# Run on the master, with the Spark cluster already started ($SPARK_HOME/sbin/start-all.sh).
# ==============================================================================

# =============== [CONFIGURATION SECTION] ================
# -------------- [Configure Execution Mode] --------------
# Execution Mode Selection: "native" (no gramine), "direct" (gramine-direct), or "sgx" (gramine-sgx)
# Applies to the driver on the master AND to every executor on the workers.
EXEC_MODE="sgx"

# --------------------- [re-build?] ----------------------
# Only rebuild java .jar on the master. It is copied to every node either way,
# and the driver manifest is only re-signed when its template changes.
export RE_BUILD="true"
# --------------------------------------------------------

# ------------------ [Configure Input & Jobs Groups] -------------------
# Every node reads its input from its own disk, so the files are copied from the master
# to the same path on every worker before the run (skipped when already identical).
# Must be under /opt/rya for direct/sgx: the only data path the enclaves mount.
export INPUT_DIRECTORY="/opt/rya/data/"

# Groups run in this order, each in its own driver JVM (in sgx: its own 128G driver enclave, ~7 min).
# The jobs of one group run one after another in that driver, each with a new SparkContext (new
# executor enclaves, ~2.5 min) and all in the group's log.txt. A job that aborts ends its group, so the
# jobs most likely to succeed come first.
# Run a subset without editing this file:  GROUP_IDS="5 6" ./run_baseline_Opaque_Jobs_Clusters_Loops.sh
GROUP_IDS="${GROUP_IDS:-1 2 3 4 5 6}"

# A crashed group is retried until it has run MAX_RETRIES times in total.
export MAX_RETRIES="3"

# --- Group 1 Configuration ---
export INPUT_FILES1="Enron_Exploded_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES1="Word"
export REDUCER_JOBS1=",histogram,globalsort"
export OPAQUE_LOCAL_SORT1="IntraSort"        # Oblivious only if you have OM hardware mentioned in Opaque's paper.
export EXECUTORS_PER_NODE1="1 2 4"

# --- Group 2 Configuration ---
export INPUT_FILES2="yellow_tripdata_20152026_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES2="pulocationid"
export REDUCER_JOBS2=",histogram,globalsort"
export OPAQUE_LOCAL_SORT2="IntraSort"        # Oblivious only if you have OM hardware mentioned in Opaque's paper.
export EXECUTORS_PER_NODE2="1 2 4"

# --- Group 3 Configuration ---
export INPUT_FILES3="pokec-relations_Rya_Input.csv"
export KEY_COLUMN_NAMES3="source_node"
export REDUCER_JOBS3="pagerank"
export OPAQUE_LOCAL_SORT3="IntraSort"        # Oblivious only if you have OM hardware mentioned in Opaque's paper.
export EXECUTORS_PER_NODE3="1 2 4"

# --- Group 4 Configuration (same data as Group 1, OsortWhole) ---
export INPUT_FILES4="Enron_Exploded_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES4="Word"
export REDUCER_JOBS4=",histogram,globalsort"
export OPAQUE_LOCAL_SORT4="OsortWhole"       # Oblivious without OM.
export EXECUTORS_PER_NODE4="1 2 4"

# --- Group 5 Configuration (same data as Group 2, OsortWhole) ---
export INPUT_FILES5="yellow_tripdata_20152026_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES5="pulocationid"
export REDUCER_JOBS5=",histogram,globalsort"
export OPAQUE_LOCAL_SORT5="OsortWhole"       # Oblivious without OM.
export EXECUTORS_PER_NODE5="1 2 4"

# --- Group 6 Configuration (same data as Group 3, OsortWhole) ---
export INPUT_FILES6="pokec-relations_Rya_Input.csv"
export KEY_COLUMN_NAMES6="source_node"
export REDUCER_JOBS6="pagerank"
export OPAQUE_LOCAL_SORT6="OsortWhole"       # Oblivious without OM.
export EXECUTORS_PER_NODE6="1 2 4"

# ----------------------------------------------------------------------

# ------------------ [Configure Opaque] ------------------
# Opaque (NSDI'17)
# The whole layout follows from N and the worker count: r = the smallest multiple of lcm(s,2) that
# is >= ceil(N/s) and >= 2(s-1)^2, and the padding is exactly s*r - N dummies.
# The oblivious memory (Sec. 3.2) is configured below, it change the algorithm when OPAQUE_LOCAL_SORT=IntraSort.
#
# OPAQUE_LOCAL_SORT picks the method for ColumnSort:
#   QuickSortWhole - Sec. 5.1.1, "sort using quickSort". One column is assumed to fit in the OM. Default, cheapest, most favourable to Opaque.
#   IntraSort      - Sec. 5.1.1, "bitonicSort over the quickSort blocks". Cut the column into OM-sized blocks, quicksort each, then merge
#                    them through a bitonic network. Driven by OM_SIZE_RECORDS below.
#   OsortWhole     - Use bitonicSort for the whole column, realize the data-oblivious without OM.
# 
# Notice: QuickSortWhole/IntraSort are secure with the hardware OM mentioned in the Opaque paper,
# Without the hardware OM, QuickSortWhole/IntraSort are insecure, use OsortWhole instead!
# Per-group OPAQUE_LOCAL_SORT<N> above overrides this; it is only the fallback.
export OPAQUE_LOCAL_SORT="IntraSort"

# OM_SIZE_RECORDS is the size of the oblivious memory (Opaque Sec. 3.2), counted in RECORDS.
#   0  = the OM holds a whole column, so "IntraSort" behaves exactly like "QuickSortWhole".
#   n  = a comparator holds TWO blocks at once (Sec. 5.1.1), so one block is n / 2 records.
# To reproduce Opaque's own Fig. 10b optimum (a 40 MB block, i.e. an 80 MB OM), divide by the
# NY_Taxi record size: at ~128 B/record that is OM_SIZE_RECORDS = 80*1048576/128 = 655,360.
# Recommend: 2^19 = 524288
export OM_SIZE_RECORDS="524288"

# Oblivious primitives, used by OsortWhole and by the IntraSort merge network (same meaning as in Rya).
# Can choose "bitonic", "bucket", and "bucket_strict".
export OSORT_ALGO="bitonic"
# Choose "orcompact" or "tight"
export OCOMPACT_ALGO="orcompact"

# Cache-blocking budget for ONE bitonic block, in KB (0 disables), only read when OPAQUE_LOCAL_SORT="OsortWhole".
export BITONIC_BLOCK_KB="256"
# --------------------------------------------------------

# ------------------ [Other Configure] -------------------
# sgx only: also run ../Test_Gramine_SparkPi/verify-enclaves.sh during the run and append its
# report to the run's log (needs NUM_WORKERS = 32, i.e. 4 executors on every worker node).
export VERIFY_ENCLAVES="false"
# Spark switches its payload compressors on by default (spark.shuffle.compress, spark.shuffle.spill.compress and spark.broadcast.compress),
# and it compresses a block BEFORE encrypting it, so the ciphertext LENGTH  is not oblivious and depends on key distribution.
# We therefore keep compression OFF.
export SPARK_COMPRESSION="false"   # "true" restores Spark default compression.
# Better to set these 3 to be "false" to avoid ".persist(StorageLevel.MEMORY_AND_DISK_SER)" when doing performence comparison
export STORE_IN_CACHE="false"      # Set to "true" trigger the ".persist(StorageLevel.MEMORY_AND_DISK_SER)" and store the result for futher use.
# The "STORE_IN_CACHE" will automatically set to be "true" when any of the following 2 is "true".
export CHECK_CORRECTNESS="false"   # Set to "true" to verify correctness of our algorithm.
export SAVE_RESULT="false"         # Set to "true" to save the result to Reducer_Results/ (per-reducer files: /opt/rya/results/ on each worker)
# REPETITIONS - TOTAL number of runs per experiment.
# The FIRST repetition is a WARM-UP, run #1 is reliably slower.
# So the median is taken over (REPETITIONS - 1) measured runs:
#     REPETITIONS=4  ->  1 warm-up + 3 measured, median of 3   <- recommended
#     REPETITIONS=2  ->  1 warm-up + 1 measured, median = that single run
#     REPETITIONS=1  ->  no warm-up; the single run IS the measured run
# Every repetition has its own SparkContext, so in sgx mode each one first waits
# for all executor enclaves to be created (minutes; not part of the measured time).
export REPETITIONS="4"
# Allow system to sleep while release memory between every repetition,
# otherwise, it's easy to get OOM and killed by system when memory is not enough.
export SLEEPING_TIME="20000"       # Milliseconds, here "3000" -> 3s
# --------------------------------------------------------

# ------------------ [Configure Memory] ------------------
# Heaps are cluster-wide settings in $SPARK_HOME/conf/spark-defaults.conf
# (Clusters_Setup/01-setup-spark-scala.sh), identical for every arm:
#   driver   spark.driver.memory   = 96g  (128G driver enclave on the master)
#   executor spark.executor.memory = 25g  (32G enclave per executor)
#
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
# --------------------------------------------------------



# ===================================================================
# Start Running Experiment
# ===================================================================
source "$(dirname "${BASH_SOURCE[0]}")/cmds_baseline_Opaque_Jobs_Clusters.sh"

# Restart the Worker daemons of every node with $1 instances and wait until the Master sees all of them.
set_executors_per_node() {
    local k=$1 n=$(( $1 * ${#WORKERS[@]} )) state=""
    all_workers "$SPARK_HOME/sbin/stop-worker.sh > /dev/null; for i in \$(seq $k); do $SPARK_HOME/sbin/spark-daemon.sh start org.apache.spark.deploy.worker.Worker \$i --webui-port \$((8080 + i)) spark://$MASTER_IP:7077 > /dev/null; done" \
        || die "Restarting the Worker daemons failed."
    for _ in $(seq 60); do
        state="$(curl -s "http://$MASTER_IP:8080/json/" | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["aliveworkers"], d["cores"])')"
        [[ "$state" == "$n$n" ]] && { echo "  [✓] $k executor(s) on each of ${#WORKERS[@]} worker nodes: $n Worker daemons alive"; return 0; }
        sleep 5
    done
    die "Expected $n alive Worker daemons with $n cores, the Master reports '$state' (alive, cores)."
}

DEFAULT_PER_NODE="$(sed -n 's/^export SPARK_WORKER_INSTANCES=//p' "$SPARK_HOME/conf/spark-env.sh")"
# Ensure the cluster restores original worker counts upon unexpected EXIT/Ctrl+C
trap 'echo -e "\nRestoring $DEFAULT_PER_NODE executor(s) per node ..."; set_executors_per_node "$DEFAULT_PER_NODE"' EXIT

echo -e "\n===================================================================="
echo "0. Checking the Cluster, then Copying Input Files of All Groups to All Workers..."
# Iterate through configured GROUP_IDS to sync every required file exactly once.
for g in $GROUP_IDS; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    sync_inputs "${!var_files}" "${!var_keys}"
done
echo "All Input Files validated successfully."
echo "===================================================================="

echo -e "\n===================================================================="
echo "1. Building OpaqueJobs.jar and Copying it to All Nodes..."
build_and_distribute_jar
echo "===================================================================="

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^}..."
prepare_mode
echo "===================================================================="

# Initialize an empty result tracking file
[[ -f result_plot/result.csv ]] && mv result_plot/result.csv "result_plot/result_before_loops_$(date +%m%d-%H%M).csv"

# [Outer Loop: Iterate over multiple Groups]
for g in $GROUP_IDS; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    var_jobs="REDUCER_JOBS$g"
    var_execs="EXECUTORS_PER_NODE$g"
    var_validx="VALUE_COLUMN_INDEX$g"
    
	# Extract settings indirectly to avoid deep copying redundancies.
    CURRENT_GROUP_FILES="${!var_files}"
    CURRENT_GROUP_KEYS="${!var_keys}"
    CURRENT_GROUP_JOBS="${!var_jobs}"
    CURRENT_GROUP_EXECUTORS="${!var_execs}"
    var_olsort="OPAQUE_LOCAL_SORT$g"
    export OPAQUE_LOCAL_SORT="${!var_olsort}"

    echo -e "\n===================================================================="
    echo ">>> Starting Complete Group Run $g"
    echo ">>> Passing Complete Files: $CURRENT_GROUP_FILES"
    echo ">>> Passing Complete Jobs: ${CURRENT_GROUP_JOBS:-"Shuffle-Only"}"
    echo ">>> Current VALUE_COLUMN_INDEX: $VALUE_COLUMN_INDEX | OPAQUE_LOCAL_SORT: $OPAQUE_LOCAL_SORT"
    echo "===================================================================="

    # [Inner Loop: Iterate over Scaling Stages]
    for k in $CURRENT_GROUP_EXECUTORS; do
        workers=$(( k * ${#WORKERS[@]} ))
        
        echo -e "\n--------------------------------------------------------------------"
        echo ">>> Scaling Step for Group $g: $workers workers ($k executor(s) per node)"
        echo "--------------------------------------------------------------------"
        
		# Ensure fresh local state before dynamically restructuring the executors.
        clean_spark_local
        set_executors_per_node "$k"
        check_cluster "$workers"

        CURRENT_RETRY=0
        JOB_SUCCESS=false

		# Retry Guard Loop (preserves reliability mechanism from original loops script)
        while [ $CURRENT_RETRY -lt $MAX_RETRIES ]; do
            if [ $CURRENT_RETRY -gt 0 ]; then
                echo "     [Retry] Attempt $((CURRENT_RETRY + 1)) of $MAX_RETRIES for Group $g with $workers workers..."
            fi

			# Run experiment with run_opaque command
            run_opaque "$CURRENT_GROUP_FILES" "$CURRENT_GROUP_KEYS" "$CURRENT_GROUP_JOBS" "$workers"
            EXIT_CODE=$?

            if [ $EXIT_CODE -eq 0 ]; then
                echo "     [✓] Group $g with $workers workers completed successfully!"
                JOB_SUCCESS=true
                break
            else
                echo "     [Warning] Group $g ($workers workers) crashed with exit code $EXIT_CODE."
                CURRENT_RETRY=$((CURRENT_RETRY + 1))

                TIMESTAMP=$(date +"%Y-%m-%d %H:%M:%S")
                echo "CRASHED, Group_$g, Workers:$workers, Retry:$CURRENT_RETRY, ExitCode:$EXIT_CODE, $TIMESTAMP" >> "$PWD/result_plot/result.csv"

                if [ $CURRENT_RETRY -lt $MAX_RETRIES ]; then
                    echo "     Cleaning Spark temporary directories and sleeping for 60s..."
                    clean_spark_local
                    sleep 60
                fi
            fi
        done

        if [ "$JOB_SUCCESS" = false ]; then
            echo "[Error] Group $g failed completely at scale step $workers. Skipping to the next step..."
            echo "FATAL, Group_$g, Workers:$workers failed to complete after all retries." >> "$PWD/result_plot/result.csv"
            clean_spark_local
            sleep 10
        fi
        
		# Post-scaling step pause to ensure safe enclave lifecycle shutdown.
        sleep 10
    done
done

echo -e "\n===================================================================="
echo "All Experiment Groups and Scaling execution finished."
echo "Check result_plot/result.csv for output status."
echo "===================================================================="


echo -e "\n===================================================================="
echo ">>> Opaque Jobs Complete."
echo "===================================================================="