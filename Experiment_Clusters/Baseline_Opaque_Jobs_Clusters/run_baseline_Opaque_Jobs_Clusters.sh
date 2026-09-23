#!/bin/bash

# ==============================================================================
# Baseline Opaque Config & Run -- cross-node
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
# NUM_REDUCERS = executors = NUM_WORKERS = s, the number of column sort partitions. One core per executor, 4 per worker node,
# so each value can be at most 32. Can choose multiple NUM_WORKERS to run step by step.
export NUM_WORKERS="32"
# --------------------------------------------------------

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

# ------------ [Configure Reducer-side Job] --------------
# The specific Reducer-side Job to run.
# Options: "histogram", "globalsort", "globalmedian", "pagerank".
#          Opaque runs "globalmedian" (a PUBLIC rank of its already globally sorted output) but
#          not "perkeymedian" / "invertedindex", which are per-key non-associative reduces.
# Set REDUCER_JOB="" to skip the Reducer-Side Job, only do Opaque Shuffle
# Opaque does not support Non-Associative jobs (like Median & InvertedIndex) since the same keys will be split to different workers.
export REDUCER_JOBS=",histogram,globalsort,pagerank"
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

echo -e "\n===================================================================="
echo "0. Checking the Cluster, then Copying Input Files to All Workers..."
check_cluster "$NUM_WORKERS"
sync_inputs "$INPUT_FILES" "$KEY_COLUMN_NAMES"
echo "===================================================================="

echo -e "\n===================================================================="
echo "1. Building OpaqueJobs.jar and Copying it to All Nodes..."
build_and_distribute_jar
echo "===================================================================="

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^}..."
prepare_mode
echo "===================================================================="

echo -e "\n===================================================================="
echo "3. Starting Opaque Spark Jobs"
echo "# ------------------ [System Configure] -------------------"
echo "Input Directory: $INPUT_DIRECTORY"
echo "Input Files: $INPUT_FILES"
echo "Key Column Names: $KEY_COLUMN_NAMES"
echo ""
echo "Driver: ${DRIVER_CMD[*]} on $MASTER_IP, heap $DRIVER_MEM"
echo "Executors: RYA_ENCLAVE_MODE=$EXECUTOR_MODE on ${#WORKERS[@]} worker nodes"
echo ""
echo "# ------------------- [Opaque Configure] ---------------------"
echo "Number of Workers (Reducers, Executors): $NUM_WORKERS"
echo "Reducer Jobs: ${REDUCER_JOBS:-"Skip Reducer Jobs (Only the Opaque shuffle)"}"
echo "OPAQUE_LOCAL_SORT: $OPAQUE_LOCAL_SORT  OM_SIZE_RECORDS: $OM_SIZE_RECORDS"
echo -e "====================================================================\n"

run_opaque "$INPUT_FILES" "$KEY_COLUMN_NAMES" "$REDUCER_JOBS" "$NUM_WORKERS"
