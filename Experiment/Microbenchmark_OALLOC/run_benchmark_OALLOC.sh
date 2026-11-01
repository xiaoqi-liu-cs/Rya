#!/bin/bash

# ==============================================================================
# RYA Automated Benchmark Pipeline: OALLOC & EnigMap
# ==============================================================================

# Execution Mode Selection: "native" (no gramine), "direct" (gramine-direct), or "sgx" (gramine-sgx)
EXEC_MODE="sgx"

# --- [CONFIGURATION SECTION] ---
# Gramine only supports exact address, no "../../"
# Run benchmark for ALL the files in the INPUT_DIR
export INPUT_DIR="/home/cc/Rya/Python_Generate_Data/data_benchmark"
export KEY_COLUMN_NAME="column0"

# Can choose "bitonic,bucket,bucket_strict". Leave empty "" to skip that suite entirely.
export ALGOS_ENIGMAP="bitonic"
export ALGOS_OALLOC="bitonic"
# BITONIC_VERSION (only with "bitonic"; BOTH arms sort with OSORT_Record, so it applies to both):
#   "recursive"  (default) bitonic sort on arbitrary sizes, no padding to a power of two.
#   "padded"     pad every sort to the next power of two.
export BITONIC_VERSION="recursive"

# Choose "orcompact" or "tight"   # orcompact was tested to be faster
export OCOMPACT_ALGO="orcompact"

# Choose "orshuffle" or "bitonic" # orshuffle was tested to be faster
export SHUFFLE_ALGO="orshuffle"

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

export NUM_REDUCERS="4"
export NUM_WEAVERS="4"
export ALPHA="1.5"
# ------------------- [Configure Rya] --------------------
# OALLOC_SECURITY (the OALLOC arm; the EnigMap arm keeps its coin-flip padding):
#   "lambda"  (default) the paper's padding (Thm. 5.4, Alg. 5): the weaver sends
#             C(lambda) = ceil(n_r/w + sqrt(4*lambda*n_r/w) + 2*lambda) pairs to every reducer, real or dummy.
#   "off"     the previous padding: n_r - C_j coin flips per reducer j, each adding a dummy with
#             probability 1/w (as the EnigMap arm).
export OALLOC_SECURITY="lambda"
# LAMBDA: statistical security parameter of OALLOC_SECURITY="lambda" (Thm. 5.4).
export LAMBDA="20"
# --------------------------------------------------------
# Configuration for EnigMap, PageSize = 8192 or 16384 B is the best option.
export PAGE_SIZES="8192"

# ===================================================================
export CHECK_CORRECTNESS="true"  # Set to "true" to verify baseline and OHIST against plaintext count result
# REPETITIONS - TOTAL number of runs per experiment.
# The FIRST repetition is a WARM-UP, run #1 is reliably slower.
# So the median is taken over (REPETITIONS - 1) measured runs:
#     REPETITIONS=4  ->  1 warm-up + 3 measured, median of 3   <- recommended
#     REPETITIONS=2  ->  1 warm-up + 1 measured, median = that single run
#     REPETITIONS=1  ->  no warm-up; the single run IS the measured run
export REPETITIONS="4"
# ===================================================================

# JVM Memory Override
# Can't be equal or larger than the actual memory size of your VM
# Our experiment was conducted on a powerful Server, if Xmx is small, then it's easy to get Java OOM
export XMX_MEM="96G" # Max
export XMS_MEM="16G" # Initial
# -------------------------------

# ===================================================================
# ===================================================================
# --- [EXTRACT ENIGMAP AND OALLOC INPUT FILES] ---
# All of them will only process the InputFile with 2^20Keys (Can be modified below)
# Since the influence of the execution time from different numUniqueKeys is negligeble.
export ENIGMAP_FILES=""
export OALLOC_FILES=""

for filepath in "$INPUT_DIR"/*.csv; do
    # Check if files exist to avoid taking '*' as a string
    if [ -f "$filepath" ]; then
        filename=$(basename "$filepath")
        
        # Both EnigMap and OALLOC only runs only on 2^20 keys files
        if [[ "$filename" == *"2^20Keys"* ]]; then
            if [ -z "$OALLOC_FILES" ]; then
                export OALLOC_FILES="$filename"
            else
                export OALLOC_FILES="$OALLOC_FILES,$filename"
            fi
            if [ -z "$ENIGMAP_FILES" ]; then
                export ENIGMAP_FILES="$filename"
            else
                export ENIGMAP_FILES="$ENIGMAP_FILES,$filename"
            fi
        fi
    fi
done
# ----------------------------------------------------
# ===================================================================

echo -e "\n===================================================================="
echo "1. Building the Fat Jar (via sbt-assembly)..."
echo "===================================================================="
# We overwrite the mainClass for this specific assembly temporarily through SBT args
sbt -batch clean 'set assembly / mainClass := Some("Rya.BenchmarkOALLOC")' assembly

JAR_PATH="target/scala-2.12/Rya_Benchmark_OALLOC_Assembly.jar" # Note: Jar name relies on build.sbt settings
if [ ! -f "$JAR_PATH" ]; then
    echo "[Error] Fat Jar build failed!"
    exit 1
fi

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^} (via Makefile)..."
echo "===================================================================="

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

echo -e "\n===================================================================="
echo "3. Starting RYA OALLOC Benchmark"
echo "Target Directory: $INPUT_DIR"
echo "JVM Memory: Xmx (Max): $XMX_MEM, Xms (Initial): $XMS_MEM"
echo "Command Runner: ${RUN_CMD:-"Native Java (no gramine)"}"
echo "BITONIC_VERSION: $BITONIC_VERSION (both arms), OALLOC_SECURITY: $OALLOC_SECURITY (LAMBDA: $LAMBDA)"
echo -e "====================================================================\n"

# Run the jar. Notice we tell JVM to run our BenchmarkOALLOC class.
$RUN_CMD java -Xmx$XMX_MEM -Xms$XMS_MEM \
    -DINPUT_DIR="$INPUT_DIR" \
    -DENIGMAP_FILES="$ENIGMAP_FILES" \
    -DOALLOC_FILES="$OALLOC_FILES" \
    -DALGOS_ENIGMAP="$ALGOS_ENIGMAP" \
    -DALGOS_OALLOC="$ALGOS_OALLOC" \
    -DSHUFFLE_ALGO="$SHUFFLE_ALGO" \
    -DOCOMPACT_ALGO="$OCOMPACT_ALGO" \
    -DBITONIC_BLOCK_KB="$BITONIC_BLOCK_KB" \
    -DNUM_REDUCERS="$NUM_REDUCERS" \
    -DNUM_WEAVERS="$NUM_WEAVERS" \
    -DALPHA="$ALPHA" \
    -DBITONIC_VERSION="$BITONIC_VERSION" \
    -DOALLOC_SECURITY="$OALLOC_SECURITY" \
    -DLAMBDA="$LAMBDA" \
    -DPAGE_SIZES="$PAGE_SIZES" \
    -DKEY_COLUMN_NAME="$KEY_COLUMN_NAME" \
    -DREPETITIONS="$REPETITIONS" \
    -DCHECK_CORRECTNESS="$CHECK_CORRECTNESS" \
    -jar "$JAR_PATH"
