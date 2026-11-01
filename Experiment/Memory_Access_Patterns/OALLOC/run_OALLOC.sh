#!/bin/bash

# ==============================================================================
# RYA Standard Execution Pipeline: OALLOC (No Visualization)
# ==============================================================================

# --- [CONFIGURATION SECTION] ---
# Exact paths and variables for a single run
export INPUT_FILE="/mnt/hgfs/VM_Shared_Data/New-Rya/Python_Generate_Data/data_benchmark/identical_2^24Rows_2^20Keys_2Cols.csv"
export KEY_COLUMN_NAME="column0"

# ----------------------------------
# RYA OALLOC Algorithm Settings
# ----------------------------------
export OSORT_ALGO="bitonic"         # Choose from "bitonic", "bucket", "bucket_strict"
export SHUFFLE_ALGO="orshuffle"    # Used only when OSORT_ALGO=bucket_strict
export OCOMPACT_ALGO="orcompact"   # Choose from "orcompact", "tight"
# BITONIC_VERSION (only with "bitonic"; OALLOC and EnigMap both sort with OSORT_Record, so it applies to both):
#   "recursive"  (default) bitonic sort on arbitrary sizes, no padding to a power of two.
#   "padded"     pad every sort to the next power of two.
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

# Configuration for Baseline EnigMap Router
export PAGE_SIZES="8192"

# Allocation Logic Parameters
export ALPHA="2"
export NUM_REDUCERS="4"
export NUM_WEAVERS="4"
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

export CHECK_CORRECTNESS="true"
export SKIP_ENIGMAP="true"         # Set to true to skip the extremely slow Baseline (EnigMap) ORAM searches.

# JVM Memory Override
export XMX_MEM="16G" # Max memory for Java process
export XMS_MEM="4G"  # Initial memory allocation
# -------------------------------

echo -e "\n===================================================================="
echo "1. Building the Fat Jar (via sbt-assembly)..."
echo "===================================================================="
sbt clean assembly

JAR_PATH="target/scala-2.12/Rya_OALLOC_Assembly.jar" 
if [ ! -f "$JAR_PATH" ]; then
    echo "[Error] Fat Jar build failed!"
    exit 1
fi

echo -e "\n===================================================================="
echo "2. Starting RYA OALLOC Standard Run (Native Java Environment)"
echo "Input File: $INPUT_FILE"
echo "Algorithm : $OSORT_ALGO (Sort) | $OCOMPACT_ALGO (OCompact)"
echo "Reducers  : $NUM_REDUCERS | Weavers: $NUM_WEAVERS | Alpha: $ALPHA"
echo "BITONIC_VERSION: $BITONIC_VERSION | OALLOC_SECURITY: $OALLOC_SECURITY (LAMBDA: $LAMBDA)"
echo "JVM Memory: Xmx: $XMX_MEM, Xms: $XMS_MEM"
echo -e "====================================================================\n"

# Execute java command directly with all explicit parameters mapped
java -Xmx$XMX_MEM -Xms$XMS_MEM \
    -DINPUT_FILE="$INPUT_FILE" \
    -DKEY_COLUMN_NAME="$KEY_COLUMN_NAME" \
    -DOSORT_ALGO="$OSORT_ALGO" \
    -DSHUFFLE_ALGO="$SHUFFLE_ALGO" \
    -DOCOMPACT_ALGO="$OCOMPACT_ALGO" \
    -DBITONIC_BLOCK_KB="$BITONIC_BLOCK_KB" \
    -DBITONIC_VERSION="$BITONIC_VERSION" \
    -DOALLOC_SECURITY="$OALLOC_SECURITY" \
    -DLAMBDA="$LAMBDA" \
    -DPAGE_SIZES="$PAGE_SIZES" \
    -DALPHA="$ALPHA" \
    -DNUM_REDUCERS="$NUM_REDUCERS" \
    -DNUM_WEAVERS="$NUM_WEAVERS" \
    -DCHECK_CORRECTNESS="$CHECK_CORRECTNESS" \
    -DSKIP_ENIGMAP="$SKIP_ENIGMAP" \
    -jar "$JAR_PATH"
