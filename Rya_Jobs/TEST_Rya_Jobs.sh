#!/bin/bash

# ==============================================================================
# RYA Protocol Config & Run
# ==============================================================================

# =============== [CONFIGURATION SECTION] ================
# -------------- [Configure Execution Mode] --------------
# Execution Mode Selection: "native" (no gramine), "direct" (gramine-direct), or "sgx" (gramine-sgx)
EXEC_MODE="native"

# --------------------- [re-build?] ----------------------
# Only rebuild java .jar, we will always refresh SGX manifest/signature
export RE_BUILD="true"
# --------------------------------------------------------

# ------------------ [Configure Input] -------------------
# Gramine SGX only supports exact address, no "../../"
# Notice: Generate Data first before running.
# Enter the path to the input data:
export INPUT_DIRECTORY="/mnt/c/Users/lenovo/Desktop/VM_Shared_Data/New-Rya/Python_Generate_Data/data_benchmark/"
# Can contain one file or multiple comma-separated files
export INPUT_FILES="random_2^24Rows_2^14Keys_2Cols.csv"
export KEY_COLUMN_NAMES="column0"
#export INPUT_FILES="Enron_Exploded_Rya_Input_2^23.csv"
#export KEY_COLUMN_NAMES="Word"
#export INPUT_FILES="yellow_tripdata_20152026_Rya_Input_2^22.csv"
#export KEY_COLUMN_NAMES="pulocationid"
# Example:
# INPUT_FILES="Enron_Exploded_Rya_Input.csv,pokec-relations_Rya_Input.csv,yellow_tripdata_2020-01_Rya_Input.csv"
# export KEY_COLUMN_NAMES="Word,source_node,PULocationID"
# --------------------------------------------------------

# ------------- [Configure Spark MapReduce] --------------
# NUM_REDUCERS = NUM_WEAVERS = SPARK_CORES = NUM_WORKERS
export NUM_WORKERS="4"            # Can choose multiple NUM_WORKER to run step by step.
export SPARK_LOCAL_IP="127.0.0.1" # Resolve Loopback IP Warning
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
export ALPHA="2"                  # Dummy factor for OALLOC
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
#          "perkeymedian" = one median per distinct key. "globalmedian" = the single pair at the midpoint of the globally sorted data. 
#          "histogram-k=n" = an optimized version of histogram when k=n (Sampling can not get an exact histogram)
# Set REDUCER_JOB="" to skip the Reducer-Side Job, only do Rya MapReduce Shuffle
export REDUCER_JOBS=",histogram,globalsort,perkeymedian,globalmedian,invertedindex,pagerank,histogram-k=n"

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
export VALUE_STRING="false"    # Only for REDUCER_JOB="perkeymedian", and InputFile="Enron"+VALUE_COLUMN_INDEX="1"
# VALUE_STRING_WIDTH: how many leading bytes of that STRING the per-key median compares. 0 = the whole
# record width. A smaller width is faster, the oblivious sort carries ceil(W/7) words per slot, 
# a width that is too small may fail.
# Enron Message-ID is <seq>.<timestamp>.JavaMail.evans@thyme: the suffix is identical, 
# only the first 22 bytes can decide a comparison and 24 is exact.
# Options: 0, 14, 21, 24
export VALUE_STRING_WIDTH="14" # Only for REDUCER_JOB="perkeymedian"+VALUE_STRING="true"
# --------------------------------------------------------

# ------------------ [Other Configure] -------------------
# Spark switches its payload compressors on by default (spark.shuffle.compress, spark.shuffle.spill.compress and spark.broadcast.compress), 
# and it compresses a block BEFORE encrypting it, so the ciphertext LENGTH  is not oblivious and depends on key distribution.
# We therefore keep compression OFF.
export SPARK_COMPRESSION="false"   # "true" restores Spark default compression.
# Better to set these 3 to be "false" to avoid ".persist(StorageLevel.MEMORY_AND_DISK_SER)" when doing performence comparison
export STORE_IN_CACHE="false"      # Set to "true" trigger the ".persist(StorageLevel.MEMORY_AND_DISK_SER)" and store the result for futher use.
# The "STORE_IN_CACHE" will automatically set to be "true" when any of the following 2 is "true".
export CHECK_CORRECTNESS="true"   # Set to "true" to verify correctness of our algorithm.
export SAVE_RESULT="false"         # Set to "true" to save the result to Reducer_Results/
# REPETITIONS - TOTAL number of runs per experiment.
# The FIRST repetition is a WARM-UP, run #1 is reliably slower.
# So the median is taken over (REPETITIONS - 1) measured runs:
#     REPETITIONS=4  ->  1 warm-up + 3 measured, median of 3   <- recommended
#     REPETITIONS=2  ->  1 warm-up + 1 measured, median = that single run
#     REPETITIONS=1  ->  no warm-up; the single run IS the measured run
export REPETITIONS="1"
# Allow system to sleep while release memory between every repetition,
# otherwise, it's easy to get OOM and killed by system when memory is not enough.
export SLEEPING_TIME="2000"       # Milliseconds, here "3000" -> 3s
# --------------------------------------------------------

# ------------------ [Configure Memory] ------------------
# JVM Memory Override
# Can't be equal or larger than the actual memory size of your VM
# Our experiment was conducted on a powerful Server, if Xmx is small, then it's easy to get Java OOM
export XMX_MEM="12G" # Max
export XMS_MEM="2G"  # Initial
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
# ------------------------------------------------------




# ===================================================================
# Pre-check all Input Files and Key Column Names before Experiment
# ===================================================================
echo -e "\n===================================================================="
echo "0. Validating Input Files and Key Columns..."
# OHIST_METHOD builds the exact k-slot histogram, SAMPLING_METHOD the sampled one: at least one must be set.
# (RyaJobs then checks, for every REDUCER_JOB, that the one that job uses is set.)
if [ -z "$OHIST_METHOD" ] && [ -z "$SAMPLING_METHOD" ]; then
    echo "[Error] OHIST_METHOD and SAMPLING_METHOD are both empty: set at least one of them."
    exit 1
fi

IFS=',' read -r -a files_array <<< "$INPUT_FILES"
IFS=',' read -r -a keys_array <<< "$KEY_COLUMN_NAMES"

if [ "${#files_array[@]}" -ne "${#keys_array[@]}" ]; then
    echo "[Error] The number of INPUT_FILES (${#files_array[@]}) does not match KEY_COLUMN_NAMES (${#keys_array[@]})!"
    exit 1
fi

for i in "${!files_array[@]}"; do
    full_path="${INPUT_DIRECTORY}${files_array[$i]}"
    key_col="${keys_array[$i]}"

    # Check if file exists
    if [ ! -f "$full_path" ]; then
        echo "[Error] File does not exist: $full_path"
        exit 1
    fi

    # Read the first line (header) and strip carriage returns (\r)
    header=$(head -n 1 "$full_path" | tr -d '\r')
    
    # Check if the key column exists in the header
    if [[ "$header" != *"$key_col"* ]]; then
        echo "[Error] Key column '$key_col' not found in the header of $full_path"
        echo "        Actual Header: $header"
        exit 1
    fi
    echo "  [✓] Validated: ${files_array[$i]} (Key Column: $key_col)"
done
echo "All Input Files validated successfully."
echo "===================================================================="

# Make sure these working directory exist for SGX mount.
mkdir -p "$PWD/Reducer_Results"
mkdir -p "$PWD/result_plot"
# spark.local.dir is where Spark writes every shuffle block. It has to live on a LOCAL Linux
# filesystem. Under WSL2 a $PWD beneath /mnt/ is a 9p passthrough to the Windows filesystem, and
# Spark's shuffle is a many-small-writes workload, which is the worst case for 9p.
# The default stays $PWD/spark_tmp because the Gramine manifest mounts that directory into the
# enclave for the SGX run. Only a $PWD under /mnt/ is redirected, and SPARK_TMP_DIR overrides both.
if [ -z "${SPARK_TMP_DIR:-}" ]; then
  case "$PWD" in
    # NOT /tmp: under WSL /tmp is a tmpfs, i.e. RAM, so shuffle blocks written there are
    # taken out of the same memory the JVM heap needs. $HOME is on the real disk.
    /mnt/*) SPARK_TMP_DIR="$HOME/spark_tmp_$(id -u)"
            echo "[!] \$PWD is on a /mnt passthrough (9p). Using $SPARK_TMP_DIR for spark.local.dir;"
            echo "    set SPARK_TMP_DIR yourself to override." ;;
    *)      SPARK_TMP_DIR="$PWD/spark_tmp" ;;
  esac
fi
export SPARK_TMP_DIR
mkdir -p "$SPARK_TMP_DIR"
# Shuffle blocks written to a RAM-backed filesystem compete with the JVM heap for the same memory.
SPARK_TMP_FSTYPE=$(df --output=fstype "$SPARK_TMP_DIR" | tail -1)
case "$SPARK_TMP_FSTYPE" in
  tmpfs|ramfs) echo "[!] $SPARK_TMP_DIR is on $SPARK_TMP_FSTYPE (RAM). Shuffle spill will eat RAM;"
               echo "    point SPARK_TMP_DIR at a real disk." ;;
esac

# ===================================================================
# Start Running Experiment
# ===================================================================
echo -e "\n===================================================================="
echo "1. Building the Fat Jar (via sbt-assembly)..."
JAR_PATH="target/scala-2.12/RyaJobs.jar" # Note: Jar name relies on build.sbt settings
if [ "$RE_BUILD" == "true" ]; then
    echo "[RE_BUILD] Rebuilding Scala Fat Jar..."
    sbt -batch clean 'set assembly / mainClass := Some("Rya.RyaJobs")' assembly < /dev/null
    # stdin redirected: sbt puts the terminal into raw/non-blocking mode and does not
    # always restore it, which can make the shell's own read of this script fail with
    # "error reading input file: No data available" on the next line.
else
    echo "[RE_BUILD=false] Skip rebuilding existing jar."
fi
if [ ! -f "$JAR_PATH" ]; then
    echo "[Error] Fat Jar build missing: $JAR_PATH"
    exit 1
fi
if ! jar tf "$JAR_PATH" >/dev/null 2>&1; then
    echo "[Error] Jar invalid, need rebuild!"
    exit 1
fi
echo "===================================================================="

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^} (via Makefile)..."
if [ "$EXEC_MODE" == "sgx" ]; then
    echo "Building Gramine SGX Signature..."
    make clean
    make SGX=1
    RUN_CMD="gramine-sgx"
elif [ "$EXEC_MODE" == "direct" ]; then
    echo "Building Gramine Direct Manifest..."
    make clean
    make SGX=0
    RUN_CMD="gramine-direct"
else
    echo "Native Java Execution (No Gramine needed)..."
    RUN_CMD=""
fi
echo "===================================================================="

echo -e "\n===================================================================="
echo "3. Starting RYA Spark Jobs"
echo "# ------------------ [System Configure] -------------------"
echo "Input Directory: $INPUT_DIRECTORY"
echo "Input Files: $INPUT_FILES"
echo "Key Column Names: $KEY_COLUMN_NAMES"
echo ""
echo "JVM Memory: Xmx (Max): $XMX_MEM, Xms (Initial): $XMS_MEM"
echo "Command Runner: ${RUN_CMD:-"Native Java (no gramine)"}"
echo ""
echo "# ------------------- [Rya Configure] ---------------------"
echo "Number of Workers (Weavers, Reducers, Spark Cores): $NUM_WORKERS"
echo "Reducer Jobs: ${REDUCER_JOBS:-"Skip Reducer Jobs (Only Rya MapReduce Shuffle)"}"
echo "alpha: $ALPHA"
echo "numUniqueKeys (k): $NUM_UNIQUE_KEYS"
echo "OALLOC security: $OALLOC_SECURITY (lambda: $LAMBDA)"
echo "bitonic version: $BITONIC_VERSION, sampling: $SAMPLING (beta: $BETA), hist padding: $HIST_PADDING"
echo "ohist method: ${OHIST_METHOD:-"(none)"}, sampling method: ${SAMPLING_METHOD:-"(none)"}"
echo -e "====================================================================\n"

# Run the RyaJobs.jar by "-jar $JAR_PATH".
# --XX for JVM Native Memory and GC constraints to prevent SGX EPC malloc failures.
# --add-opens to mute Kryo/Spark reflective access warnings.
# -Dlog4j to mute Spark "rm -f" warnings.
# spark.local.dir indicates the working dir of spark in TEE.
$RUN_CMD java -Xmx$XMX_MEM -Xms$XMS_MEM \
    -XX:+UseG1GC \
    -XX:MaxMetaspaceSize=512m \
    -XX:ReservedCodeCacheSize=256m \
    -XX:MaxDirectMemorySize=8G \
    --add-opens=java.base/java.nio=ALL-UNNAMED \
    --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
    --add-opens=java.base/java.lang.invoke=ALL-UNNAMED \
    --add-opens=java.base/java.util=ALL-UNNAMED \
    --add-opens=java.base/java.lang=ALL-UNNAMED \
    -Dlog4j.configuration="file:$PWD/spark-log4j.properties" \
    -Dspark.local.dir="$SPARK_TMP_DIR" \
    -DINPUT_DIRECTORY="$INPUT_DIRECTORY" \
    -DINPUT_FILES="$INPUT_FILES" \
    -DKEY_COLUMN_NAMES="$KEY_COLUMN_NAMES" \
    -DOSORT_ALGO="$OSORT_ALGO" \
    -DBITONIC_VERSION="$BITONIC_VERSION" \
    -DOALLOC_SECURITY="$OALLOC_SECURITY" \
    -DLAMBDA="$LAMBDA" \
    -DBITONIC_BLOCK_KB="$BITONIC_BLOCK_KB" \
    -DOCOMPACT_ALGO="$OCOMPACT_ALGO" \
    -DOHIST_METHOD="$OHIST_METHOD" \
    -DOSHUFFLE_ALGO="$OSHUFFLE_ALGO" \
    -DNUM_WORKERS="$NUM_WORKERS" \
    -DBATCH_SIZE="$BATCH_SIZE" \
    -DNUM_UNIQUE_KEYS="$NUM_UNIQUE_KEYS" \
    -DSAMPLING="$SAMPLING" \
    -DHIST_PADDING="$HIST_PADDING" \
    -DSAMPLING_METHOD="$SAMPLING_METHOD" \
    -DBETA="$BETA" \
    -DGLOBAL_SEED="$GLOBAL_SEED" \
    -DALPHA="$ALPHA" \
    -DSPARK_COMPRESSION="$SPARK_COMPRESSION" \
    -DSTORE_IN_CACHE="$STORE_IN_CACHE" \
    -DCHECK_CORRECTNESS="$CHECK_CORRECTNESS" \
    -DSAVE_RESULT="$SAVE_RESULT" \
    -DREPETITIONS="$REPETITIONS" \
    -DSLEEPING_TIME="$SLEEPING_TIME" \
    -DREDUCER_JOBS="$REDUCER_JOBS" \
    -DDOC_ID_COLUMN_INDEX="$DOC_ID_COLUMN_INDEX" \
    -DVALUE_COLUMN_INDEX="$VALUE_COLUMN_INDEX" \
    -DVALUE_STRING="$VALUE_STRING" \
    -DVALUE_STRING_WIDTH="$VALUE_STRING_WIDTH" \
    -DMANUALLY_SET_SPARK_MEMORY="$MANUALLY_SET_SPARK_MEMORY" \
    -DSPARK_MEMORY_FRACTION="$SPARK_MEMORY_FRACTION" \
    -DSPARK_MEMORY_STORAGE_FRACTION="$SPARK_MEMORY_STORAGE_FRACTION" \
    -DMEMORY_MONITOR="$MEMORY_MONITOR" \
    -jar "$JAR_PATH"

