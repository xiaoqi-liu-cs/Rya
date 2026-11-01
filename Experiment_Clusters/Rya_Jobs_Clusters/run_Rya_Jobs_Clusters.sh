#!/bin/bash

# ==============================================================================
# RYA Protocol Config & Run -- cross-node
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

# ------------------ [Configure Input] -------------------
# Every node reads its input from its own disk, so the files are copied from the master
# to the same path on every worker before the run (skipped when already identical).
# Must be under /opt/rya for direct/sgx: the only data path the enclaves mount.
export INPUT_DIRECTORY="/opt/rya/data/"
# Can contain one file or multiple comma-separated files
export INPUT_FILES="random_2^20Rows_2^14Keys_2Cols.csv,random_2^22Rows_2^14Keys_2Cols.csv,random_2^24Rows_2^14Keys_2Cols.csv,random_2^26Rows_2^14Keys_2Cols.csv"
export KEY_COLUMN_NAMES="column0,column0,column0,column0"
# Real Datasets Example:
# INPUT_FILES="Enron_Exploded_Rya_Input_2^26.csv,yellow_tripdata_20152026_Rya_Input_2^25.csv"
# export KEY_COLUMN_NAMES="Word,pulocationid"
# For PageRank:
# INPUT_FILES="pokec-relations_Rya_Input_2^24.csv"
# export KEY_COLUMN_NAMES="source_node"
# --------------------------------------------------------

# ------------- [Configure Spark MapReduce] --------------
# NUM_REDUCERS = NUM_WEAVERS = executors = NUM_WORKERS. One core per executor, 4 per worker node,
# so each value can be at most 32. Can choose multiple NUM_WORKERS to run step by step.
export NUM_WORKERS="32"
# --------------------------------------------------------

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

# OHIST_METHOD - which oblivious histogram to build on each weaver.
#   "OHIST"       Rya's Algorithms: Two O(n log^2 k) sorts per batch plus an O(n log k) butterfly,
#                 its cost GROWS with the number of distinct keys k.
#   "Sort+Align"  One O(n log^2 n) sort over the whole partition, then OALIGN.
# RECOMMENDATION: use "OHIST" when k <= 2^14, "Sort+Align" after that.
# Used only for the exact k-slot histogram. May be "" when SAMPLING_METHOD below builds every histogram.
export OHIST_METHOD="OHIST"
# --------------------------------------------------------

# --------------- [Configure k is unknown] ---------------
# NUM_UNIQUE_KEYS - the public bound k on the number of distinct keys; OHIST and Sort+Align build a histogram of length k.
#   "auto"   scan the input once and use its exact number of distinct keys (the previous behaviour)
#   "=n"     k = n, the number of input records; no scan, valid for every input
#   "=n/8"   k = ceil(n/8), any divisor works; no scan
#   "16384"  k = this number; no scan
# Keys lie in [0, k), so a declared k must be at least the number of distinct keys, otherwise the histogram is wrong.
# One value applies to every input file; a comma-separated list gives one value per file of INPUT_FILES.
export NUM_UNIQUE_KEYS="auto"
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
export SAMPLING="false"
# SAMPLING_METHOD (only with SAMPLING="true"): how each weaver builds its local sampled histogram.
#   "ohist_without_oalign"  (default) OHIST's steps 1-8 on the sample (OLABEL + OBINSUM) without OALIGN (paper Sec. 5.4).
#   "sort+count"            OSORT the sample, then one scan counts every run of equal keys (faster on its own, the
#                           same E2E: the global OSORT that follows costs ~10x the local step).
# Both sort the sample with the recursive bitonic sort and give the same |L~_y| entries, so the global histogram
# (OSORT + count of all weavers' entries) and everything after it are the same for both.
export SAMPLING_METHOD="ohist_without_oalign"
# HIST_PADDING="true": every local sampled histogram is sent with one entry per sampled pair (|L~_y|
#                  entries); "false": only its real entries are sent. Used only with SAMPLING="true".
export HIST_PADDING="false"
export BETA="0.01"        # sampling rate, used only when SAMPLING="true" (Weave paper: 1%)
export GLOBAL_SEED="42"   # PRG seed of the sampling, GLOBAL_SEED ^ weaver (the same as Weave)
# --------------------------------------------------------

# ------------------- [Configure Rya] --------------------
export BATCH_SIZE="numUniqueKeys" # Batch Size for OHIST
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
# The specific Reducer-side Job to run.
# Options: "histogram", "globalsort", "perkeymedian", "globalmedian", "invertedindex", "pagerank", "histogram-k=n".
#          "perkeymedian" = one median per distinct key. "globalmedian" = the single pair at the
#          midpoint of the globally sorted data. "median" is still accepted as the old spelling
#          of "perkeymedian".
#          "histogram-k=n" = an optimized version of histogram when k=n (Can not sample in this case)
#          ("samplinghistogram", its earlier name, is still accepted)
# Set REDUCER_JOB="" to skip the Reducer-Side Job, only do Rya MapReduce Shuffle
export REDUCER_JOBS=",globalsort,perkeymedian,invertedindex,pagerank" # Can choose multiple REDUCER_JOB to run step by step.

# Word is automatically set to Key!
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
source "$(dirname "${BASH_SOURCE[0]}")/cmds_Rya_Jobs_Clusters.sh"

echo -e "\n===================================================================="
echo "0. Checking the Cluster, then Copying Input Files to All Workers..."
# OHIST_METHOD builds the exact k-slot histogram, SAMPLING_METHOD the sampled one: at least one must be set.
# (RyaJobs then checks, for every REDUCER_JOB, that the one that job uses is set.)
if [ -z "$OHIST_METHOD" ] && [ -z "$SAMPLING_METHOD" ]; then
    echo "[Error] OHIST_METHOD and SAMPLING_METHOD are both empty: set at least one of them."
    exit 1
fi
check_cluster "$NUM_WORKERS"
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

echo -e "\n===================================================================="
echo "3. Starting RYA Spark Jobs"
echo "# ------------------ [System Configure] -------------------"
echo "Input Directory: $INPUT_DIRECTORY"
echo "Input Files: $INPUT_FILES"
echo "Key Column Names: $KEY_COLUMN_NAMES"
echo ""
echo "Driver: ${DRIVER_CMD[*]} on $MASTER_IP, heap $DRIVER_MEM"
echo "Executors: RYA_ENCLAVE_MODE=$EXECUTOR_MODE on ${#WORKERS[@]} worker nodes"
echo ""
echo "# ------------------- [Rya Configure] ---------------------"
echo "Number of Workers (Weavers, Reducers, Executors): $NUM_WORKERS"
echo "Reducer Jobs: ${REDUCER_JOBS:-"Skip Reducer Jobs (Only Rya MapReduce Shuffle)"}"
echo "alpha: $ALPHA"
echo "numUniqueKeys (k): $NUM_UNIQUE_KEYS"
echo "OALLOC security: $OALLOC_SECURITY (lambda: $LAMBDA)"
echo "bitonic version: $BITONIC_VERSION, sampling: $SAMPLING (beta: $BETA), hist padding: $HIST_PADDING"
echo "ohist method: ${OHIST_METHOD:-"(none)"}, sampling method: ${SAMPLING_METHOD:-"(none)"}"
echo -e "====================================================================\n"

run_rya "$INPUT_FILES" "$KEY_COLUMN_NAMES" "$REDUCER_JOBS" "$NUM_WORKERS"
