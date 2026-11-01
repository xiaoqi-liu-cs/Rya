#!/bin/bash

# ==============================================================================
# Baseline Weave Config & Run -- cross-node, several groups of experiments in a row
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
# Run a subset without editing this file:  GROUP_IDS="5 6" ./run_baseline_Weave_Jobs_Clusters_Scaling.sh
GROUP_IDS="${GROUP_IDS:-1 2 3 4}"

# A crashed group is retried until it has run MAX_RETRIES times in total.
export MAX_RETRIES="3"

# --- Group 1 Configuration ---
export INPUT_FILES1="Enron_Exploded_Rya_Input_2^20.csv,Enron_Exploded_Rya_Input_2^21.csv,Enron_Exploded_Rya_Input_2^22.csv,Enron_Exploded_Rya_Input_2^23.csv,Enron_Exploded_Rya_Input_2^24.csv,Enron_Exploded_Rya_Input_2^25.csv,Enron_Exploded_Rya_Input_2^26.csv,Enron_Exploded_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES1="Word,Word,Word,Word,Word,Word,Word,Word"
export REDUCER_JOBS1=""
export SAMPLING1="true"		# k unknown (k = n): sampled histogram; see SAMPLING below
export HIST_PADDING1="true"	# Only with SAMPLING1="true"; see HIST_PADDING below
export NUM_WORKERS1="32"

# --- Group 2 Configuration ---
export INPUT_FILES2="yellow_tripdata_20152026_Rya_Input_2^20.csv,yellow_tripdata_20152026_Rya_Input_2^21.csv,yellow_tripdata_20152026_Rya_Input_2^22.csv,yellow_tripdata_20152026_Rya_Input_2^23.csv,yellow_tripdata_20152026_Rya_Input_2^24.csv,yellow_tripdata_20152026_Rya_Input_2^25.csv,yellow_tripdata_20152026_Rya_Input_2^26.csv,yellow_tripdata_20152026_Rya_Input_2^27.csv,yellow_tripdata_20152026_Rya_Input_2^28.csv"
export KEY_COLUMN_NAMES2="pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid"
export REDUCER_JOBS2=""
export SAMPLING2="false"		# k known and small: exact histogram; see SAMPLING below
export HIST_PADDING2="false"	# Only with SAMPLING2="true"; see HIST_PADDING below
export NUM_WORKERS2="32"

# --- Group 3 Configuration ---
export INPUT_FILES3="yellow_tripdata_20152026_Rya_Input_2^29.csv"
export KEY_COLUMN_NAMES3="pulocationid"
export REDUCER_JOBS3=""
export SAMPLING3="false"		# k known and small: exact histogram; see SAMPLING below
export HIST_PADDING3="false"	# Only with SAMPLING3="true"; see HIST_PADDING below
export NUM_WORKERS3="32"

# --- Group 4 Configuration ---
export INPUT_FILES4="yellow_tripdata_20112026_Rya_Input_2^30.csv"
export KEY_COLUMN_NAMES4="pulocationid"
export REDUCER_JOBS4=""
export SAMPLING4="false"		# k known and small: exact histogram; see SAMPLING below
export HIST_PADDING4="false"	# Only with SAMPLING4="true"; see HIST_PADDING below
export NUM_WORKERS4="32"
# ----------------------------------------------------------------------



# ------------------ [Configure Weave] -------------------
# Weave Specific Parameters (Matching Paper Definitions)
export ALPHA="2"        # Capacity threshold (e.g., 2x)
# --------------------------------------------------------

# --------------- [Configure k is unknown] ---------------
# SAMPLING and HIST_PADDING are selected per group above (SAMPLING<g>, HIST_PADDING<g>).
# SAMPLING and HIST_PADDING are ONLY for inputs whose number of keys k is NOT known, i.e. the runs
# that set k = n (Rya: NUM_UNIQUE_KEYS="=n"), here Enron and Pokec. With a small k that is known
# (NY Taxi: 265 keys) keep both "false": the histogram is already small and exact.
# SAMPLING="true": the sampled histogram of the Weave paper (Sec. 3.4) with BETA below.
# SAMPLING="false": the exact histogram (the version used so far); BETA is then not used
#                   (BETA = 1). REDUCER_JOBS="histogram" always runs with BETA = 1.
# HIST_PADDING="true": every weaver pads its local histogram to ceil(BETA * n/w) entries (n/w without
#                   sampling) before sending it, and the global histogram sent back is padded to
#                   w times that. "false": both travel unpadded (the version used so far).
export BETA="0.01"      # Histogram sampling rate, used only when SAMPLING<g>="true" (paper: 1% = 0.01)
export GLOBAL_SEED="42" # Random Seed
# --------------------------------------------------------

# ------------ [Configure Reducer-side Job] --------------
# Specify which column do you want to consider as docID when processing invertedIndex Job.
# Must be an integer, the index of the column you want.
export DOC_ID_COLUMN_INDEX="1" # Only for REDUCER_JOB="invertedindex"
# Specify which column holds the value whose per-key median the "perkeymedian" job computes.
# "globalmedian" does not read it: it selects by POSITION in the key order, not by value.
# 0-based index. A number (integer or up to 2 decimals) unless VALUE_STRING below says text.
# NY Taxi: 16 (total_amount); Enron: 1 (Message-ID, text); random_*Cols.csv: 1.
export VALUE_COLUMN_INDEX="1" # Only for REDUCER_JOB="perkeymedian"
# VALUE_STRING="true": the VALUE_COLUMN_INDEX is a STRING.
# Enron + VALUE_COLUMN_INDEX=1 -> Message-ID (43 characters).
export VALUE_STRING="true"  # Only for REDUCER_JOB="perkeymedian", and InputFile="Enron"+VALUE_COLUMN_INDEX="1"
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
# "true": start ../Baseline_NativeSpark_Jobs_Clusters/run_baseline_NativeSpark_Jobs_Clusters_Scaling.sh when Weave is done.
export RUN_NATIVESPARK_AFTER="true"
# --------------------------------------------------------



# ===================================================================
# Start Running Experiment
# ===================================================================
source "$(dirname "${BASH_SOURCE[0]}")/cmds_baseline_Weave_Jobs_Clusters.sh"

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
echo "1. Building RyaJobs.jar and Copying it to All Nodes..."
build_and_distribute_jar
echo "===================================================================="

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^}..."
prepare_mode
echo "===================================================================="

# Initialize an empty result tracking file
[[ -f result_plot/result.csv ]] && mv result_plot/result.csv "result_plot/result_before_scaling_$(date +%m%d-%H%M).csv"

# [Outer Loop: Iterate over multiple Groups]
for g in $GROUP_IDS; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    var_jobs="REDUCER_JOBS$g"
    var_workers="NUM_WORKERS$g"
    
	# Extract settings indirectly to avoid deep copying redundancies.
    CURRENT_GROUP_FILES="${!var_files}"
    CURRENT_GROUP_KEYS="${!var_keys}"
    CURRENT_GROUP_JOBS="${!var_jobs}"
    CURRENT_GROUP_WORKERS="${!var_workers}"

    # Export specific properties globally
    var_sampling="SAMPLING$g"
    export SAMPLING="${!var_sampling}"
    var_hpad="HIST_PADDING$g"
    export HIST_PADDING="${!var_hpad}"

    echo -e "\n===================================================================="
    echo ">>> Starting Data Scaling Run for Group $g"
    echo ">>> Passing Dataset Array: $CURRENT_GROUP_FILES"
    echo ">>> Passing Complete Jobs: ${CURRENT_GROUP_JOBS:-"Shuffle-Only"}"
    echo ">>> Current SAMPLING: $SAMPLING (beta: $BETA) | HIST_PADDING: $HIST_PADDING"
    echo ">>> Workers: $CURRENT_GROUP_WORKERS"
    echo "===================================================================="

    # Ensure fresh local state before sending the batch.
    clean_spark_local
    check_cluster "$CURRENT_GROUP_WORKERS"

    CURRENT_RETRY=0
    JOB_SUCCESS=false

    # Retry Guard Loop to ensure resilience for massive data batches
    while [ $CURRENT_RETRY -lt $MAX_RETRIES ]; do
        if [ $CURRENT_RETRY -gt 0 ]; then
            echo "     [Retry] Attempt $((CURRENT_RETRY + 1)) of $MAX_RETRIES for Group $g..."
        fi

        # Pass the whole comma-separated dataset to RyaJobs, allowing Scala to iterate and 
        # recycle the JVM context internally, heavily reducing OS and GC pressure.
        run_weave "$CURRENT_GROUP_FILES" "$CURRENT_GROUP_KEYS" "$CURRENT_GROUP_JOBS" "$CURRENT_GROUP_WORKERS"
        EXIT_CODE=$?

        if [ $EXIT_CODE -eq 0 ]; then
            echo "     [✓] Data Scaling Group $g completed successfully!"
            JOB_SUCCESS=true
            break
        else
            echo "     [Warning] Data Scaling Group $g crashed with exit code $EXIT_CODE."
            CURRENT_RETRY=$((CURRENT_RETRY + 1))

            TIMESTAMP=$(date +"%Y-%m-%d %H:%M:%S")
            echo "CRASHED, Group_$g, Retry:$CURRENT_RETRY, ExitCode:$EXIT_CODE, $TIMESTAMP" >> "$PWD/result_plot/result.csv"

            if [ $CURRENT_RETRY -lt $MAX_RETRIES ]; then
                recover_cluster "$CURRENT_GROUP_WORKERS"
                echo "     Cleaning Spark temporary directories and sleeping for 60s to release OS cache pressure..."
                clean_spark_local
                sleep 60
            fi
        fi
    done

    if [ "$JOB_SUCCESS" = false ]; then
        echo "[Error] Group $g failed completely. Skipping to the next group..."
        echo "FATAL, Group_$g failed to complete after all retries." >> "$PWD/result_plot/result.csv"
        clean_spark_local
        sleep 10
    fi
    
    # Graceful cooldown phase between large data group runs to avoid OOM or GC stall overlap.
    sleep 10
done

echo -e "\n===================================================================="
echo "All Data Scaling Groups execution finished."
echo "Check result_plot/result.csv for output status."
echo "===================================================================="


echo -e "\n===================================================================="
echo ">>> Weave Jobs Complete."
echo "===================================================================="

if [ "$RUN_NATIVESPARK_AFTER" == "true" ]; then
    echo ">>> Transitioning to Phase 3: NativeSpark Jobs..."
	# Change directory to where NativeSpark is located
    cd ../Baseline_NativeSpark_Jobs_Clusters || { echo "[Fatal Error] Directory ../Baseline_NativeSpark_Jobs_Clusters not found!"; exit 1; }
	
	# Execute the third script
    chmod u+x run_baseline_NativeSpark_Jobs_Clusters_Scaling.sh
    ./run_baseline_NativeSpark_Jobs_Clusters_Scaling.sh
fi