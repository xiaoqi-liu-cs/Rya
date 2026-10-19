#!/bin/bash

# ==============================================================================
# Sort+Align vs SODA, step by step, on a small input (README_SortAlign_vs_SODA.md, "Visualization"):
#   PART A  N nodes (NUM_WORKERS): SODA-Paper as in the Spark experiment (run_SortAlign_vs_SODA_Spark.sh)
#   PART B  one node: the ComputeOnly setting (run_SortAlign_vs_SODA_ComputeOnly.sh), Sort+Align and SODA-Paper
# Its own jar: project SODAVisualization of build.sbt (src/main/scala/SODAVisualization).
# The code shown IS the Spark harness's code: the files of src/main/scala/SODAVisualization are verbatim copies
# of src/main/scala/SortAlignVsSODASpark (package line changed), plus print lines that end in "// [VIS]" in
# SODAStage1.paperStage1, ODistribute.run, SODAStage2.paperStage2, SODALocalFilter and SortAlign.runSortAlign.
# Step 0 checks this. No Spark and no SGX: the N nodes run one after the other in one JVM.
# ==============================================================================

# =============== [CONFIGURATION SECTION] ================
# --------------------- [re-build?] ----------------------
export RE_BUILD="true"
# --------------------------------------------------------

# ------------------ [Configure Input] -------------------
# INPUT_KEYS - the keys, separated by commas (a few: every step prints every slot).
# Keys must be the integers [0, k), k = the number of distinct keys (as Rya's OHIST assumes).
# PART A: key i goes to node i mod N (the harness's InputLayout); PART B: one node holds all the keys.
# Default: 20 keys, k = 5, K0 occurs 7 times.
export INPUT_KEYS="0,3,0,1,2,0,4,1,0,2,3,0,1,0,2,4,0,3,1,2"
# --------------------------------------------------------

# ------------------- [Configure SODA] -------------------
# NUM_WORKERS - N, the number of nodes of PART A (PART B always has one node).
export NUM_WORKERS="2"
# OSORT_IMPL - every OSort ("padded": Rya's bitonic sort padded to a power of two; "recursive": the
# arbitrary-size bitonic sort of the SODA paper). The result is the same; only the cost differs.
export OSORT_IMPL="recursive"
export BITONIC_BLOCK_KB="256"
# The padding parameter k of Alg. 1 L2 is SODAStage1.K_PAD = 20 (the paper's value), as in the experiments,
# so a bucket has l = |P|/N + 20*sqrt(|P|/N) slots: most slots of a small input are padding.
# VIS_ALL_CHUNKS - Alg. 2 (OLocalFilter) prints every chunk that changes R and summarizes the others;
# "true" prints every chunk.
export VIS_ALL_CHUNKS="false"
# --------------------------------------------------------

OUT_TXT="result_plot/SODA_visualization_output.txt"
HIST_FILE="result_plot/SODA_visualization_hist.csv"



# ===================================================================
# Step 0: src/main/scala/SODAVisualization must be the Spark harness's code
# ===================================================================
echo -e "\n===================================================================="
echo "0. Checking that src/main/scala/SODAVisualization holds the Spark harness's code..."
H="src/main/scala/SortAlignVsSODASpark"   # the Spark harness (package SortAlignVsSODASpark)
V="src/main/scala/SODAVisualization"      # this jar's sources (package SODAVisualization)
COPY_ERR=0
# Files copied whole: identical to the harness's file except the package line and the [VIS] lines.
for f in SODAProtocol/SODACommon.scala SODAProtocol/SODAStage1.scala SODAProtocol/SODAStage2.scala \
         SODAProtocol/SODALocalFilter.scala SODAProtocol/SODAGlobalHistogram.scala \
         Primitives/ObliviousDistribute/ODistribute.scala \
         Primitives/ObliviousSort/OSort.scala Primitives/ObliviousSort/BitonicSort.scala \
         Primitives/ObliviousSort/ObliviousSort_For_KeyCounterPair/BitonicSort_KeyCounterPair.scala \
         Primitives/ObliviousSort/ObliviousSort_For_Pair/BitonicSortPair.scala \
         SortAlignProtocol/SortAlign.scala \
         Primitives/ObliviousCompact/OCompact.scala Primitives/ObliviousCompact/ORCOMPACT.scala \
         Primitives/ObliviousCompact/TightCompact.scala \
         Primitives/ObliviousCompact/ReverseOCompact/ReverseOCompact.scala \
         Primitives/ObliviousCompact/ReverseOCompact/ReverseORCOMPACT.scala \
         Primitives/ObliviousCompact/ReverseOCompact/ReverseTightCompact.scala; do
    if diff <(sed '1s/^package SortAlignVsSODASpark$/package SODAVisualization/' "$H/$f") \
            <(grep -v '// \[VIS\]$' "$V/$f") > /dev/null 2>&1; then
        echo "  [✓] $f   ($(grep -c '// \[VIS\]$' "$V/$f") [VIS] lines)"
    else
        echo "  [✗] $f differs from $H/$f:"
        diff <(sed '1s/^package SortAlignVsSODASpark$/package SODAVisualization/' "$H/$f") <(grep -v '// \[VIS\]$' "$V/$f") | head -20
        COPY_ERR=1
    fi
done
# Objects copied from harness files that also hold Spark code: the object's lines must be identical.
obj_block() { awk -v p="$2" 'index($0, p) == 1 { on = 1 } on { print } on && $0 == "}" { exit }' "$1"; }
for spec in "SODAProtocol/SODAProtocol.scala|SODAProtocol/SODAVersion.scala|object SODAVersion {" \
            "Methods.scala|Methods.scala|object Methods {"; do
    IFS='|' read -r src dst obj <<< "$spec"
    a=$(obj_block "$H/$src" "$obj"); b=$(obj_block "$V/$dst" "$obj")
    if [ -n "$a" ] && [ "$a" == "$b" ]; then
        echo "  [✓] $dst (${obj% \{} of $src)"
    else
        echo "  [✗] $dst: '${obj% \{}' differs from $H/$src"
        COPY_ERR=1
    fi
done
# A [VIS] line only calls the printer.
if grep '// \[VIS\]$' -r "$V" | grep -v -E '^\S+:\s+Vis\.[A-Za-z0-9]+\([^;]*\)\s+// \[VIS\]$' | grep -q .; then
    echo "  [✗] a [VIS] line does more than call the printer Vis:"
    grep '// \[VIS\]$' -r "$V" | grep -v -E '^\S+:\s+Vis\.[A-Za-z0-9]+\([^;]*\)\s+// \[VIS\]$'
    COPY_ERR=1
fi
if [ "$COPY_ERR" != "0" ]; then
    echo "[Error] src/main/scala/SODAVisualization is not the Spark harness's code. Copy the file again"
    echo "        from $H, change only its package line, and put the [VIS] lines back."
    exit 1
fi
echo "The visualized code is the Spark harness's code (plus [VIS] print lines)."
echo "===================================================================="
mkdir -p "$PWD/result_plot"

# ===================================================================
# Build this jar and run it
# ===================================================================
echo -e "\n===================================================================="
echo "1. Building the Fat Jar (via sbt-assembly)..."
JAR_PATH="build/SODAVisualization/target/scala-2.12/SODAVisualization.jar" # Note: Jar name relies on build.sbt settings
if [ "$RE_BUILD" == "true" ]; then
    echo "[RE_BUILD] Rebuilding Scala Fat Jar..."
    sbt -batch SODAVisualization/clean SODAVisualization/assembly < /dev/null
else
    echo "[RE_BUILD=false] Skip rebuilding existing jar."
fi
if [ ! -f "$JAR_PATH" ]; then
    echo "[Error] Fat Jar build missing: $JAR_PATH"
    exit 1
fi
echo "===================================================================="

echo -e "\n===================================================================="
echo "2. Sort+Align vs SODA visualization: PART A ($NUM_WORKERS nodes), PART B (one node). Output also in $OUT_TXT"
echo -e "====================================================================\n"
set -o pipefail
# UTF-8 for stdout (the printout uses a few non-ASCII symbols).
java -Xmx2G \
    -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 \
    -DINPUT_KEYS="$INPUT_KEYS" \
    -DNUM_WORKERS="$NUM_WORKERS" \
    -DOSORT_IMPL="$OSORT_IMPL" \
    -DBITONIC_BLOCK_KB="$BITONIC_BLOCK_KB" \
    -DVIS_ALL_CHUNKS="$VIS_ALL_CHUNKS" \
    -DHIST_FILE="$HIST_FILE" \
    -jar "$JAR_PATH" \
    | tee >(sed -r 's/\x1B\[[0-9;]*m//g' > "$OUT_TXT")
