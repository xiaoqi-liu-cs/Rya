#!/bin/bash

# ==============================================================================
# RYA Standard Execution Pipeline: OHIST (No Visualization)
# ==============================================================================

#export INPUT_FILE="/mnt/hgfs/VM_Shared_Data/New-Rya/Python_Generate_Data/data_benchmark/random_2^24Rows_2^20Keys_2Cols.csv"
export INPUT_FILE="/mnt/c/Users/lenovo/Desktop/VM_Shared_Data/New-Rya/Python_Generate_Data/data_benchmark/random_2^26Rows_2^20Keys_2Cols.csv"
export KEY_COLUMN_NAME="column0"

export OSORT_ALGO="bitonic"        # Choose from "bitonic", "bucket", "bucket_strict"
export OCOMPACT_ALGO="orcompact"   # Choose from "orcompact", "tight"
# BITONIC_VERSION (only with "bitonic"; the sorts of OLABEL and OALIGN, as in Rya_Jobs):
#   "recursive"  (default) bitonic sort on arbitrary sizes, no padding to a power of two.
#   "padded"     pad every sort to the next power of two.
export BITONIC_VERSION="recursive"
export BATCH_SIZE="numUniqueKeys"  # Batch size config (e.g., numUniqueKeys, numUniqueKeys/10)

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

export JIT_WARMUP="true"          # Warm OHIST/BitonicSort before the timer starts ("false" to disable)

# JVM Memory Override 
export XMX_MEM="16G" # Max
export XMS_MEM="4G"  # Initial
# -------------------------------

echo -e "\n===================================================================="
echo "1. Building the Fat Jar (via sbt-assembly)..."
echo "===================================================================="
sbt clean assembly

JAR_PATH="target/scala-2.12/Rya_OHIST_Assembly.jar" 
if [ ! -f "$JAR_PATH" ]; then
    echo "[Error] Fat Jar build failed!"
    exit 1
fi

echo -e "\n===================================================================="
echo "2. Starting RYA OHIST Standard Run (Native Java Environment)"
echo "Input File: $INPUT_FILE"
echo "Algorithm : $OSORT_ALGO (Sort) | $OCOMPACT_ALGO (OCompact) | BITONIC_VERSION: $BITONIC_VERSION"
echo "JVM Memory: Xmx: $XMX_MEM, Xms: $XMS_MEM"
echo -e "====================================================================\n"

java -Xmx$XMX_MEM -Xms$XMS_MEM \
    -DINPUT_FILE="$INPUT_FILE" \
    -DKEY_COLUMN_NAME="$KEY_COLUMN_NAME" \
    -DOSORT_ALGO="$OSORT_ALGO" \
    -DOCOMPACT_ALGO="$OCOMPACT_ALGO" \
    -DBATCH_SIZE="$BATCH_SIZE" \
    -DBITONIC_BLOCK_KB="$BITONIC_BLOCK_KB" \
    -DBITONIC_VERSION="$BITONIC_VERSION" \
    -DJIT_WARMUP="$JIT_WARMUP" \
    -jar "$JAR_PATH"
