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
# Opaque (NSDI'17) has NO tunable protocol parameter.
#   - no ALPHA : column sort's partition balance (Sec. 5.1.2) equalises the traffic structurally,
#                so there is no capacity threshold and no data-dependent dummy injection.
#   - no BETA  : Opaque never builds a histogram, so there is nothing to sample.
#   - no DELTA : nothing to compensate for.
# The whole layout follows from N and the worker count: r = the smallest multiple of lcm(s,2) that
# is >= ceil(N/s) and >= 2(s-1)^2, and the padding is exactly s*r - N dummies.
# The oblivious memory (Sec. 3.2) is configured below; it does change the algorithm when
# OPAQUE_LOCAL_SORT=IntraSort, and is otherwise only recorded.
# --- Opaque Sec. 5.1.1: intra-machine sorting -----------------------------------------------
# OPAQUE_LOCAL_SORT picks the branch. Both Opaque names are the paper's own words:
#   QuickSortWhole - Sec. 5.1.1 first branch, "sort using quicksort". One column is assumed to
#                    fit in the OM. Default, cheapest, most favourable to Opaque.
#   IntraSort      - Sec. 5.1.1 second branch, "a sorting network called bitonic sort over the
#                    blocks". Cut the column into OM-sized blocks, quicksort each, then merge
#                    them through a bitonic network. Driven by OM_SIZE_MB below.
#   OsortWhole     - NOT Opaque. Rya's element-level bitonic sort. Ablation only; it overstates
#                    Opaque's cost, so do not use it for a headline number.
export OPAQUE_LOCAL_SORT="QuickSortWhole"

# OM_SIZE_MB is the size of the oblivious memory (Opaque Sec. 3.2). It is the ONE size that
# matters; 0 means the OM is assumed to hold a whole column, which makes "IntraSort" behave like
# "QuickSortWhole". A comparator holds TWO blocks at once, so one block is OM_SIZE_MB / 2.
export OM_SIZE_MB="0"

# OM_RECORD_BYTES is NOT a second size. It is the accounting rate used to convert an OM size in
# MB into a number of records, stated explicitly so that a reported OM size means the same thing
# across runs.  records per block = OM_SIZE_MB * 1MB / (2 * OM_RECORD_BYTES)
export OM_RECORD_BYTES="128"

# SORT_BLOCK_KB optionally overrides the derived block size directly, in KB. This is the quantity
# Opaque's own Fig. 10b sweeps ("Oblivious sort block size"). Leave at 0 to derive it from
# OM_SIZE_MB, which is the physically meaningful thing to set.
# NOTE: deliberately NOT named BITONIC_BLOCK_KB - that property already exists in this project,
# where it is the CACHE-BLOCKING STRIDE of Rya's BitonicSort_Record that PageRank's join uses.
export SORT_BLOCK_KB="0"
export GLOBAL_SEED="42" # Random Seed
# --------------------------------------------------------

# ------------ [Configure Reducer-side Job] --------------
# The specific Reducer-side Job to run.
# Options: "histogram", "globalsort", "pagerank".  
# Set REDUCER_JOB="" to skip the Reducer-Side Job, only do Opaque Shuffle
# Opaque does not support Non-Associative jobs (like InvertedIndex & Median) since the same keys will be split to different workers.
#export REDUCER_JOBS=",histogram,globalsort,pagerank" # Can choose multiple REDUCER_JOB to run step by step.
export REDUCER_JOBS=""

# Word is automatically set to Key!
# Specify which column do you want to consider as docID when processing invertedIndex Job.
# Must be an integer, the index of the column you want.
export DOC_ID_COLUMN_INDEX="1" # Only for REDUCER_JOB="invertedindex"
# --------------------------------------------------------

# ------------------ [Other Configure] -------------------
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

# ------------------- [Configure JVM] --------------------
# JVM Memory Override
# Can't be equal or larger than the actual memory size of your VM
# Our experiment was conducted on a powerful Server, if Xmx is small, then it's easy to get Java OOM
export XMX_MEM="96G" # Max
export XMS_MEM="6G" # Initial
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
mkdir -p "$PWD/spark_tmp"

# ===================================================================
# Start Running Experiment
# ===================================================================
echo -e "\n===================================================================="
echo "1. Building the Fat Jar (via sbt-assembly)..."
JAR_PATH="target/scala-2.12/OpaqueJobs.jar" # Note: Jar name relies on build.sbt settings
if [ "$RE_BUILD" == "true" ]; then
    echo "[RE_BUILD] Rebuilding Scala Fat Jar..."
    sbt -batch clean 'set assembly / mainClass := Some("Opaque.OpaqueJobs")' assembly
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
    -Dspark.local.dir="$PWD/spark_tmp" \
    -DINPUT_DIRECTORY="$INPUT_DIRECTORY" \
    -DINPUT_FILES="$INPUT_FILES" \
    -DKEY_COLUMN_NAMES="$KEY_COLUMN_NAMES" \
    -DNUM_WORKERS="$NUM_WORKERS" \
    -DOPAQUE_LOCAL_SORT="$OPAQUE_LOCAL_SORT" \
    -DOM_SIZE_MB="$OM_SIZE_MB" \
    -DOM_RECORD_BYTES="$OM_RECORD_BYTES" \
    -DSORT_BLOCK_KB="$SORT_BLOCK_KB" \
    -DGLOBAL_SEED="$GLOBAL_SEED" \
    -DSTORE_IN_CACHE="$STORE_IN_CACHE" \
    -DCHECK_CORRECTNESS="$CHECK_CORRECTNESS" \
    -DSAVE_RESULT="$SAVE_RESULT" \
    -DREPETITIONS="$REPETITIONS" \
    -DSLEEPING_TIME="$SLEEPING_TIME" \
    -DREDUCER_JOBS="$REDUCER_JOBS" \
    -DDOC_ID_COLUMN_INDEX="$DOC_ID_COLUMN_INDEX" \
    -jar "$JAR_PATH"

