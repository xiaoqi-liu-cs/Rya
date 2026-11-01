#!/bin/bash

# ==============================================================================
# Baseline Weave Config & Run -- cross-node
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

# ------------------ [Configure Weave] -------------------
# Weave Specific Parameters (Matching Paper Definitions)
export ALPHA="2"        # Capacity threshold (e.g., 2x)
# --------------------------------------------------------

# --------------- [Configure k is unknown] ---------------
# SAMPLING and HIST_PADDING are ONLY for inputs whose number of keys k is NOT known, i.e. the runs
# that set k = n (Rya: NUM_UNIQUE_KEYS="=n"), here Enron and Pokec. With a small k that is known
# (NY Taxi: 265 keys) keep both "false": the histogram is already small and exact.
# SAMPLING="true": the sampled histogram of the Weave paper (Sec. 3.4) with BETA below.
# SAMPLING="false": the exact histogram (the version used so far); BETA is then not used
#                   (BETA = 1). REDUCER_JOBS="histogram" always runs with BETA = 1.
# HIST_PADDING="true": every weaver pads its local histogram to ceil(BETA * n/w) entries (n/w without
#                   sampling) before sending it, and the global histogram sent back is padded to
#                   w times that. "false": both travel unpadded (the version used so far).
export SAMPLING="false"
export HIST_PADDING="false"
export BETA="0.01"      # Histogram sampling rate, used only when SAMPLING="true" (paper: 1% = 0.01)
export GLOBAL_SEED="42" # Random Seed
# --------------------------------------------------------

# ------------ [Configure Reducer-side Job] --------------
# The specific Reducer-side Job to run.
# Options: "histogram", "globalsort", "perkeymedian", "globalmedian", "invertedindex", "pagerank", "histogram-k=n".
#          "perkeymedian" = one median per distinct key. "globalmedian" = the single pair at the
#          midpoint of the globally sorted data. "median" is still accepted as the old spelling
#          of "perkeymedian".
#          "histogram-k=n" = an optimized version of histogram when k=n (Can not sample in this case)
#          ("samplinghistogram", its earlier name, is still accepted)
# Set REDUCER_JOB="" to skip the Reducer-Side Job, only do the Weave shuffle
export REDUCER_JOBS=",histogram,globalsort,perkeymedian,invertedindex,pagerank" # Can choose multiple REDUCER_JOB to run step by step.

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
# Enron + VALUE_COLUMN_INDEX=1 -> Message-ID (43 characters).
export VALUE_STRING="false"   # Only for REDUCER_JOB="perkeymedian", and InputFile="Enron"+VALUE_COLUMN_INDEX="1"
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
source "$(dirname "${BASH_SOURCE[0]}")/cmds_baseline_Weave_Jobs_Clusters.sh"

echo -e "\n===================================================================="
echo "0. Checking the Cluster, then Copying Input Files to All Workers..."
check_cluster "$NUM_WORKERS"
sync_inputs "$INPUT_FILES" "$KEY_COLUMN_NAMES"
echo "===================================================================="

echo -e "\n===================================================================="
echo "1. Building WeaveJobs.jar and Copying it to All Nodes..."
build_and_distribute_jar
echo "===================================================================="

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^}..."
prepare_mode
echo "===================================================================="

echo -e "\n===================================================================="
echo "3. Starting Weave Spark Jobs"
echo "# ------------------ [System Configure] -------------------"
echo "Input Directory: $INPUT_DIRECTORY"
echo "Input Files: $INPUT_FILES"
echo "Key Column Names: $KEY_COLUMN_NAMES"
echo ""
echo "Driver: ${DRIVER_CMD[*]} on $MASTER_IP, heap $DRIVER_MEM"
echo "Executors: RYA_ENCLAVE_MODE=$EXECUTOR_MODE on ${#WORKERS[@]} worker nodes"
echo ""
echo "# ------------------- [Weave Configure] ---------------------"
echo "Number of Workers (Reducers, Executors): $NUM_WORKERS"
echo "Reducer Jobs: ${REDUCER_JOBS:-"Skip Reducer Jobs (Only the Weave shuffle)"}"
echo "alpha: $ALPHA  seed: $GLOBAL_SEED"
echo "sampling: $SAMPLING (beta: $BETA), hist padding: $HIST_PADDING"
echo -e "====================================================================\n"

run_weave "$INPUT_FILES" "$KEY_COLUMN_NAMES" "$REDUCER_JOBS" "$NUM_WORKERS"
