#!/usr/bin/env bash
# Signs one executor manifest per one-core Worker (sgx / direct executors).
# Usage: build_executor_manifest.sh <app jar> <number of Workers> <input directory>
# Copied from Experiment/Timing_Side_Channels/Clusters_Setup/build_executor_manifest.sh. Changes: the
# application jar, the number of Workers and the input directory are arguments (there: Rya / Weave,
# four Workers, TIMING_INPUT_DIRECTORY); CLUSTER_* variables instead of TIMING_*.
set -euo pipefail
app_jar="${1:?Usage: $0 <app jar> <number of Workers> <input directory>}"
workers="${2:?Usage: $0 <app jar> <number of Workers> <input directory>}"
input_dir="${3:?Usage: $0 <app jar> <number of Workers> <input directory>}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
runtime="$here/runtime"
spark_home="${SPARK_HOME:-/opt/spark}"
java_home="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
[[ "$workers" =~ ^[1-9][0-9]*$ ]] || { echo "number of Workers must be a positive integer" >&2; exit 2; }
[[ -d "$input_dir" ]] || { echo "Missing input directory: $input_dir" >&2; exit 1; }
input_dir="$(realpath "$input_dir")"
case "$input_dir/" in
  "$repo/"*) input_outside_repo=false ;;
  *) input_outside_repo=true ;;
esac
[[ -f "$app_jar" ]] || { echo "Missing $app_jar; build the jar first." >&2; exit 1; }
app_jar="$(realpath "$app_jar")"
mkdir -p "$runtime/manifests" "$runtime/work"
for (( worker_index=1; worker_index<=workers; worker_index++ )); do
  worker_dir="$runtime/work/worker$worker_index"
  mkdir -p "$worker_dir"
  base="$runtime/manifests/executor_worker$worker_index"
  gramine-manifest \
    -Dlog_level="${CLUSTER_GRAMINE_LOG_LEVEL:-error}" \
    -Djava_home="$java_home" -Dspark_home="$spark_home" \
    -Dconf_dir="$runtime/conf" -Drepo_root="$repo" \
    -Dinput_dir="$input_dir" -Dinput_outside_repo="$input_outside_repo" \
    -Dworker_dir="$worker_dir" -Dapp_jar="$app_jar" \
    -Darch_libdir=/lib/x86_64-linux-gnu \
    -Denclave_size="${CLUSTER_ENCLAVE_SIZE:-32G}" \
    -Dmax_threads="${CLUSTER_ENCLAVE_THREADS:-512}" \
    "$here/executor.manifest.template" "$base.manifest"
  gramine-sgx-sign --manifest "$base.manifest" --output "$base.manifest.sgx" > "$base.sign.log" 2>&1 \
    || { tail -40 "$base.sign.log" >&2; exit 1; }
  echo "[Manifest] Signed $base.manifest.sgx"
done
