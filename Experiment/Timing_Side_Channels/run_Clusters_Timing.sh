#!/usr/bin/env bash
# ==============================================================================
# Single-node Timing chain: four Spark Workers, four one-core executor enclaves.
# Master and driver are native processes on this same machine.
#
# Three groups per arm. TIMING_ARMS selects the arms (default "rya": Rya G1 -> Rya G2 -> Rya G3);
# TIMING_ARMS="weave rya" runs the original chain order:
#   Weave G1 -> Rya G1 -> Weave G2 -> Rya G2 -> Weave G3 -> Rya G3
# Each group has its own short log and run directory. After a group's second
# failure, the local Spark cluster is restarted before its final attempt.
#
# Usage: ./run_Clusters_Timing.sh [sgx|direct|native] [rows-power] [keys-power] [repetitions] [start group, e.g. rya1]
# ==============================================================================
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# -------------------- Experiment configuration --------------------
EXEC_MODE="${1:-sgx}"
ROWS_POWER="${2:-26}"
KEYS_POWER="${3:-20}"
REPETITIONS="${4:-6}"  # first repetition is warm-up
# Arms of the chain, in order within every group: "rya" (default), "weave", or "weave rya".
export TIMING_ARMS="${TIMING_ARMS:-rya}"
START_AT="${5:-${TIMING_ARMS%% *}1}"
export TIMING_EXECUTOR_HEAP="${TIMING_EXECUTOR_HEAP:-25g}"
export TIMING_ENCLAVE_SIZE="${TIMING_ENCLAVE_SIZE:-32G}"
MAX_RETRIES=3
RETRY_SLEEP=60
GROUP_SLEEP=10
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
# ------------------------------------------------------------------

[[ "$EXEC_MODE" == sgx || "$EXEC_MODE" == direct || "$EXEC_MODE" == native ]] \
  || { echo "Mode must be sgx, direct or native" >&2; exit 2; }
group_order=()
for g in 1 2 3; do
  for arm in $TIMING_ARMS; do
    [[ "$arm" == weave || "$arm" == rya ]] || { echo "TIMING_ARMS may contain only weave and rya" >&2; exit 2; }
    group_order+=("$arm$g")
  done
done
start_index=-1
for i in "${!group_order[@]}"; do
  if [[ "${group_order[i]}" == "$START_AT" ]]; then start_index="$i"; break; fi
done
(( start_index >= 0 )) || { echo "Start group must be one of: ${group_order[*]}" >&2; exit 2; }

# The server's cc account can use sudo to enter the existing sgx group for this
# process only. This does not edit /dev permissions or require a new login.
if [[ "$EXEC_MODE" == sgx && ! -r /dev/sgx_enclave ]]; then
  if sudo -n true >/dev/null 2>&1; then
    exec sudo -n -u "$(id -un)" -g sgx -- env \
      "TIMING_EXECUTOR_HEAP=$TIMING_EXECUTOR_HEAP" \
      "TIMING_ENCLAVE_SIZE=$TIMING_ENCLAVE_SIZE" \
      "TIMING_INPUT_DIRECTORY=${TIMING_INPUT_DIRECTORY:-$here/../../Python_Generate_Data/data_benchmark}" \
      "TIMING_ARMS=$TIMING_ARMS" "BITONIC_VERSION=$BITONIC_VERSION" \
      "OALLOC_SECURITY=$OALLOC_SECURITY" "LAMBDA=$LAMBDA" \
      "$0" "$@"
  fi
  echo "Cannot open /dev/sgx_enclave. Run with the sgx group." >&2
  exit 1
fi

runtime="$here/Clusters_Setup/runtime"
mkdir -p "$runtime/logs"
chain_log="$runtime/logs/chain_$(date +%Y%m%d-%H%M%S).log.txt"
exec > >(tee "$chain_log") 2>&1
echo "[Chain] log: $chain_log"
echo "[Chain] mode=$EXEC_MODE rows=2^$ROWS_POWER keys=2^$KEYS_POWER repetitions=$REPETITIONS start-at=$START_AT"
echo "[Chain] groups: ${group_order[*]}"
echo "[Chain] rya: BITONIC_VERSION=$BITONIC_VERSION OALLOC_SECURITY=$OALLOC_SECURITY LAMBDA=$LAMBDA"
if [[ "$EXEC_MODE" == sgx ]]; then
  echo "[Chain] four SGX executors: $TIMING_EXECUTOR_HEAP heap, $TIMING_ENCLAVE_SIZE enclave limit each"
else
  echo "[Chain] four $EXEC_MODE executors: $TIMING_EXECUTOR_HEAP heap each"
fi

cluster_started=false
cleanup() {
  if [[ "$cluster_started" == true ]]; then
    "$here/Clusters_Setup/single_node_cluster.sh" stop || true
  fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
"$here/Clusters_Setup/single_node_cluster.sh" start
cluster_started=true

run_group() {
  local arm="$1" group="$2" script attempt=1
  case "$arm" in
    weave) script="$here/Baseline_Weave_Jobs_Single_Node_Clusters_Timing/run_baseline_Weave_Jobs_Clusters_Timing.sh" ;;
    rya) script="$here/Rya_Jobs_Single_Node_Clusters_Timing/run_Rya_Jobs_Clusters_Timing.sh" ;;
  esac
  while (( attempt <= MAX_RETRIES )); do
    echo "[Group] $arm $group, attempt $attempt/$MAX_RETRIES"
    if "$script" "$EXEC_MODE" "$group" "$ROWS_POWER" "$KEYS_POWER" "$REPETITIONS"; then
      echo "[Group] $arm $group succeeded"
      return 0
    fi
    echo "[Warning] $arm $group failed on attempt $attempt"
    if (( attempt == 2 )); then
      echo "[Recovery] $arm $group failed twice; restarting Master and four Workers before attempt 3/$MAX_RETRIES"
      "$here/Clusters_Setup/single_node_cluster.sh" stop
      "$here/Clusters_Setup/single_node_cluster.sh" start
      echo "[Recovery] Cluster restarted; retrying $arm $group"
    elif (( attempt < MAX_RETRIES )); then
      echo "[Retry] Waiting ${RETRY_SLEEP}s before retrying $arm $group"
      sleep "$RETRY_SLEEP"
    fi
    (( attempt++ ))
  done
  echo "[Error] $arm $group failed after $MAX_RETRIES attempts; stopping chain" >&2
  return 1
}

for (( i=start_index; i<${#group_order[@]}; i++ )); do
  if (( i > start_index )); then sleep "$GROUP_SLEEP"; fi
  entry="${group_order[i]}"
  arm="${entry%[123]}"
  group="group${entry: -1}"
  run_group "$arm" "$group"
done
echo "[Chain] completed from $START_AT through ${group_order[-1]}"
