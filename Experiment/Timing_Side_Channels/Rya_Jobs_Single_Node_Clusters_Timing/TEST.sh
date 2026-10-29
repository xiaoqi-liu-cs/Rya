#!/usr/bin/env bash
# ==============================================================================
# Rya Timing Config & Run -- native, single-node Spark cluster
# One input CSV, four independent one-core Worker/executor JVMs.
# Usage: ./TEST.sh [path/to/Timing.csv] [repetitions]
# ==============================================================================

set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"

# =============== [CONFIGURATION SECTION] ================
# -------------- [Configure Execution Mode] --------------
# This desktop TEST runs native only. Use run_Clusters_Timing.sh for SGX runs.
EXEC_MODE="native"

# ------------------ [Configure Input] -------------------
# Edit these two lines, or pass a CSV path as the first command-line argument.
# Exactly ONE fixed-width Timing CSV is accepted; no comma-separated list.
INPUT_DIRECTORY="${TIMING_INPUT_DIRECTORY:-$repo/Python_Generate_Data/data_benchmark}"
INPUT_FILES="${TIMING_TEST_FILE:-random_2^18Rows_2^12Keys_2Cols.csv}"
KEY_COLUMN_NAMES="column0"  # fixed for the Timing CSVs

# ------------- [Configure Spark MapReduce] --------------
# The shared launcher uses exactly four one-core Workers/executors.
NUM_WORKERS=4

# ---------------- [Configure Protocol] ------------------
# Fixed by Clusters_Setup/run_timing_arm.sh for comparable Timing results:
# OSORT=bitonic, OCOMPACT=orcompact, OSHUFFLE=orshuffle, OHIST=OHIST, BATCH_SIZE=numUniqueKeys, ALPHA=2
# Reducer job is perkeymedian; Spark compression, cache, correctness
# checking, and saving reducer output are disabled.
# The common launcher builds the assembly JAR only when missing or outdated.

# -------------------- [Configure Rya] --------------------
# Rya only (the Weave arm ignores them). Clusters_Setup/run_timing_arm.sh passes them to the driver and to every
# executor, and the driver checks that every executor sees the same values.
# BITONIC_VERSION: "recursive" (default) bitonic sort on arbitrary sizes, no padding to a power of two;
#                  "padded" pads every sort to the next power of two.
# OALLOC_SECURITY (Step 3, OALLOC):
#   "lambda"  (default) the paper's padding (Thm. 5.4): Next-Fit fills up to n_r, every weaver sends
#             C(lambda) = ceil(n_r/w + sqrt(4*lambda*n_r/w) + 2*lambda) pairs to every reducer.
#   "off"     the per-pair quotas split n_r exactly; Next-Fit keeps a 6-sigma reserve inside n_r.
# LAMBDA: statistical security parameter of OALLOC_SECURITY="lambda" (failure probability 2^-LAMBDA).
export BITONIC_VERSION="${BITONIC_VERSION:-recursive}"
export OALLOC_SECURITY="${OALLOC_SECURITY:-lambda}"
export LAMBDA="${LAMBDA:-20}"

# ---------------- [Configure Repetitions] ----------------
# 1 = one measured run; values >1 exclude the first run as warm-up.
REPETITIONS="${TIMING_TEST_REPETITIONS:-1}"

# ------------------ [Configure Memory] ------------------
# Small desktop defaults. Override in the environment when needed.
export TIMING_EXECUTOR_HEAP="${TIMING_EXECUTOR_HEAP:-2g}"
export TIMING_DRIVER_HEAP="${TIMING_DRIVER_HEAP:-2g}"
# Set SPARK_HOME or SBT_BIN if Spark/sbt is outside the default paths.
# ========================================================

# Optional CLI overrides keep the editable configuration above useful.
if (( $# > 2 )); then
  echo "Usage: $0 [path/to/Timing.csv] [repetitions]" >&2
  exit 2
fi
if (( $# >= 1 )); then
  if [[ "$1" == */* ]]; then
    INPUT_DIRECTORY="${1%/*}"
    INPUT_FILES="${1##*/}"
  else
    INPUT_FILES="$1"
  fi
fi
if (( $# == 2 )); then REPETITIONS="$2"; fi

# ===================================================================
# Start Running Experiment
# ===================================================================
echo
echo "===================================================================="
echo "0. Validating One Input File and Key Column..."
[[ "$EXEC_MODE" == native ]] || { echo "TEST.sh supports native mode only" >&2; exit 2; }
[[ "$NUM_WORKERS" == 4 && "$KEY_COLUMN_NAMES" == column0 ]] || {
  echo "Timing TEST requires four Workers and key column0" >&2
  exit 2
}
[[ "$INPUT_FILES" != *,* ]] || { echo "TEST.sh accepts exactly one CSV" >&2; exit 2; }
[[ "$REPETITIONS" =~ ^[1-9][0-9]*$ ]] || { echo "REPETITIONS must be positive" >&2; exit 2; }
[[ -d "$INPUT_DIRECTORY" ]] || { echo "Missing input directory: $INPUT_DIRECTORY" >&2; exit 1; }
INPUT_DIRECTORY="$(realpath "$INPUT_DIRECTORY")"
input_path="$INPUT_DIRECTORY/$INPUT_FILES"
[[ -f "$input_path" ]] || { echo "Missing input file: $input_path" >&2; exit 1; }
if [[ "$INPUT_FILES" =~ ^(random|identical([0-9]|[1-4][0-9])%)_2\^([0-9]+)Rows_2\^([0-9]+)Keys_2Cols\.csv$ ]]; then
  distribution="${BASH_REMATCH[1]}"
  rows_power="$((10#${BASH_REMATCH[3]}))"
  keys_power="$((10#${BASH_REMATCH[4]}))"
else
  echo "Expected random or identical0%-49% fixed-width Timing CSV: $INPUT_FILES" >&2
  exit 2
fi
(( rows_power >= keys_power && rows_power < 31 && keys_power < 31 )) || {
  echo "Require keys-power <= rows-power < 31" >&2
  exit 2
}
header="$(head -n 1 "$input_path" | tr -d '\r')"
[[ "$header" == 'column0,column1' ]] || {
  echo "Expected header column0,column1 in $input_path" >&2
  exit 1
}
expected_bytes="$((16 * ((1 << rows_power) + 1)))"
actual_bytes="$(stat -c %s "$input_path")"
[[ "$actual_bytes" == "$expected_bytes" ]] || {
  echo "Wrong file size: $actual_bytes bytes; expected $expected_bytes" >&2
  exit 1
}
export TIMING_INPUT_DIRECTORY="$INPUT_DIRECTORY"
echo "[OK] $INPUT_FILES (key: $KEY_COLUMN_NAMES; rows: 2^$rows_power; keys: 2^$keys_power)"
echo "===================================================================="

cluster="$here/../Clusters_Setup/single_node_cluster.sh"
cluster_started=false
cleanup() {
  if [[ "$cluster_started" == true ]]; then "$cluster" stop; fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo
echo "===================================================================="
echo "1. Starting One Spark Master and Four One-Core Workers..."
"$cluster" start
cluster_started=true
echo "===================================================================="

echo
echo "===================================================================="
echo "2. Preparing NATIVE Execution..."
echo "Master/driver and all four executors use native Java (no Gramine)."
echo "Executor heap: $TIMING_EXECUTOR_HEAP; driver heap: $TIMING_DRIVER_HEAP"
echo "===================================================================="

echo
echo "===================================================================="
echo "3. Starting Rya Timing Job..."
echo "Input: $input_path"
echo "Reducer job: perkeymedian; repetitions: $REPETITIONS"
echo "BITONIC_VERSION: $BITONIC_VERSION; OALLOC_SECURITY: $OALLOC_SECURITY; LAMBDA: $LAMBDA"
echo "The common runner builds the JAR only if missing or older than its sources."
"$here/run_Rya_Jobs_Clusters_Timing.sh" "$EXEC_MODE" "$distribution" "$rows_power" "$keys_power" "$REPETITIONS"
echo "[Done] Rya native single-file test completed."
