#!/bin/bash

# ==============================================================================
# RYA Protocol Config & Run
# ==============================================================================

# =============== [CONFIGURATION SECTION] ================
# -------------- [Configure Execution Mode] --------------
# Execution Mode Selection: "native" (no gramine), "direct" (gramine-direct), or "sgx" (gramine-sgx)
EXEC_MODE="sgx"

# --------------------- [re-build?] ----------------------
# Only rebuild java .jar, we will always refresh SGX manifest/signature
export RE_BUILD="true"
# --------------------------------------------------------

# ------------------ [Configure Input & Jobs Groups] -------------------
# Gramine SGX only supports exact address, no "../../"
export INPUT_DIRECTORY="/home/cc/Rya/Datasets/processed_data/"

# We will retry up to 3 times if the group crashed.
# --- Group 1 Configuration ---
export INPUT_FILES1="Enron_Exploded_Rya_Input_2^26.csv"
export KEY_COLUMN_NAMES1="Word"
export REDUCER_JOBS1=",globalsort"
export NUM_WORKERS1="2,4,8"

# --- Group 2 Configuration ---
export INPUT_FILES2="Enron_Exploded_Rya_Input_2^26.csv"
export KEY_COLUMN_NAMES2="Word"
export REDUCER_JOBS2="median,invertedindex"
export NUM_WORKERS2="2,4,8"

# --- Group 3 Configuration ---
export INPUT_FILES3="yellow_tripdata_20212022_Rya_Input_2^25.csv"
export KEY_COLUMN_NAMES3="pulocationid"
export REDUCER_JOBS3=",globalsort,median,invertedindex"
export NUM_WORKERS3="2,4,8"

# --- Group 4 Configuration ---
export INPUT_FILES4="pokec-relations_Rya_Input_2^24.csv"
export KEY_COLUMN_NAMES4="source_node"
export REDUCER_JOBS4="pagerank"
export NUM_WORKERS4="2,4"

# --- Group 5 Configuration ---
export INPUT_FILES5="pokec-relations_Rya_Input_2^24.csv"
export KEY_COLUMN_NAMES5="source_node"
export REDUCER_JOBS5="pagerank"
export NUM_WORKERS5="8"
# --------------------------------------------------------


# ------------- [Configure Spark MapReduce] --------------
export SPARK_LOCAL_IP="127.0.0.1" # Resolve Loopback IP Warning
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
export XMS_MEM="6G" # Initial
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
# Pre-check all Input Files and Key Column Names before Experiment
# ===================================================================
echo -e "\n===================================================================="
echo "0. Validating Input Files and Key Columns across all 3 groups..."

for g in 1 2 3 4 5; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    
    CURRENT_GROUP_FILES="${!var_files}"
    CURRENT_GROUP_KEYS="${!var_keys}"

    IFS=',' read -r -a files_array <<< "$CURRENT_GROUP_FILES"
    IFS=',' read -r -a keys_array <<< "$CURRENT_GROUP_KEYS"

    if [ "${#files_array[@]}" -ne "${#keys_array[@]}" ]; then
        echo "[Error] Group $g: The number of INPUT_FILES (${#files_array[@]}) does not match KEY_COLUMN_NAMES (${#keys_array[@]})!"
        exit 1
    fi

    for i in "${!files_array[@]}"; do
        full_path="${INPUT_DIRECTORY}${files_array[$i]}"
        key_col="${keys_array[$i]}"

        if [ ! -f "$full_path" ]; then
            echo "[Error] Group $g: File does not exist: $full_path"
            exit 1
        fi

        header=$(head -n 1 "$full_path" | tr -d '\r')
        
        if [[ "$header" != *"$key_col"* ]]; then
            echo "[Error] Group $g: Key column '$key_col' not found in the header of $full_path"
            echo "        Actual Header: $header"
            exit 1
        fi
        echo "  [✓] Group $g Validated: ${files_array[$i]} (Key Column: $key_col)"
    done
done
echo "All Groups and Input Files validated successfully."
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
    /mnt/*) SPARK_TMP_DIR="/tmp/spark_tmp_$(id -u)"
            echo "[!] \$PWD is on a /mnt passthrough (9p). Using $SPARK_TMP_DIR for spark.local.dir;"
            echo "    set SPARK_TMP_DIR yourself to override." ;;
    *)      SPARK_TMP_DIR="$PWD/spark_tmp" ;;
  esac
fi
export SPARK_TMP_DIR
mkdir -p "$SPARK_TMP_DIR"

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
echo "JVM Memory: Xmx (Max): $XMX_MEM, Xms (Initial): $XMS_MEM"
echo "Command Runner: ${RUN_CMD:-"Native Java (no gramine)"}"
echo "# ------------------- [Rya Configure] ---------------------"
echo "alpha: $ALPHA"
echo -e "====================================================================\n"



# Outer Loop: Run multiple times, once for each complete Group configuration
for g in 1 2 3 4 5; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    var_jobs="REDUCER_JOBS$g"
    var_workers="NUM_WORKERS$g"

    # Extract full strings directly (keeping all commas intact for Java-side parsing)
    CURRENT_GROUP_FILES="${!var_files}"
    CURRENT_GROUP_KEYS="${!var_keys}"
    CURRENT_GROUP_JOBS="${!var_jobs}"
    CURRENT_GROUP_WORKERS="${!var_workers}"

    echo "===================================================================="
    echo ">>> Starting Complete Group Run $g"
    echo ">>> Passing Complete Files: $CURRENT_GROUP_FILES"
    echo ">>> Passing Complete Workers: $CURRENT_GROUP_WORKERS"
    echo ">>> Passing Complete Jobs: ${CURRENT_GROUP_JOBS:-"Shuffle-Only"}"
    echo "===================================================================="

    MAX_RETRIES=3
    CURRENT_RETRY=0
    JOB_SUCCESS=false

    # Retry Loop: Wrap the entire group execution inside the Check Loop guard
    while [ $CURRENT_RETRY -lt $MAX_RETRIES ]; do
        
        if [ $CURRENT_RETRY -gt 0 ]; then
            echo "     [Retry] Attempt $((CURRENT_RETRY + 1)) of $MAX_RETRIES for Group $g..."
        fi

        # Execute the Java program with all comma-separated variables untouched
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
            -DINPUT_FILES="$CURRENT_GROUP_FILES" \
            -DKEY_COLUMN_NAMES="$CURRENT_GROUP_KEYS" \
            -DOSORT_ALGO="$OSORT_ALGO" \
            -DBITONIC_BLOCK_KB="$BITONIC_BLOCK_KB" \
            -DOCOMPACT_ALGO="$OCOMPACT_ALGO" \
            -DOHIST_METHOD="$OHIST_METHOD" \
            -DOSHUFFLE_ALGO="$OSHUFFLE_ALGO" \
            -DNUM_WORKERS="$CURRENT_GROUP_WORKERS" \
            -DBATCH_SIZE="$BATCH_SIZE" \
            -DALPHA="$ALPHA" \
            -DSPARK_COMPRESSION="$SPARK_COMPRESSION" \
            -DSTORE_IN_CACHE="$STORE_IN_CACHE" \
            -DCHECK_CORRECTNESS="$CHECK_CORRECTNESS" \
            -DSAVE_RESULT="$SAVE_RESULT" \
            -DREPETITIONS="$REPETITIONS" \
            -DSLEEPING_TIME="$SLEEPING_TIME" \
            -DREDUCER_JOBS="$CURRENT_GROUP_JOBS" \
            -DDOC_ID_COLUMN_INDEX="$DOC_ID_COLUMN_INDEX" \
            -DVALUE_COLUMN_INDEX="$VALUE_COLUMN_INDEX" \
            -DVALUE_STRING="$VALUE_STRING" \
            -DVALUE_STRING_WIDTH="$VALUE_STRING_WIDTH" \
            -DMANUALLY_SET_SPARK_MEMORY="$MANUALLY_SET_SPARK_MEMORY" \
            -DSPARK_MEMORY_FRACTION="$SPARK_MEMORY_FRACTION" \
            -DSPARK_MEMORY_STORAGE_FRACTION="$SPARK_MEMORY_STORAGE_FRACTION" \
            -DMEMORY_MONITOR="$MEMORY_MONITOR" \
            -jar "$JAR_PATH"
            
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
                echo "     Cleaning temporary directories and sleeping for 60 seconds to release memory..."
                rm -rf "$PWD/spark_tmp"/*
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
        rm -rf "$PWD/spark_tmp"/*
        sleep 10
        
        # Continue to the next iteration of the `for g in 1 2 3 4 5; do` loop
        continue
    fi
    
    # Post-group safe cleanup
    rm -rf "$PWD/spark_tmp"/*
    sleep 10
done

echo "===================================================================="
echo "All Experiment Groups execution finished. Check result.csv for status."
echo "===================================================================="


echo -e "\n===================================================================="
echo ">>> Phase 1 (Rya Jobs) Complete."
echo ">>> Transitioning to Phase 2: Weave Jobs..."
echo "===================================================================="

# Change directory to where Weave is located
cd /home/cc/Rya/Experiment/Baseline_Weave_Jobs || { echo "[Fatal Error] Directory /home/cc/Rya/Experiment/Baseline_Weave_Jobs not found!"; exit 1; }

# Execute the second script
chmod u+x run_baseline_Weave_Jobs_Loops.sh
./run_baseline_Weave_Jobs_Loops.sh
