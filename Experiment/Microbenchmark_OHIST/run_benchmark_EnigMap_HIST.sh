#!/usr/bin/env bash
set -euo pipefail

# Standalone EnigMap histogram benchmark. Defaults target the three requested
# k=2^20 datasets; override INPUT_DIR or EXEC_MODE when running elsewhere.
EXEC_MODE="${EXEC_MODE:-sgx}" # sgx, direct, or native
INPUT_DIR="${INPUT_DIR:-/mnt/c/Users/lenovo/Desktop/VM_Shared_Data/New-Rya/Python_Generate_Data/data_benchmark}"
ENIGMAP_HIST_FILES="${ENIGMAP_HIST_FILES:-random_2^20Rows_2^20Keys_2Cols.csv,random_2^22Rows_2^20Keys_2Cols.csv,random_2^24Rows_2^20Keys_2Cols.csv}"
KEY_COLUMN_NAME="${KEY_COLUMN_NAME:-column0}"

# Prefer the public key-domain metadata in generated basenames (e.g. 2^14Keys).
# If the filename has no consistent key-domain exponent, 0 tells the benchmark
# to derive the observed distinct key universe from the CSV input.
infer_key_count_from_files() {
    local files_csv="$1"
    local expected_exp=""
    local all_known=1
    local filename exponent
    local -a file_names=()
    IFS=',' read -r -a file_names <<< "$files_csv"
    for filename in "${file_names[@]}"; do
        filename="$(basename "$(printf '%s' "$filename" | xargs)")"
        if [[ "$filename" =~ 2\^([0-9]+)Keys ]]; then
            exponent="${BASH_REMATCH[1]}"
            if (( exponent > 30 )); then
                all_known=0
                break
            fi
            if [[ -n "$expected_exp" && "$expected_exp" != "$exponent" ]]; then
                all_known=0
                break
            fi
            expected_exp="$exponent"
        else
            all_known=0
            break
        fi
    done
    if (( all_known )) && [[ -n "$expected_exp" ]]; then
        echo $((1 << expected_exp))
    else
        echo 0
    fi
}

INFERRED_KEY_COUNT="$(infer_key_count_from_files "$ENIGMAP_HIST_FILES")"
if [[ -n "${ENIGMAP_HIST_KEY_COUNT:-}" ]]; then
    KEY_COUNT_SOURCE="explicit setting"
else
    ENIGMAP_HIST_KEY_COUNT="$INFERRED_KEY_COUNT"
    if (( ENIGMAP_HIST_KEY_COUNT > 0 )); then
        KEY_COUNT_SOURCE="public key-domain size inferred from file name"
    else
        KEY_COUNT_SOURCE="observed distinct keys derived from CSV"
    fi
fi
if ! [[ "$ENIGMAP_HIST_KEY_COUNT" =~ ^[0-9]+$ ]]; then
    echo "[Error] ENIGMAP_HIST_KEY_COUNT must be a non-negative integer (0 means derive observed distinct keys)." >&2
    exit 1
fi
if [[ "${KEY_COUNT_SOURCE}" == "explicit setting" ]] && (( ENIGMAP_HIST_KEY_COUNT > 0 && INFERRED_KEY_COUNT > 0 && ENIGMAP_HIST_KEY_COUNT != INFERRED_KEY_COUNT )); then
    echo "[Warning] ENIGMAP_HIST_KEY_COUNT=$ENIGMAP_HIST_KEY_COUNT differs from the file-name key domain ($INFERRED_KEY_COUNT). This is allowed, but verify it is intentional." >&2
fi
ENIGMAP_HIST_KEY_BASE="${ENIGMAP_HIST_KEY_BASE:-0}"
ENIGMAP_HIST_PAGE_SIZE="${ENIGMAP_HIST_PAGE_SIZE:-8192}"
BENCHMARK_RECORD_LIMIT="${BENCHMARK_RECORD_LIMIT:-0}"
REPETITIONS="${REPETITIONS:-4}" # one warm-up and three measured runs
ENIGMAP_HIST_CHECK_CORRECTNESS="${ENIGMAP_HIST_CHECK_CORRECTNESS:-true}"
BITONIC_VERSION="${BITONIC_VERSION:-recursive}" # padded or recursive; applies to all EnigMap OBIN sorts
XMX_MEM="${XMX_MEM:-96G}"
XMS_MEM="${XMS_MEM:-16G}"

case "${BITONIC_VERSION,,}" in
    padded|recursive) BITONIC_VERSION="${BITONIC_VERSION,,}" ;;
    *) echo "[Error] BITONIC_VERSION must be padded or recursive (got: $BITONIC_VERSION)." >&2; exit 1 ;;
esac

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

IFS=',' read -r -a INPUT_FILES <<< "$ENIGMAP_HIST_FILES"
for filename in "${INPUT_FILES[@]}"; do
    filename="$(printf '%s' "$filename" | xargs)"
    if [[ ! -f "$INPUT_DIR/$filename" ]]; then
        echo "[Error] Input file not found: $INPUT_DIR/$filename" >&2
        exit 1
    fi
done

echo "===================================================================="
echo "Building the standalone EnigMap histogram jar..."
echo "===================================================================="
sbt -batch clean 'set assembly / mainClass := Some("Rya.BenchmarkEnigMapHistogram")' assembly

JAR_PATH="target/scala-2.12/Rya_Benchmark_OHIST_Assembly.jar"
if [[ ! -f "$JAR_PATH" ]]; then
    echo "[Error] Fat jar build failed: $JAR_PATH" >&2
    exit 1
fi

RUNNER=()
case "$EXEC_MODE" in
    sgx)
        command -v gramine-sgx >/dev/null || { echo "[Error] gramine-sgx is not installed or not on PATH." >&2; exit 1; }
        echo "Preparing the Gramine SGX manifest and signature..."
        make clean
        make SGX=1
        RUNNER=(gramine-sgx)
        ;;
    direct)
        command -v gramine-direct >/dev/null || { echo "[Error] gramine-direct is not installed or not on PATH." >&2; exit 1; }
        echo "Preparing the Gramine Direct manifest..."
        make clean
        make SGX=0
        RUNNER=(gramine-direct)
        ;;
    native)
        echo "Using native Java mode."
        ;;
    *)
        echo "[Error] EXEC_MODE must be sgx, direct, or native (got: $EXEC_MODE)." >&2
        exit 1
        ;;
esac

echo "===================================================================="
echo "Running only EnigMap-HIST"
echo "Input directory: $INPUT_DIR"
echo "Files: $ENIGMAP_HIST_FILES"
if (( ENIGMAP_HIST_KEY_COUNT == 0 )); then
    echo "Key universe: observed distinct keys derived from input CSV"
else
    echo "Key domain: [$ENIGMAP_HIST_KEY_BASE, $((ENIGMAP_HIST_KEY_BASE + ENIGMAP_HIST_KEY_COUNT - 1))] ($ENIGMAP_HIST_KEY_COUNT keys; $KEY_COUNT_SOURCE)"
fi
echo "Repetitions: $REPETITIONS"
echo "Correctness: $ENIGMAP_HIST_CHECK_CORRECTNESS"
echo "EnigMap bitonic version: $BITONIC_VERSION"
echo "JVM memory: Xmx=$XMX_MEM, Xms=$XMS_MEM"
echo "===================================================================="

"${RUNNER[@]}" java -Xmx"$XMX_MEM" -Xms"$XMS_MEM" \
    -DINPUT_DIR="$INPUT_DIR" \
    -DEXEC_MODE="$EXEC_MODE" \
    -DENIGMAP_HIST_FILES="$ENIGMAP_HIST_FILES" \
    -DKEY_COLUMN_NAME="$KEY_COLUMN_NAME" \
    -DENIGMAP_HIST_KEY_COUNT="$ENIGMAP_HIST_KEY_COUNT" \
    -DENIGMAP_HIST_KEY_BASE="$ENIGMAP_HIST_KEY_BASE" \
    -DREPETITIONS="$REPETITIONS" \
    -DBITONIC_VERSION="$BITONIC_VERSION" \
    -DENIGMAP_HIST_PAGE_SIZE="$ENIGMAP_HIST_PAGE_SIZE" \
    -DBENCHMARK_RECORD_LIMIT="$BENCHMARK_RECORD_LIMIT" \
    -DENIGMAP_HIST_CHECK_CORRECTNESS="$ENIGMAP_HIST_CHECK_CORRECTNESS" \
    -jar "$JAR_PATH"

echo "Results: result_plot/benchmark_EnigMap_HIST_${BITONIC_VERSION}.csv"
echo "Log: result_plot/benchmark_EnigMap_HIST_${BITONIC_VERSION}_log.txt"
