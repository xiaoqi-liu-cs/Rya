#!/bin/bash

# ==============================================================================
# RYA Protocol Config & Run -- cross-node, several groups of experiments in a row
#   driver on the master, NUM_WORKERS executors (= weavers = reducers) on the workers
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

# NUM_WORKERS = weavers = reducers = executors (1 core each, 4 per worker node), at most 32.
# Below 32 the standalone Master does not spread the executors evenly over the nodes;
# RyaJobs prints where they landed ("[Executors] ... 10.52.x.x x4 | ...").
# Optional per group: CHECK_CORRECTNESS<g> overrides CHECK_CORRECTNESS (see [Other Configure]).
# The check collects data to the 96g driver, which limits the sizes it can be enabled for:
#   shuffle / histogram / globalsort : keys only (2^29 keys = 2 GB)            -> any size
#   invertedindex                    : every <word, docID> posting (2n of them) -> 2^25 at most
#   median                           : every input record (~1.4 KB each)        -> 2^24 at most

# Groups run in this order, each in its own driver JVM (in sgx: its own 128G driver enclave, ~7 min).
# The jobs of one group run one after another in that driver, each with a new SparkContext (new
# executor enclaves, ~2.5 min) and all in the group's log.txt. A job that aborts ends its group, so the
# jobs most likely to succeed come first.
# Run a subset without editing this file:  GROUP_IDS="5 6" ./run_Rya_Jobs_Clusters_Loops.sh
GROUP_IDS="${GROUP_IDS:-1 2 3 4 5 6 7 8}"

# A crashed group is retried until it has run MAX_RETRIES times in total.
export MAX_RETRIES="1"

# ===== Phase 1: Rya shuffle only (REDUCER_JOBS="") =====
# --- Group 1 Configuration ---
export INPUT_FILES1="yellow_tripdata_20152026_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES1="pulocationid"
export REDUCER_JOBS1=""
export NUM_WORKERS1="32"
export CHECK_CORRECTNESS1="true"

# --- Group 2 Configuration ---
export INPUT_FILES2="yellow_tripdata_20152026_Rya_Input_2^28.csv"
export KEY_COLUMN_NAMES2="pulocationid"
export REDUCER_JOBS2=""
export NUM_WORKERS2="32"
export CHECK_CORRECTNESS2="true"

# --- Group 3 Configuration ---
export INPUT_FILES3="yellow_tripdata_20152026_Rya_Input_2^29.csv"
export KEY_COLUMN_NAMES3="pulocationid"
export REDUCER_JOBS3=""
export NUM_WORKERS3="32"
export CHECK_CORRECTNESS3="false"


# ===== Phase 2: reducer-side jobs. One group per dataset and check setting, so its jobs share one driver enclave =====
# --- Group 4 Configuration ---
export INPUT_FILES4="yellow_tripdata_20152026_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES4="pulocationid"
export REDUCER_JOBS4="histogram,globalsort"
export NUM_WORKERS4="32"
export CHECK_CORRECTNESS4="true"

# --- Group 5 Configuration ---
export INPUT_FILES5="yellow_tripdata_20152026_Rya_Input_2^28.csv"
export KEY_COLUMN_NAMES5="pulocationid"
export REDUCER_JOBS5="histogram,invertedindex,globalsort,median"
export NUM_WORKERS5="32"
export CHECK_CORRECTNESS5="false"

# --- Group 6 Configuration ---
export INPUT_FILES6="yellow_tripdata_20152026_Rya_Input_2^29.csv"
export KEY_COLUMN_NAMES6="pulocationid"
export REDUCER_JOBS6="histogram,invertedindex,globalsort,median"
export NUM_WORKERS6="32"
export CHECK_CORRECTNESS6="false"


# ===== Phase 3: small datasets (PageRank; full correctness checks of median and invertedindex) =====
# --- Group 7 Configuration ---
export INPUT_FILES7="pokec-relations_Rya_Input_2^24.csv"
export KEY_COLUMN_NAMES7="source_node"
export REDUCER_JOBS7="pagerank"
export NUM_WORKERS7="32"
export CHECK_CORRECTNESS7="true"

# --- Group 8 Configuration ---
export INPUT_FILES8="yellow_tripdata_20152026_Rya_Input_2^24.csv"
export KEY_COLUMN_NAMES8="pulocationid"
export REDUCER_JOBS8="median,invertedindex"
export NUM_WORKERS8="32"
export CHECK_CORRECTNESS8="true"

# Other real datasets:
#   INPUT_FILES="Enron_Exploded_Rya_Input_2^26.csv"  KEY_COLUMN_NAMES="Word"
# --------------------------------------------------------

# ---------------- [Configure Algorithms] ----------------
# Can choose "bitonic", "bucket", and "bucket_strict".
export OSORT_ALGO="bitonic"
# Choose "orcompact" or "tight"   # orcompact was tested to be faster
export OCOMPACT_ALGO="orcompact"
# Choose "orshuffle" or "bitonic" # orshuffle was tested to be faster
export OSHUFFLE_ALGO="orshuffle"

# OHIST_METHOD - which oblivious histogram to build on each weaver.
#   "OHIST"       Rya's Algorithms: Two O(n log^2 k) sorts per batch plus an O(n log k) butterfly,
#                 its cost GROWS with the number of distinct keys k.
#   "Sort+Align"  One O(n log^2 n) sort over the whole partition, then OALIGN. Cost is INDEPENDENT of k.
# RECOMMENDATION: use "OHIST" when k <= 2^14, "Sort+Align" after that.
export OHIST_METHOD="OHIST"

# Cache-blocking budget for ONE bitonic block, in KB (0 disables).
# Using a stride to reduece cache pressure for all bitonic sorts.
# The budget is in BYTES, the three sorts carry different
# payloads and are each given their own stride:
#     BitonicSort                  4 B/element   (Int)
#     BitonicSort_KeyCounterPair   8 B/element   (Long)
#     BitonicSort_Record          12 B/element   (Long meta + compressed-oop ref)
#   256 = recommended (20% of a 1.25 MiB/core server L2; headroom matters inside
#         SGX, where the enclave's own page walks compete for the same cache)
#     0 = disable, restores the original one-sweep-per-stride schedule
export BITONIC_BLOCK_KB="256"
# --------------------------------------------------------

# ------------------- [Configure Rya] --------------------
export BATCH_SIZE="numUniqueKeys"  # Batch Size for OHIST
export ALPHA="2"                   # Dummy factor for OALLOC
# --------------------------------------------------------

# ------------ [Configure Reducer-side Job] --------------
# Specify which column do you want to consider as docID when processing invertedIndex Job.
# Must be an integer, the index of the column you want.
export DOC_ID_COLUMN_INDEX="1" # Only for REDUCER_JOB="invertedindex"
# Specify which column holds the value whose per-key median the "median" job computes.
# Must be an INTEGER column (0-based index): a value that does not parse counts as 0, and the
# median correctness check then fails. NY Taxi: 8 (dolocationid); random_*Cols.csv: 1.
export VALUE_COLUMN_INDEX="8" # Only for REDUCER_JOB="median"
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

# ------------------- [Next Arm] -------------------------
# "true": start ../Baseline_Weave_Jobs_Clusters/run_baseline_Weave_Jobs_Clusters_Loops.sh when Rya is done.
export RUN_WEAVE_AFTER="false"
# --------------------------------------------------------



# ===================================================================
# Start Running Experiment
# ===================================================================
source "$(dirname "${BASH_SOURCE[0]}")/cmds_Rya_Jobs_Clusters.sh"

echo -e "\n===================================================================="
echo "0. Checking the Cluster, then Copying Input Files of All Groups to All Workers..."
ALL_WORKERS=""
for g in $GROUP_IDS; do var_workers="NUM_WORKERS$g"; ALL_WORKERS+="${!var_workers},"; done
check_cluster "$ALL_WORKERS"
for g in $GROUP_IDS; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    sync_inputs "${!var_files}" "${!var_keys}"
done
echo "All Groups and Input Files validated successfully."
echo "===================================================================="

echo -e "\n===================================================================="
echo "1. Building RyaJobs.jar and Copying it to All Nodes..."
build_and_distribute_jar
echo "===================================================================="

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^}..."
prepare_mode
echo "===================================================================="

echo -e "\n===================================================================="
echo "3. Starting RYA Spark Jobs"
echo "# ------------------ [System Configure] -------------------"
echo "Input Directory: $INPUT_DIRECTORY"
echo "Driver: ${DRIVER_CMD[*]} on $MASTER_IP, heap $DRIVER_MEM"
echo "Executors: RYA_ENCLAVE_MODE=$EXECUTOR_MODE on ${#WORKERS[@]} worker nodes"
echo "# ------------------- [Rya Configure] ---------------------"
echo "alpha: $ALPHA"
echo -e "====================================================================\n"



DEFAULT_CHECK_CORRECTNESS="$CHECK_CORRECTNESS"
# Outer Loop: Run multiple times, once for each complete Group configuration
for g in $GROUP_IDS; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    var_jobs="REDUCER_JOBS$g"
    var_workers="NUM_WORKERS$g"

    # Extract full strings directly (keeping all commas intact for Java-side parsing)
    CURRENT_GROUP_FILES="${!var_files}"
    CURRENT_GROUP_KEYS="${!var_keys}"
    CURRENT_GROUP_JOBS="${!var_jobs}"
    CURRENT_GROUP_WORKERS="${!var_workers}"
    var_check="CHECK_CORRECTNESS$g"
    CHECK_CORRECTNESS="${!var_check:-$DEFAULT_CHECK_CORRECTNESS}"

    echo "===================================================================="
    echo ">>> Starting Complete Group Run $g"
    echo ">>> Passing Complete Files: $CURRENT_GROUP_FILES"
    echo ">>> Passing Complete Workers: $CURRENT_GROUP_WORKERS"
    echo ">>> Passing Complete Jobs: ${CURRENT_GROUP_JOBS:-"Shuffle-Only"}"
    echo ">>> Check Correctness: $CHECK_CORRECTNESS"
    echo "===================================================================="

    CURRENT_RETRY=0
    JOB_SUCCESS=false

    # Retry Loop: Wrap the entire group execution inside the Check Loop guard
    while [ $CURRENT_RETRY -lt $MAX_RETRIES ]; do

        if [ $CURRENT_RETRY -gt 0 ]; then
            echo "     [Retry] Attempt $((CURRENT_RETRY + 1)) of $MAX_RETRIES for Group $g..."
        fi

        # Start the driver with all comma-separated variables untouched
        run_rya "$CURRENT_GROUP_FILES" "$CURRENT_GROUP_KEYS" "$CURRENT_GROUP_JOBS" "$CURRENT_GROUP_WORKERS"
        EXIT_CODE=$?

        if [ $EXIT_CODE -eq 0 ]; then
            echo "     [✓] Group $g completed successfully!"
            JOB_SUCCESS=true
            break
        else
            echo "     [Warning] Group $g crashed with exit code $EXIT_CODE."
            CURRENT_RETRY=$((CURRENT_RETRY + 1))

            # Write a detailed crash report into result.csv's bottom without dropping metadata
            TIMESTAMP=$(date +"%Y-%m-%d %H:%M:%S")
            echo "CRASHED, Group_$g, Retry:$CURRENT_RETRY, ExitCode:$EXIT_CODE, $TIMESTAMP" >> "$PWD/result_plot/result.csv"

            if [ $CURRENT_RETRY -lt $MAX_RETRIES ]; then
                echo "     Cleaning Spark temporary directories on all nodes and sleeping for 60 seconds to release memory..."
                clean_spark_local
                sleep 60
            fi
        fi
    done

    # Non-blocking constraint: Log the failure and continue to the next group instead of halting the entire pipeline
    if [ "$JOB_SUCCESS" = false ]; then
        echo "[Error] Group $g failed completely after $MAX_RETRIES attempts. Skipping to the next group..."

        # Log the final failure for this group but DO NOT exit 1
        echo "FATAL, Group_$g failed to complete after all retries." >> "$PWD/result_plot/result.csv"

        # Clean up temp files before moving to the next group to ensure a clean slate
        clean_spark_local
        sleep 10

        # Continue to the next iteration of the group loop
        continue
    fi

    # Post-group pause: let the previous executors (and their enclaves) exit
    sleep 10
done

echo "===================================================================="
echo "All Experiment Groups execution finished. Check result.csv for status."
echo "===================================================================="


echo -e "\n===================================================================="
echo ">>> Phase 1 (Rya Jobs) Complete."
echo "===================================================================="

if [ "$RUN_WEAVE_AFTER" == "true" ]; then
    echo ">>> Transitioning to Phase 2: Weave Jobs..."
    # Change directory to where Weave is located
    cd ../Baseline_Weave_Jobs_Clusters || { echo "[Fatal Error] Directory ../Baseline_Weave_Jobs_Clusters not found!"; exit 1; }

    # Execute the second script
    chmod u+x run_baseline_Weave_Jobs_Clusters_Loops.sh
    ./run_baseline_Weave_Jobs_Clusters_Loops.sh
fi
