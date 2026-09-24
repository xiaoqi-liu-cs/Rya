#!/bin/bash

# ==============================================================================
# OPAQUE Protocol Config & Run
# ==============================================================================

# =============== [CONFIGURATION SECTION] ================
# -------------- [Configure Execution Mode] --------------
# Execution Mode Selection: "native" (no gramine), "direct" (gramine-direct), or "sgx" (gramine-sgx)
EXEC_MODE="sgx"

# --------------------- [re-build?] ----------------------
# Only rebuild java .jar, we will always refresh SGX manifest/signature
export RE_BUILD="true"
# --------------------------------------------------------

# ------------------ [Configure Input] -------------------
# Gramine SGX only supports exact address, no "../../"
export INPUT_DIRECTORY="/home/cc/Rya/Python_Generate_Data/data_benchmark/"
# Can contain one file or multiple comma-separated files
export INPUT_FILES="random_2^20Rows_2^14Keys.csv,random_2^22Rows_2^14Keys.csv,random_2^24Rows_2^14Keys.csv,random_2^26Rows_2^14Keys.csv"
export KEY_COLUMN_NAMES="column0,column0,column0,column0"
# Real Datasets Example:
# export INPUT_DIRECTORY="/home/cc/Rya/Datasets/processed_data/"
# INPUT_FILES="Enron_Exploded_Rya_Input_2^26.csv,yellow_tripdata_20212022_Rya_Input_2^25.csv"
# export KEY_COLUMN_NAMES="Word,pulocationid"
# For PageRank:
# INPUT_FILES="pokec-relations_Rya_Input_2^24.csv"
# export KEY_COLUMN_NAMES="source_node"
# --------------------------------------------------------

# ------------- [Configure Spark MapReduce] --------------
# NUM_REDUCERS = SPARK_CORES = NUM_WORKERS = s, the number of column sort partitions
export NUM_WORKERS="2,4,8"        # Can choose multiple NUM_WORKER to run step by step.
export SPARK_LOCAL_IP="127.0.0.1" # Resolve Loopback IP Warning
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

# Cache-blocking budget for ONE bitonic block, in KB (0 disables), only read when OPAQUE_LOCAL_SORT="OsortWhole"。
export BITONIC_BLOCK_KB="256"
# --------------------------------------------------------

# ------------ [Configure Reducer-side Job] --------------
# The specific Reducer-side Job to run.
# Options: "histogram", "globalsort", "globalmedian", "pagerank".
#          Opaque runs "globalmedian" (a PUBLIC rank of its already globally sorted output) but
#          not "perkeymedian" / "invertedindex", which are per-key non-associative reduces.  
# Set REDUCER_JOB="" to skip the Reducer-Side Job, only do Opaque Shuffle
# Opaque does not support Non-Associative jobs (like Median & InvertedIndex) since the same keys will be split to different workers.
export REDUCER_JOBS=",histogram,globalsort,globalmedian,pagerank" # Can choose multiple REDUCER_JOB to run step by step.
# --------------------------------------------------------

# ------------------ [Other Configure] -------------------
# Spark switches its payload compressors on by default (spark.shuffle.compress, spark.shuffle.spill.compress and spark.broadcast.compress), 
# and it compresses a block BEFORE encrypting it, so the ciphertext LENGTH  is not oblivious and depends on key distribution.
# We therefore keep compression OFF.
export SPARK_COMPRESSION="false"   # "true" restores Spark default compression.
# Better to set these 3 to be "false" to avoid ".persist(StorageLevel.MEMORY_AND_DISK_SER)" when doing performence comparison
export STORE_IN_CACHE="false"      # Set to "true" trigger the ".persist(StorageLevel.MEMORY_AND_DISK_SER)" and store the result for futher use.
# The "STORE_IN_CACHE" will automatically set to be "true" when any of the following 2 is "true".
export CHECK_CORRECTNESS="false"   # Set to "true" to verify correctness of our algorithm.
export SAVE_RESULT="false"         # Set to "true" to save the result to Reducer_Results/
# REPETITIONS - TOTAL number of runs per experiment.
# The FIRST repetition is a WARM-UP, run #1 is reliably slower.
# So the median is taken over (REPETITIONS - 1) measured runs:
#     REPETITIONS=4  ->  1 warm-up + 3 measured, median of 3   <- recommended
#     REPETITIONS=2  ->  1 warm-up + 1 measured, median = that single run
#     REPETITIONS=1  ->  no warm-up; the single run IS the measured run
export REPETITIONS="4"
# Allow system to sleep while release memory between every repetition,
# otherwise, it's easy to get OOM and killed by system when memory is not enough.
export SLEEPING_TIME="20000"       # Milliseconds, here "3000" -> 3s
# --------------------------------------------------------

# ------------------ [Configure Memory] ------------------
# JVM Memory Override
# Can't be equal or larger than the actual memory size of your VM
# Our experiment was conducted on a powerful Server, if Xmx is small, then it's easy to get Java OOM
export XMX_MEM="96G" # Max
export XMS_MEM="6G"  # Initial
# Spark's default 0.6 / 0.5 assigns 60% of the heap to Spark's own storage/execution pools, leaving
# only 40% for the algorithm's own arrays (a task materialises its whole partition as Java objects).
# We can manually assign the max memory for Spark, like 0.1 -> 10%, leaving 90% for the algorithm.
# Keep "false" to use Spark's own defaults (memory.fraction 0.6, storageFraction 0.5).
# Set it to "true" ONLY when a run dies with OutOfMemoryError.
export MANUALLY_SET_SPARK_MEMORY="false"
export SPARK_MEMORY_FRACTION="0.1"
export SPARK_MEMORY_STORAGE_FRACTION="0.5"
# MEMORY_MONITOR - "true" prints [5] MEMORY BREAKDOWN at the end of every repetition: a sampler thread
# (every 250 ms, -DMEM_PROBE_MS) records where the memory went - Java heap, Spark's pools, Netty, the
# JVM's reservations and, in sgx, Gramine. Off by default: the thread costs a little CPU.
export MEMORY_MONITOR="false"
# --------------------------------------------------------



# ===================================================================
# Pre-check all Input Files and Key Column Names before Experiment
# ===================================================================
echo -e "\n===================================================================="
echo "0. Validating Input Files and Key Columns..."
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
JAR_PATH="target/scala-2.12/OpaqueJobs.jar" # Note: Jar name relies on build.sbt settings
if [ "$RE_BUILD" == "true" ]; then
    echo "[RE_BUILD] Rebuilding Scala Fat Jar..."
    sbt -batch clean 'set assembly / mainClass := Some("Opaque.OpaqueJobs")' assembly < /dev/null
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
echo "3. Starting OPAQUE Protocol"
echo "# ------------------ [System Configure] -------------------"
echo "Input Directory: $INPUT_DIRECTORY"
echo "Input Files: $INPUT_FILES"
echo "Key Column Names: $KEY_COLUMN_NAMES"
echo ""
echo "JVM Memory: Xmx (Max): $XMX_MEM, Xms (Initial): $XMS_MEM"
echo "Command Runner: ${RUN_CMD:-"Native Java (no gramine)"}"
echo ""
echo "# ------------------- [Opaque Configure] -------------------"
echo "Number of Workers (column sort partitions s = Reducers = Spark Cores): $NUM_WORKERS"
echo "Reducer Jobs: ${REDUCER_JOBS:-"Skip Reducer Jobs (Only Rya MapReduce Shuffle)"}"
echo "Opaque protocol parameters: none (no alpha / beta / delta)"
echo -e "====================================================================\n"

# Run the OpaqueJobs.jar by "-jar $JAR_PATH".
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
    -DNUM_WORKERS="$NUM_WORKERS" \
    -DOPAQUE_LOCAL_SORT="$OPAQUE_LOCAL_SORT" \
    -DOM_SIZE_RECORDS="$OM_SIZE_RECORDS" \
    -DBITONIC_BLOCK_KB="$BITONIC_BLOCK_KB" \
    -DSPARK_COMPRESSION="$SPARK_COMPRESSION" \
    -DSTORE_IN_CACHE="$STORE_IN_CACHE" \
    -DCHECK_CORRECTNESS="$CHECK_CORRECTNESS" \
    -DSAVE_RESULT="$SAVE_RESULT" \
    -DREPETITIONS="$REPETITIONS" \
    -DSLEEPING_TIME="$SLEEPING_TIME" \
    -DREDUCER_JOBS="$REDUCER_JOBS" \
	-DMANUALLY_SET_SPARK_MEMORY="$MANUALLY_SET_SPARK_MEMORY" \
    -DSPARK_MEMORY_FRACTION="$SPARK_MEMORY_FRACTION" \
    -DSPARK_MEMORY_STORAGE_FRACTION="$SPARK_MEMORY_STORAGE_FRACTION" \
    -DMEMORY_MONITOR="$MEMORY_MONITOR" \
    -jar "$JAR_PATH"

