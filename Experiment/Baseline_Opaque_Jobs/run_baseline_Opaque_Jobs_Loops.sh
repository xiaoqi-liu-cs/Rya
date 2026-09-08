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
export INPUT_FILES2="yellow_tripdata_20212022_Rya_Input_2^25.csv"
export KEY_COLUMN_NAMES2="pulocationid"
export REDUCER_JOBS2=",globalsort"
export NUM_WORKERS2="2,4,8"

# --- Group 3 Configuration ---
export INPUT_FILES3="pokec-relations_Rya_Input_2^24.csv"
export KEY_COLUMN_NAMES3="source_node"
export REDUCER_JOBS3="pagerank"
export NUM_WORKERS3="2,4"

# --- Group 4 Configuration ---
export INPUT_FILES4="pokec-relations_Rya_Input_2^24.csv"
export KEY_COLUMN_NAMES4="source_node"
export REDUCER_JOBS4="pagerank"
export NUM_WORKERS4="8"
# --------------------------------------------------------


# ------------- [Configure Spark MapReduce] --------------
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
echo "0. Validating Input Files and Key Columns across all 3 groups..."

for g in 1 2 3 4; do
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
echo "3. Starting OPAQUE Spark Jobs"
echo "# ------------------ [System Configure] -------------------"
echo "Input Directory: $INPUT_DIRECTORY"
echo "JVM Memory: Xmx (Max): $XMX_MEM, Xms (Initial): $XMS_MEM"
echo "Command Runner: ${RUN_CMD:-"Native Java (no gramine)"}"
echo "# ------------------- [Opaque Configure] ---------------------"
echo "Opaque protocol parameters: none (no alpha / beta / delta)"
echo -e "====================================================================\n"



# Outer Loop: Run multiple times, once for each complete Group configuration
for g in 1 2 3 4; do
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
            -Dspark.local.dir="$PWD/spark_tmp" \
            -DINPUT_DIRECTORY="$INPUT_DIRECTORY" \
            -DINPUT_FILES="$CURRENT_GROUP_FILES" \
            -DKEY_COLUMN_NAMES="$CURRENT_GROUP_KEYS" \
            -DNUM_WORKERS="$CURRENT_GROUP_WORKERS" \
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
            -DREDUCER_JOBS="$CURRENT_GROUP_JOBS" \
            -DDOC_ID_COLUMN_INDEX="$DOC_ID_COLUMN_INDEX" \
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
echo ">>> Phase 2 (Opaque Jobs) Complete."
echo ">>> Transitioning to Phase 3: NativeSpark Jobs..."
echo "===================================================================="

# Change directory to where NativeSpark is located
cd /home/cc/Rya/Experiment/Baseline_NativeSpark_Jobs || { echo "[Fatal Error] Directory /home/cc/Rya/Experiment/Baseline_NativeSpark_Jobs not found!"; exit 1; }

# Execute the third script
chmod u+x run_baseline_NativeSpark_Jobs_Loops.sh
./run_baseline_NativeSpark_Jobs_Loops.sh
