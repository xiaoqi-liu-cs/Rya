#!/bin/bash
set -e
trap 'exit 130' INT
trap 'exit 143' TERM

# ==============================================================================
# RYA Protocol Config & Run
# ==============================================================================
# Stage 1 is the default; the small stage 2/3 wrappers pass their number here.
if [ "$#" -gt 1 ]; then
    echo "Usage: $0 [1|2|3]" >&2
    exit 2
fi
stage="${1:-1}"

# =============== [CONFIGURATION SECTION] ================
# -------------- [Configure Execution Mode] --------------
# Execution Mode Selection: "native" (no gramine), "direct" (gramine-direct), or "sgx" (gramine-sgx)
EXEC_MODE="${EXEC_MODE:-sgx}"

# --------------------- [re-build?] ----------------------
# Rebuild the Rya jar once on stage 1; stage 2/3 and retries reuse it.
RE_BUILD="false"
if [ "$stage" = "1" ]; then RE_BUILD="true"; fi
# --------------------------------------------------------

# ------------------ [Configure Input] -------------------
# Gramine SGX only supports exact address, no "../../"
export INPUT_DIRECTORY="/home/cc/Rya/Python_Generate_Data/data_benchmark/"
# Can contain one file or multiple comma-separated files
TIMING_ROWS_POWER="26"
TIMING_KEYS_POWER="20"
# Only the current group's files are checked; later groups may still be generating.
case "$stage" in
    1) timing_distributions=(random 'identical30%' 'identical49%'); next_script="run_baseline_Weave_Jobs_Timing2.sh" ;;
    2) timing_distributions=('identical10%' 'identical20%' 'identical40%'); next_script="run_baseline_Weave_Jobs_Timing3.sh" ;;
    3) timing_distributions=('identical5%' 'identical15%' 'identical25%' 'identical35%' 'identical45%'); next_script="" ;;
    *) echo "[Error] Unknown Rya stage: $stage" >&2; exit 2 ;;
esac
timing_files=()
timing_keys=()
for distribution in "${timing_distributions[@]}"; do
    timing_files+=("${distribution}_2^${TIMING_ROWS_POWER}Rows_2^${TIMING_KEYS_POWER}Keys_2Cols.csv")
    timing_keys+=("column0")
done
export INPUT_FILES="$(IFS=,; echo "${timing_files[*]}")"
export KEY_COLUMN_NAMES="$(IFS=,; echo "${timing_keys[*]}")"
export NUM_UNIQUE_KEYS="$((2 ** TIMING_KEYS_POWER))"
# --------------------------------------------------------

# ------------- [Configure Spark MapReduce] --------------
# NUM_REDUCERS = NUM_WEAVERS = SPARK_CORES = NUM_WORKERS
export NUM_WORKERS="4"            # Can choose multiple NUM_WORKER to run step by step.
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
export BATCH_SIZE="numUniqueKeys" # Batch Size for OHIST
export ALPHA="2"                  # 49% hot key fits after OALLOC's fixed per-pair reserve.
# --------------------------------------------------------

# ------------ [Configure Reducer-side Job] --------------
# The specific Reducer-side Job to run.
# Options: "histogram", "globalsort", "perkeymedian", "globalmedian", "invertedindex", "pagerank".
#          "perkeymedian" = one median per distinct key. "globalmedian" = the single pair at the midpoint of the globally sorted data. 
# Set REDUCER_JOB="" to skip the Reducer-Side Job, only do Rya MapReduce Shuffle
export REDUCER_JOBS="perkeymedian" # Can choose multiple REDUCER_JOB to run step by step.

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
export SLEEPING_TIME="20000"       # Milliseconds between runs.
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
# MEMORY_MONITOR - "true" prints [5] MEMORY BREAKDOWN at the end of every repetition: a sampler thread in
# every executor (every 250 ms, -DMEM_PROBE_MS) records where the memory went - Java heap, Spark's pools,
# Netty, the JVM's reservations and, in sgx, Gramine. Off by default: the thread costs a little CPU.
export MEMORY_MONITOR="false"
# --------------------------------------------------------



# ===================================================================
# Pre-check all Input Files and Key Column Names before Experiment
# ===================================================================
if [ ! -f ./Makefile ]; then
    echo "[Error] Run this script from Rya_Jobs_Timing/." >&2
    exit 2
fi
# Save this stage's terminal output, including validation, build, retries, and
# JVM metrics. Keep the basename short even when INPUT_FILES contains many files.
# Preserve the caller's stdout/stderr so the next stage gets an independent log.
mkdir -p logs
timing_log=$(mktemp "logs/Rya_g${stage}_$(date +%Y%m%d-%H%M%S)_XXXXXX.log.txt")
exec 3>&1 4>&2
exec > >(tee "$timing_log" >&3) 2>&1
timing_tee_pid=$!
echo "[Log] Saving Rya Group $stage output to $PWD/$timing_log"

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
    expected_bytes=$(( 16 * ((2 ** TIMING_ROWS_POWER) + 1) ))
    actual_bytes=$(stat -Lc %s "$full_path")
    if [ "$actual_bytes" -ne "$expected_bytes" ]; then
        echo "[Error] Wrong size for $full_path: $actual_bytes bytes, expected $expected_bytes." >&2
        echo "        Regenerate it with Python_Generate_Data/generate_selected_timing_inputs.sh." >&2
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

# A crashed group is retried until it has run MAX_RETRIES times in total.
MAX_RETRIES=3

# Make sure these working directory exist for SGX mount.
mkdir -p "$PWD/Reducer_Results"
mkdir -p "$PWD/result_plot"
# spark.local.dir is where Spark writes every shuffle block. It has to live on a LOCAL Linux
# filesystem. Under WSL2 a $PWD beneath /mnt/ is a 9p passthrough to the Windows filesystem, and
# Spark's shuffle is a many-small-writes workload, which is the worst case for 9p.
# Gramine mounts only this project's spark_tmp, so sgx/direct must use that path.
# Native runs may override SPARK_TMP_DIR; a native $PWD under /mnt/ is redirected.
if [ "$EXEC_MODE" = "sgx" ] || [ "$EXEC_MODE" = "direct" ]; then
  SPARK_TMP_DIR="$PWD/spark_tmp"
elif [ -z "${SPARK_TMP_DIR:-}" ]; then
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
    # make refreshes a stale signature; unchanged JARs reuse the existing one across stages.
    make SGX=1
    RUN_CMD="gramine-sgx"
elif [ "$EXEC_MODE" == "direct" ]; then
    echo "Building Gramine Direct Manifest..."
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
echo "Spark Local Directory: $SPARK_TMP_DIR"
echo ""
echo "# ------------------- [Rya Configure] ---------------------"
echo "Number of Workers (Weavers, Reducers, Spark Cores): $NUM_WORKERS"
echo "Reducer Jobs: ${REDUCER_JOBS:-"Skip Reducer Jobs (Only Rya MapReduce Shuffle)"}"
echo "alpha: $ALPHA"
echo -e "====================================================================\n"

# Keep each group's CSV output atomic across attempts: a failed JVM may have
# appended some inputs before it crashed, so remove only that attempt's rows.
result_files=("$PWD/result_plot/result.csv" "$PWD/result_plot/result_per_worker.csv" "$PWD/result_plot/result_per_worker_runtime.csv")
if [ "$stage" = "1" ]; then
    # Keep a new six-stage campaign separate from earlier partial runs.
    archive_dir=""
    for result_file in "${result_files[@]}"; do
        if [ -f "$result_file" ]; then
            if [ -z "$archive_dir" ]; then
                archive_dir=$(mktemp -d "$PWD/result_plot/archive_$(date +%Y%m%d-%H%M%S)_XXXXXX")
            fi
            mv -- "$result_file" "$archive_dir/"
        fi
    done
    if [ -n "$archive_dir" ]; then
        echo "[Results] Previous Rya CSVs archived in $archive_dir"
    fi
fi
result_sizes=()
for result_file in "${result_files[@]}"; do
    if [ -f "$result_file" ]; then
        result_sizes+=("$(stat -c %s "$result_file")")
    else
        result_sizes+=(-1)
    fi
done
rollback_partial_results() {
    for i in "${!result_files[@]}"; do
        if [ "${result_sizes[$i]}" -eq -1 ]; then
            rm -f -- "${result_files[$i]}"
        else
            truncate -s "${result_sizes[$i]}" -- "${result_files[$i]}"
        fi
    done
}

CURRENT_RETRY=0
JOB_SUCCESS=false
# Retry Guard Loop: retry the complete group, as in Weave_Jobs_Clusters_Loops.
while [ "$CURRENT_RETRY" -lt "$MAX_RETRIES" ]; do
    if [ "$CURRENT_RETRY" -gt 0 ]; then
        echo "     [Retry] Attempt $((CURRENT_RETRY + 1)) of $MAX_RETRIES for Rya Group $stage..."
    fi

# Run the RyaJobs.jar by "-jar $JAR_PATH".
# --XX for JVM Native Memory and GC constraints to prevent SGX EPC malloc failures.
# --add-opens to mute Kryo/Spark reflective access warnings.
# -Dlog4j to mute Spark "rm -f" warnings.
# spark.local.dir indicates the working dir of spark in TEE.
if $RUN_CMD java -Xmx$XMX_MEM -Xms$XMS_MEM \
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
    -DTIMING_EXEC_MODE="$EXEC_MODE" \
    -DINPUT_DIRECTORY="$INPUT_DIRECTORY" \
    -DINPUT_FILES="$INPUT_FILES" \
    -DKEY_COLUMN_NAMES="$KEY_COLUMN_NAMES" \
    -DOSORT_ALGO="$OSORT_ALGO" \
    -DBITONIC_BLOCK_KB="$BITONIC_BLOCK_KB" \
    -DOCOMPACT_ALGO="$OCOMPACT_ALGO" \
    -DOHIST_METHOD="$OHIST_METHOD" \
    -DOSHUFFLE_ALGO="$OSHUFFLE_ALGO" \
    -DNUM_WORKERS="$NUM_WORKERS" \
    -DNUM_UNIQUE_KEYS="$NUM_UNIQUE_KEYS" \
    -DBATCH_SIZE="$BATCH_SIZE" \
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
    -jar "$JAR_PATH"; then
        echo "     [✓] Rya Group $stage completed successfully!"
        JOB_SUCCESS=true
        break
    else
        EXIT_CODE=$?
        CURRENT_RETRY=$((CURRENT_RETRY + 1))
        echo "     [Warning] Rya Group $stage crashed with exit code $EXIT_CODE."
        rollback_partial_results
        printf '%s CRASHED Rya Group_%s Attempt:%s/%s ExitCode:%s\n' \
            "$(date '+%Y-%m-%d %H:%M:%S')" "$stage" "$CURRENT_RETRY" "$MAX_RETRIES" "$EXIT_CODE" \
            >> "$PWD/result_plot/timing_retry.log"
        if [ "$CURRENT_RETRY" -lt "$MAX_RETRIES" ]; then
            # Clean this project's Spark shuffle files, then release OS cache pressure.
            if [ "$SPARK_TMP_DIR" = "$PWD/spark_tmp" ]; then
                find "$SPARK_TMP_DIR" -mindepth 1 -maxdepth 1 \( -name 'spark-*' -o -name 'blockmgr-*' \) -exec rm -rf -- {} +
            fi
            echo "     Sleeping for 60s before retry..."
            sleep 60
        fi
    fi
done

if [ "$JOB_SUCCESS" = false ]; then
    echo "[Error] Rya Group $stage failed after $MAX_RETRIES attempts; stopping the chain." >&2
    printf '%s FATAL Rya Group_%s failed after %s attempts\n' \
        "$(date '+%Y-%m-%d %H:%M:%S')" "$stage" "$MAX_RETRIES" \
        >> "$PWD/result_plot/timing_retry.log"
    exit 1
fi

if [ -n "$next_script" ]; then
    # Graceful cooldown between large groups to avoid OOM or GC stall overlap.
    sleep 10
    # Each project's SGX manifest mounts its own spark_tmp directory. Do not
    # carry this project's path into the next arm through the environment.
    unset SPARK_TMP_DIR
    cd ../Baseline_Weave_Jobs_Timing
else
    echo "All six Timing groups completed successfully."
fi
# Close and flush this stage's tee before the next script redirects output.
exec 1>&3 2>&4
wait "$timing_tee_pid"
exec 3>&- 4>&-
if [ -n "$next_script" ]; then
    exec bash "./$next_script"
fi
