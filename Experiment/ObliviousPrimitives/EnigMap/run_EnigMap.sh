#!/bin/bash

# ==============================================================================
# RYA Automated Benchmark Pipeline: EnigMap (Oblivious Map)
# ==============================================================================

# Execution Mode Selection: "native" (no gramine), "direct" (gramine-direct), or "sgx" (gramine-sgx)
EXEC_MODE="native"

# --- [CONFIGURATION SECTION] ---
export MIN_POWER="18"
export MAX_POWER="24"
export QUERY_COUNT="100"
# Inject the requested testing array of Page Sizes
export PAGE_SIZES="1024,2048,4096,8192,16384"

export ITERATIONS="1"
export TRIM_EXTREMES="false"

export SORT_ALGOS="bitonic"

export XMX_MEM="8G" # Max
export XMS_MEM="6G" # Initial

mkdir -p result_plot
> result_plot/benchmark_EnigMap_log.txt

echo -e "\n===================================================================="
echo "1. Building the Fat Jar for EnigMap (via sbt-assembly)..."
echo "===================================================================="
sbt -batch clean \
    'set assembly / mainClass := Some("Rya.Main")' \
    'set assembly / assemblyJarName := "Rya_Benchmark_EnigMap_Assembly.jar"' \
    assembly

JAR_PATH="target/scala-2.12/Rya_Benchmark_EnigMap_Assembly.jar"
if [ ! -f "$JAR_PATH" ]; then
    echo "[Error] EnigMap Fat Jar build failed!"
    exit 1
fi

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^} (via Makefile_enigmap)..."
echo "===================================================================="

if [ "$EXEC_MODE" == "sgx" ]; then
    echo "Building Gramine SGX Signature for EnigMap..."
    make clean
    make SGX=1
    RUN_CMD="gramine-sgx"
elif [ "$EXEC_MODE" == "direct" ]; then
    echo "Building Gramine Direct Manifest for EnigMap..."
    make clean
    make SGX=0
    RUN_CMD="gramine-direct"
else
    echo "Native Java Execution (No Gramine needed)..."
    RUN_CMD=""
fi

echo -e "\n===================================================================="
echo "3. Starting RYA EnigMap Benchmark (Single JVM Run)"
echo "Algorithms to test: $SORT_ALGOS"
echo "JVM Memory: Xmx (Max): $XMX_MEM, Xms (Initial): $XMS_MEM"
echo "Command Runner: ${RUN_CMD:-"Native Java (no gramine)"}"
echo -e "====================================================================\n"

$RUN_CMD java -Xmx$XMX_MEM -Xms$XMS_MEM \
    -DSORT_ALGOS="$SORT_ALGOS" \
    -DMIN_POWER="$MIN_POWER" \
    -DMAX_POWER="$MAX_POWER" \
    -DITERATIONS="$ITERATIONS" \
    -DQUERY_COUNT="$QUERY_COUNT" \
    -DTRIM_EXTREMES="$TRIM_EXTREMES" \
    -jar "$JAR_PATH"

echo -e "\n===================================================================="
echo "All EnigMap Experiments Completed Successfully!"
echo "Check /result_plot for logs and CSVs."
echo "===================================================================="
