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

# Groups run in this order, each in its own driver JVM (in sgx: its own 128G driver enclave, ~7 min).
# The jobs of one group run one after another in that driver, each with a new SparkContext (new
# executor enclaves, ~2.5 min) and all in the group's log.txt. A job that aborts ends its group, so the
# jobs most likely to succeed come first.
# Run a subset without editing this file:  GROUP_IDS="5 6" ./run_Rya_Jobs_Clusters_Scaling.sh
GROUP_IDS="${GROUP_IDS:-1 2 3 4}"

# A crashed group is retried until it has run MAX_RETRIES times in total.
export MAX_RETRIES="3"

# --- Group 1 Configuration ---
export INPUT_FILES1="Enron_Exploded_Rya_Input_2^20.csv,Enron_Exploded_Rya_Input_2^21.csv,Enron_Exploded_Rya_Input_2^22.csv,Enron_Exploded_Rya_Input_2^23.csv,Enron_Exploded_Rya_Input_2^24.csv,Enron_Exploded_Rya_Input_2^25.csv,Enron_Exploded_Rya_Input_2^26.csv,Enron_Exploded_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES1="Word,Word,Word,Word,Word,Word,Word,Word"
export REDUCER_JOBS1=""
export OHIST_METHOD1=""	# Not used: SAMPLING1="true" (SAMPLING_METHOD1 builds every histogram). With SAMPLING1="false": "Sort+Align", For k > 2^14, Enron-k = 521,885
export NUM_UNIQUE_KEYS1="=n"		# k for OHIST / Sort+Align; see NUM_UNIQUE_KEYS below
export SAMPLING1="true"		# k unknown (k = n): sampled histogram; see SAMPLING below
export HIST_PADDING1="true"	# Only with SAMPLING1="true"; see HIST_PADDING below
export SAMPLING_METHOD1="ohist_without_oalign"	# Only with SAMPLING1="true"; see SAMPLING_METHOD below
export NUM_WORKERS1="32"

# --- Group 2 Configuration ---
export INPUT_FILES2="yellow_tripdata_20152026_Rya_Input_2^20.csv,yellow_tripdata_20152026_Rya_Input_2^21.csv,yellow_tripdata_20152026_Rya_Input_2^22.csv,yellow_tripdata_20152026_Rya_Input_2^23.csv,yellow_tripdata_20152026_Rya_Input_2^24.csv,yellow_tripdata_20152026_Rya_Input_2^25.csv,yellow_tripdata_20152026_Rya_Input_2^26.csv,yellow_tripdata_20152026_Rya_Input_2^27.csv,yellow_tripdata_20152026_Rya_Input_2^28.csv"
export KEY_COLUMN_NAMES2="pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid"
export REDUCER_JOBS2=""
export OHIST_METHOD2="OHIST"		# For k <= 2^14, NY Taxi-k = 264
export NUM_UNIQUE_KEYS2="auto"		# k for OHIST / Sort+Align; see NUM_UNIQUE_KEYS below
export SAMPLING2="false"		# k known and small: exact histogram; see SAMPLING below
export HIST_PADDING2="false"	# Only with SAMPLING2="true"; see HIST_PADDING below
export SAMPLING_METHOD2=""	# Only with SAMPLING2="true"; see SAMPLING_METHOD below
export NUM_WORKERS2="32"

# --- Group 3 Configuration ---
export INPUT_FILES3="yellow_tripdata_20152026_Rya_Input_2^29.csv"
export KEY_COLUMN_NAMES3="pulocationid"
export REDUCER_JOBS3=""
export OHIST_METHOD3="OHIST"		# For k <= 2^14, NY Taxi-k = 264
export NUM_UNIQUE_KEYS3="auto"		# k for OHIST / Sort+Align; see NUM_UNIQUE_KEYS below
export SAMPLING3="false"		# k known and small: exact histogram; see SAMPLING below
export HIST_PADDING3="false"	# Only with SAMPLING3="true"; see HIST_PADDING below
export SAMPLING_METHOD3=""	# Only with SAMPLING3="true"; see SAMPLING_METHOD below
export NUM_WORKERS3="32"

# --- Group 4 Configuration ---
export INPUT_FILES4="yellow_tripdata_20112026_Rya_Input_2^30.csv"
export KEY_COLUMN_NAMES4="pulocationid"
export REDUCER_JOBS4=""
export OHIST_METHOD4="OHIST"		# For k <= 2^14, NY Taxi-k = 264
export NUM_UNIQUE_KEYS4="auto"		# k for OHIST / Sort+Align; see NUM_UNIQUE_KEYS below
export SAMPLING4="false"		# k known and small: exact histogram; see SAMPLING below
export HIST_PADDING4="false"	# Only with SAMPLING4="true"; see HIST_PADDING below
export SAMPLING_METHOD4=""	# Only with SAMPLING4="true"; see SAMPLING_METHOD below
export NUM_WORKERS4="32"
# ----------------------------------------------------------------------



# ---------------- [Configure Algorithms] ----------------
# Can choose "bitonic", "bucket", and "bucket_strict".
export OSORT_ALGO="bitonic"
# BITONIC_VERSION (only with OSORT_ALGO="bitonic"):
#   "recursive"  (default) bitonic sort on arbitrary sizes, no padding to a power of two.
#   "padded"     pad every sort to the next power of two
# With SAMPLING="true" the two sorts of the sampled histogram (the sample, |L~_y| keys, and the merged
# sum_y |L~_y| entries; their sizes are not powers of two) always use "recursive"; BITONIC_VERSION sets every
# other sort.
export BITONIC_VERSION="recursive"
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

# Choose "orcompact" or "tight"   # orcompact was tested to be faster
export OCOMPACT_ALGO="orcompact"
# Choose "orshuffle" or "bitonic" # orshuffle was tested to be faster
export OSHUFFLE_ALGO="orshuffle"

# OHIST_METHOD is selected per group above (OHIST_METHOD<g>): which oblivious histogram to build on each weaver.
#   "OHIST"       Rya's Algorithms: Two O(n log^2 k) sorts per batch plus an O(n log k) butterfly,
#                 its cost GROWS with the number of distinct keys k.
#   "Sort+Align"  One O(n log^2 n) sort over the whole partition, then OALIGN.
# RECOMMENDATION: use "OHIST" when k <= 2^14, "Sort+Align" after that.
# Used only for the exact k-slot histogram (SAMPLING<g>="false", and the histogram job); "" when
# SAMPLING_METHOD<g> builds every histogram of the group (see SAMPLING_METHOD below).
# --------------------------------------------------------

# --------------- [Configure k is unknown] ---------------
# NUM_UNIQUE_KEYS is selected per group above (NUM_UNIQUE_KEYS<g>): the public bound k on the number of
# distinct keys; OHIST and Sort+Align build a histogram of length k.
#   "auto"   scan the input once and use its exact number of distinct keys (the previous behaviour)
#   "=n"     k = n, the number of input records; no scan, valid for every input
#   "=n/8"   k = ceil(n/8), any divisor works; no scan
#   "16384"  k = this number; no scan
# Keys lie in [0, k), so a declared k must be at least the number of distinct keys, otherwise the histogram is wrong.
# One value applies to every input file of the group; a comma-separated list gives one value per file.
# SAMPLING, SAMPLING_METHOD and HIST_PADDING are selected per group above (SAMPLING<g>, SAMPLING_METHOD<g>,
# HIST_PADDING<g>).
# SAMPLING and HIST_PADDING are ONLY for inputs whose number of keys k is NOT known, i.e. the runs
# that set k = n (Rya: NUM_UNIQUE_KEYS="=n"), here Enron and Pokec. With a small k that is known
# (NY Taxi: 265 keys) keep both "false": the histogram is already small and exact.
# SAMPLING="true": each weaver keeps each of its pairs with probability BETA and builds a small local histogram
#                  by SAMPLING_METHOD (below); the weavers exchange these, OSORT + count them into one
#                  global sampled histogram, run Next-Fit on it (a key between two sampled keys stays
#                  on the current reducer, so the key order holds for globalsort); every reducer still
#                  receives the same public number of pairs (OALLOC_SECURITY in [Configure Rya]).
# SAMPLING="false": OHIST / Sort+Align over the k slots (the version used so far); BETA unused.
# REDUCER_JOBS="histogram" always runs with BETA = 1 (SAMPLING is ignored for it).
# SAMPLING_METHOD (only with SAMPLING="true"): how each weaver builds its local sampled histogram.
#   "ohist_without_oalign"  (default) OHIST's steps 1-8 on the sample (OLABEL + OBINSUM) without OALIGN (paper Sec. 5.4).
#   "sort+count"            OSORT the sample, then one scan counts every run of equal keys (faster on its own, the
#                           same E2E: the global OSORT that follows costs ~10x the local step).
# Both sort the sample with the recursive bitonic sort and give the same |L~_y| entries, so the global histogram
# (OSORT + count of all weavers' entries) and everything after it are the same for both.
# Only the method a group uses is set: SAMPLING<g>="true" -> OHIST_METHOD<g>="" (unless the group runs the
# "histogram" job, which always builds the exact k-slot histogram with OHIST_METHOD<g>), SAMPLING<g>="false" ->
# SAMPLING_METHOD<g>="". At least one of the two must be set (checked below; RyaJobs checks every job).
# HIST_PADDING="true": every local sampled histogram is sent with one entry per sampled pair (|L~_y|
#                  entries); "false": only its real entries are sent. Used only with SAMPLING="true".
export BETA="0.01"        # sampling rate, used only when SAMPLING<g>="true" (Weave paper: 1%)
export GLOBAL_SEED="42"   # PRG seed of the sampling, GLOBAL_SEED ^ weaver (the same as Weave)
# --------------------------------------------------------

# ------------------- [Configure Rya] --------------------
export BATCH_SIZE="numUniqueKeys"  # Batch Size for OHIST
export ALPHA="2"                   # Dummy factor for OALLOC
# OALLOC_SECURITY (Step 3, OALLOC):
#   "lambda"  (default) the paper's padding (Thm. 5.4): Next-Fit fills up to n_r, every weaver sends
#             C(lambda) = ceil(n_r/w + sqrt(4*lambda*n_r/w) + 2*lambda) pairs to every reducer. With SAMPLING="true"
#             (Thm. 5.6; eps from a Chernoff bound over all key ranges) the next-fit capacity becomes n_r + eps, so
#             that each reducer receives at most n_r~ = n_r + 2*eps real pairs, and C(lambda) is computed with n_r~.
#   "off"     the per-pair quotas split n_r exactly; Next-Fit keeps a 6-sigma reserve inside n_r.
export OALLOC_SECURITY="lambda"
# LAMBDA: statistical security parameter of OALLOC_SECURITY="lambda" (failure probability 2^-LAMBDA).
#   n = 2^30, r = w = 32, alpha = 2: 20 -> +0.62% pairs over alpha*n, 40 -> +0.88%.
export LAMBDA="20"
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
# Pack the String-Value into LONGs, and do BitonicSort
# Enron + VALUE_COLUMN_INDEX=1 -> Message-ID (43 characters).
export VALUE_STRING="false"   # Only for REDUCER_JOB="perkeymedian", and InputFile="Enron"+VALUE_COLUMN_INDEX="1"
# VALUE_STRING_WIDTH: how many leading bytes of that STRING the per-key median compares. 0 = the whole
# record width. A smaller width is faster, the oblivious sort carries ceil(W/7) words per slot, 
# a width that is too small may fail.
# Enron Message-ID is <seq>.<timestamp>.JavaMail.evans@thyme: the suffix is identical, 
# only the first 22 bytes can decide a comparison and 24 is exact.
# Options: 0, 14, 21, 24
export VALUE_STRING_WIDTH="14" # Only for REDUCER_JOB="perkeymedian"+VALUE_STRING="true"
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
# "true": start ../Baseline_Weave_Jobs_Clusters/run_baseline_Weave_Jobs_Clusters_Scaling.sh when Rya is done.
export RUN_WEAVE_AFTER="true"
# --------------------------------------------------------



# ===================================================================
# Start Running Experiment
# ===================================================================
source "$(dirname "${BASH_SOURCE[0]}")/cmds_Rya_Jobs_Clusters.sh"

echo -e "\n===================================================================="
echo "0. Checking the Cluster, then Copying Input Files of All Groups to All Workers..."
# OHIST_METHOD<g> builds the exact k-slot histogram, SAMPLING_METHOD<g> the sampled one: every group must set
# at least one. (RyaJobs then checks, for every REDUCER_JOB, that the one that job uses is set.)
for g in $GROUP_IDS; do
    var_ohist="OHIST_METHOD$g"
    var_smethod="SAMPLING_METHOD$g"
    if [ -z "${!var_ohist}" ] && [ -z "${!var_smethod}" ]; then
        echo "[Error] OHIST_METHOD$g and SAMPLING_METHOD$g are both empty: set at least one of them."
        exit 1
    fi
done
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


# We loop over datasets natively without restarting worker environments.
for g in $GROUP_IDS; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    var_jobs="REDUCER_JOBS$g"
    var_workers="NUM_WORKERS$g"
    
    # Extract settings indirectly
    CURRENT_GROUP_FILES="${!var_files}"
    CURRENT_GROUP_KEYS="${!var_keys}"
    CURRENT_GROUP_JOBS="${!var_jobs}"
    CURRENT_GROUP_WORKERS="${!var_workers}"
    
    # Export specific properties globally so run_rya captures them.
	var_ohist="OHIST_METHOD$g"
    export OHIST_METHOD="${!var_ohist}"
    var_nuk="NUM_UNIQUE_KEYS$g"
    export NUM_UNIQUE_KEYS="${!var_nuk}"
    var_sampling="SAMPLING$g"
    export SAMPLING="${!var_sampling}"
    var_hpad="HIST_PADDING$g"
    export HIST_PADDING="${!var_hpad}"
    var_smethod="SAMPLING_METHOD$g"
    export SAMPLING_METHOD="${!var_smethod}"

    echo -e "\n===================================================================="
    echo ">>> Starting Data Scaling Run for Group $g"
    echo ">>> Passing Dataset Array: $CURRENT_GROUP_FILES"
    echo ">>> Passing Complete Jobs: ${CURRENT_GROUP_JOBS:-"Shuffle-Only"}"
    echo ">>> Current OHIST_METHOD: ${OHIST_METHOD:-"(none)"} | NUM_UNIQUE_KEYS: $NUM_UNIQUE_KEYS | SAMPLING: $SAMPLING (beta: $BETA) | SAMPLING_METHOD: ${SAMPLING_METHOD:-"(none)"} | HIST_PADDING: $HIST_PADDING"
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
        run_rya "$CURRENT_GROUP_FILES" "$CURRENT_GROUP_KEYS" "$CURRENT_GROUP_JOBS" "$CURRENT_GROUP_WORKERS"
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
echo ">>> Rya Jobs Complete."
echo "===================================================================="

if [ "$RUN_WEAVE_AFTER" == "true" ]; then
    echo ">>> Transitioning to Phase 2: Weave Jobs..."
    # Change directory to where Weave is located
    cd ../Baseline_Weave_Jobs_Clusters || { echo "[Fatal Error] Directory ../Baseline_Weave_Jobs_Clusters not found!"; exit 1; }

    # Execute the second script
    chmod u+x run_baseline_Weave_Jobs_Clusters_Scaling.sh
    ./run_baseline_Weave_Jobs_Clusters_Scaling.sh
fi