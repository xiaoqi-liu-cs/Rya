#!/usr/bin/env bash
set -euo pipefail
arm="${1:?Usage: $0 rya|weave}"
case "$arm" in rya|weave) ;; *) echo "arm must be rya or weave" >&2; exit 2;; esac
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
runtime="$here/runtime"
spark_home="${SPARK_HOME:-/opt/spark}"
java_home="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
input_dir="${TIMING_INPUT_DIRECTORY:-$repo/Python_Generate_Data/data_benchmark}"
[[ -d "$input_dir" ]] || { echo "Missing input directory: $input_dir (set TIMING_INPUT_DIRECTORY)" >&2; exit 1; }
input_dir="$(realpath "$input_dir")"
case "$input_dir/" in
  "$repo/"*) input_outside_repo=false ;;
  *) input_outside_repo=true ;;
esac
case "$arm" in
  rya) app_jar="$here/../Rya_Jobs_Single_Node_Clusters_Timing/target/scala-2.12/RyaJobs.jar" ;;
  weave) app_jar="$here/../Baseline_Weave_Jobs_Single_Node_Clusters_Timing/target/scala-2.12/WeaveJobs.jar" ;;
esac
[[ -f "$app_jar" ]] || { echo "Missing $app_jar; build the Timing jar first." >&2; exit 1; }
mkdir -p "$runtime/manifests" "$runtime/work" "$runtime/spark-local"
for worker_index in {1..4}; do
  worker_dir="$runtime/work/worker$worker_index"
  mkdir -p "$worker_dir"
  base="$runtime/manifests/executor_${arm}_worker$worker_index"
  gramine-manifest \
    -Dlog_level="${TIMING_GRAMINE_LOG_LEVEL:-error}" \
    -Djava_home="$java_home" -Dspark_home="$spark_home" \
    -Dconf_dir="$runtime/conf" -Drepo_root="$repo" \
    -Dinput_dir="$input_dir" -Dinput_outside_repo="$input_outside_repo" \
    -Dworker_dir="$worker_dir" -Dapp_jar="$app_jar" \
    -Darch_libdir=/lib/x86_64-linux-gnu \
    -Denclave_size="${TIMING_ENCLAVE_SIZE:-32G}" \
    -Dmax_threads="${TIMING_ENCLAVE_THREADS:-512}" \
    "$here/executor.manifest.template" "$base.manifest"
  gramine-sgx-sign --manifest "$base.manifest" --output "$base.manifest.sgx" > "$base.sign.log" 2>&1 \
    || { tail -40 "$base.sign.log" >&2; exit 1; }
  echo "[Manifest] Signed $base.manifest.sgx"
done
