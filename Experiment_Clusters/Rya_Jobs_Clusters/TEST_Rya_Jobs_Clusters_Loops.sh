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
export RE_BUILD="false"
# --------------------------------------------------------

# ------------------ [Configure Input & Jobs Groups] -------------------
# Gramine SGX only supports exact address, no "../../"
export INPUT_DIRECTORY="/mnt/hgfs/VM_Shared_Data/Old-Rya/Python_Generate_Data/data_benchmark/"

# --- Group 1 Configuration ---
export INPUT_FILES1="random_2^20Rows_2^14Keys_2Cols.csv"
export KEY_COLUMN_NAMES1="column0"
export REDUCER_JOBS1=""
export NUM_WORKERS1="4"

# --- Group 2 Configuration ---
export INPUT_FILES2="random_2^20Rows_2^14Keys_2Cols.csv"
export KEY_COLUMN_NAMES2="column0"
export REDUCER_JOBS2="globalsort"
export NUM_WORKERS2="4"

# --- Group 3 Configuration ---
export INPUT_FILES3="random_2^20Rows_2^14Keys_2Cols.csv"
export KEY_COLUMN_NAMES3="column0"
export REDUCER_JOBS3="median"
export NUM_WORKERS3="4"

# --- Group 4 Configuration ---
export INPUT_FILES4="random_2^20Rows_2^14Keys_2Cols.csv"
export KEY_COLUMN_NAMES4="column0"
export REDUCER_JOBS4="invertedindex"
export NUM_WORKERS4="4"

# --- Group 5 Configuration ---
export INPUT_FILES5="random_2^20Rows_2^14Keys_2Cols.csv"
export KEY_COLUMN_NAMES5="column0"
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
export REPETITIONS="1"
# Allow system to sleep while release memory between every repetition,
# otherwise, it's easy to get OOM and killed by system when memory is not enough.
export SLEEPING_TIME="2000"       # Milliseconds, here "3000" -> 3s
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
# Track the success status of Group 2 and Group 3 to determine if we should skip Group 4 and 5
GROUP2_SUCCESS=false
GROUP3_SUCCESS=false

# Outer Loop: Run multiple times, once for each complete Group configuration
for g in 1 2 3 4 5; do

# >>>>>>>>>>>>>>>>>>>>>>>>>>>>>> NEW CONDITIONAL SKIP LOGIC <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
    # Check if we are at Group 4 or 5, and if both Group 2 and 3 were successful
    if [ "$g" -eq 4 ] || [ "$g" -eq 5 ]; then
        if [ "$GROUP2_SUCCESS" = true ] && [ "$GROUP3_SUCCESS" = true ]; then
            echo "===================================================================="
            echo ">>> [Skip] Group 2 and 3 executed successfully. Skipping Group $g."
            echo "===================================================================="
            continue
        fi
    fi
# >>>>>>>>>>>>>>>>>>>>>>>>>>>>>> END OF CONDITIONAL SKIP LOGIC <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<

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
            -jar "$JAR_PATH"
            
        EXIT_CODE=$?
        
        if [ $EXIT_CODE -eq 0 ]; then
            echo "     [✓] Group $g completed successfully!"
            JOB_SUCCESS=true
            
# >>>>>>>>>>>>>>>>>>>>>>>>>>>>>> NEW STATUS RECORDING LOGIC <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
            # Mark the specific group as successful for downstream skipping logic
            if [ "$g" -eq 2 ]; then GROUP2_SUCCESS=true; fi
            if [ "$g" -eq 3 ]; then GROUP3_SUCCESS=true; fi
# >>>>>>>>>>>>>>>>>>>>>>>>>>>>>> END OF STATUS RECORDING LOGIC <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
            
            break
        else
            echo "     [Warning] Group $g crashed with exit code $EXIT_CODE."
            CURRENT_RETRY=$((CURRENT_RETRY + 1))
            
            # Write a detailed crash report into result.csv's bottom without dropping metadata
            TIMESTAMP=$(date +"%Y-%m-%d %H:%M:%S")
            echo "CRASHED, Group_$g, Files:[$CURRENT_GROUP_FILES], Workers:[$CURRENT_GROUP_WORKERS], Jobs:[$CURRENT_GROUP_JOBS], Retry:$CURRENT_RETRY, ExitCode:$EXIT_CODE, $TIMESTAMP" >> "$PWD/result_plot/result.csv"
            
            if [ $CURRENT_RETRY -lt $MAX_RETRIES ]; then
                echo "     Cleaning temporary directories and sleeping for 90 seconds to release memory..."
                rm -rf "$PWD/spark_tmp"/*
                sleep 90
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
echo "All Experiment Groups executed and completed successfully."
echo "===================================================================="


# >>>>>>>>>>>>>>>>>>>>>>>>>>>>>> NEW RUN2.SH TRIGGER ADDED HERE <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
echo -e "\n===================================================================="
echo ">>> Phase 1 (Rya Jobs) Complete."
echo ">>> Transitioning to Phase 2: Weave Jobs..."
echo "===================================================================="

# Change directory to where Weave is located
#cd /home/cc/Rya/Benchmark/Baseline_Weave_Jobs || { echo "[Fatal Error] Directory /home/cc/Rya/Benchmark/Baseline_Weave_Jobs not found!"; exit 1; }
cd /mnt/hgfs/VM_Shared_Data/New-Rya/Experiment/Baseline_Weave_Jobs || { echo "[Fatal Error] Directory /home/cc/Rya/Benchmark/Baseline_Weave_Jobs not found!"; exit 1; }

# Execute the second script
chmod u+x TEST_baseline_Weave_Jobs_Loops.sh
./TEST_baseline_Weave_Jobs_Loops.sh
