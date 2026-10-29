#!/usr/bin/env bash
# Usage: run_timing_arm.sh rya|weave [sgx|direct|native] [distribution|all] [rows-power] [keys-power] [repetitions]
set -euo pipefail
arm="${1:?Usage: $0 rya|weave [sgx|direct|native] [distribution|all] [rows-power] [keys-power] [repetitions]}"
mode="${2:-sgx}"
distribution="${3:-random}"
rows_power="${4:-26}"
keys_power="${5:-20}"
repetitions="${6:-1}"
[[ "$arm" == rya || "$arm" == weave ]] || { echo "arm must be rya or weave" >&2; exit 2; }
[[ "$mode" == sgx || "$mode" == direct || "$mode" == native ]] || { echo "mode must be sgx, direct or native" >&2; exit 2; }
[[ "$rows_power" =~ ^[0-9]+$ && "$keys_power" =~ ^[0-9]+$ && "$repetitions" =~ ^[1-9][0-9]*$ ]] || { echo "Invalid numeric argument" >&2; exit 2; }
(( rows_power >= keys_power && rows_power < 31 && keys_power < 31 )) || { echo "Require keys-power <= rows-power < 31" >&2; exit 2; }
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
runtime="$here/runtime"
spark_home="${SPARK_HOME:-/opt/spark}"
master_port="${TIMING_MASTER_PORT:-17077}"
master_ui_port="${TIMING_MASTER_UI_PORT:-18080}"
executor_heap="${TIMING_EXECUTOR_HEAP:-25g}"
driver_heap="${TIMING_DRIVER_HEAP:-4g}"
input_dir="${TIMING_INPUT_DIRECTORY:-$repo/Python_Generate_Data/data_benchmark}"
[[ -d "$input_dir" ]] || { echo "Missing input directory: $input_dir (set TIMING_INPUT_DIRECTORY)" >&2; exit 1; }
input_dir="$(realpath "$input_dir")/"
export TIMING_INPUT_DIRECTORY="$input_dir"
num_keys="$((1 << keys_power))"

case "$distribution" in
  group1) distributions=(random 'identical30%' 'identical49%') ;;
  group2) distributions=('identical10%' 'identical20%' 'identical40%') ;;
  group3) distributions=('identical5%' 'identical15%' 'identical25%' 'identical35%' 'identical45%') ;;
  all) distributions=(random 'identical5%' 'identical10%' 'identical15%' 'identical20%' 'identical25%' 'identical30%' 'identical35%' 'identical40%' 'identical45%' 'identical49%') ;;
  *) distributions=("$distribution") ;;
esac
files=()
for d in "${distributions[@]}"; do
  [[ "$d" == random || "$d" =~ ^identical([0-9]|[1-4][0-9])%$ ]] || { echo "Invalid distribution: $d" >&2; exit 2; }
  f="${d}_2^${rows_power}Rows_2^${keys_power}Keys_2Cols.csv"
  [[ -f "$input_dir$f" ]] || { echo "Missing input: $input_dir$f" >&2; exit 1; }
  expected_bytes="$((16 * ((1 << rows_power) + 1)))"
  actual_bytes="$(stat -c %s "$input_dir$f")"
  [[ "$actual_bytes" == "$expected_bytes" ]] \
    || { echo "Wrong input size for $f: $actual_bytes, expected $expected_bytes" >&2; exit 1; }
  [[ "$(head -n 1 "$input_dir$f" | tr -d '\r')" == 'column0,column1' ]] \
    || { echo "Wrong header in $f; expected column0,column1" >&2; exit 1; }
  files+=("$f")
done
input_files="$(IFS=,; echo "${files[*]}")"
key_columns="$(printf 'column0,%.0s' "${files[@]}")"
key_columns="${key_columns%,}"

[[ -f "$runtime/conf/spark-defaults.conf" ]] || { echo "Start the cluster first: $here/single_node_cluster.sh start" >&2; exit 1; }
cluster_state="$(curl --max-time 5 -fsS "http://127.0.0.1:$master_ui_port/json/" \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); w=[x for x in d["workers"] if x["state"] == "ALIVE"]; print(len(w), d["cores"], d["coresused"], sum(x["cores"] == 1 for x in w))')" \
  || { echo "Cannot read Spark Master state at port $master_ui_port" >&2; exit 1; }
[[ "$cluster_state" == '4 4 0 4' ]] || {
  echo "Need exactly four idle one-core Workers; Master state: $cluster_state (alive, cores, used, one-core)." >&2
  echo "Stop and restart this cluster to clean up orphaned Workers." >&2
  exit 1
}
if [[ "$mode" == sgx && ! -r /dev/sgx_enclave ]]; then
  echo "SGX device inaccessible. Run the cluster and this script with the sgx group (for example, sudo -u cc -g sgx -- ...)." >&2
  exit 1
fi

case "$arm" in
  rya)
    project="$here/../Rya_Jobs_Single_Node_Clusters_Timing"; jar="$project/target/scala-2.12/RyaJobs.jar"
    main_class=Rya.RyaJobs; result_root="$project"
    log4j="$project/spark-log4j.properties"
    # BITONIC_VERSION, OALLOC_SECURITY and LAMBDA: [Configure Rya] of run_Clusters_Timing.sh / TEST.sh.
    rya_props="-DBITONIC_VERSION=${BITONIC_VERSION:-recursive} -DOALLOC_SECURITY=${OALLOC_SECURITY:-lambda} -DLAMBDA=${LAMBDA:-20}"
    executor_props="-DOSORT_ALGO=bitonic -DBITONIC_BLOCK_KB=256 -DOCOMPACT_ALGO=orcompact -DOSHUFFLE_ALGO=orshuffle -DOHIST_METHOD=OHIST $rya_props"
    driver_props=(-DOSORT_ALGO=bitonic -DBITONIC_BLOCK_KB=256 -DOCOMPACT_ALGO=orcompact -DOSHUFFLE_ALGO=orshuffle -DOHIST_METHOD=OHIST -DBATCH_SIZE=numUniqueKeys $rya_props)
    ;;
  weave)
    project="$here/../Baseline_Weave_Jobs_Single_Node_Clusters_Timing"; jar="$project/target/scala-2.12/WeaveJobs.jar"
    main_class=Weave.WeaveJobs; result_root="$project"
    log4j="$project/spark-log4j.properties"
    executor_props=''
    driver_props=(-DBETA=1 -DDELTA=0 -DGLOBAL_SEED=42)
    ;;
esac
if [[ ! -f "$jar" ]] || [[ -n "$(find "$project/src/main/scala" -type f -newer "$jar" -print -quit)" ]]; then
  echo "[Build] $arm Timing jar"
  if [[ -n "${SBT_BIN:-}" ]]; then
    sbt_bin="$SBT_BIN"
  elif [[ -x /opt/sbt/bin/sbt ]]; then
    sbt_bin=/opt/sbt/bin/sbt
  else
    sbt_bin="$(command -v sbt || true)"
  fi
  [[ -n "$sbt_bin" && -x "$sbt_bin" ]] || { echo "Cannot find sbt; set SBT_BIN to its executable path" >&2; exit 1; }
  (cd "$project" && "$sbt_bin" -batch "set assembly / mainClass := Some(\"$main_class\")" assembly < /dev/null)
fi
[[ -f "$jar" ]] || { echo "Jar build failed: $jar" >&2; exit 1; }
# Gramine gives each one-core Worker its own start directory. Spark fetches the
# application jar there as ./RyaJobs.jar or ./WeaveJobs.jar. A rebuild leaves an
# old same-named copy from the previous application; Spark rejects a new copy
# with different bytes. No application is running (checked above), so remove
# only this arm's fetched jars before starting the next SparkContext.
for work_dir in "$runtime/work" "$runtime/work"/worker{1,2,3,4}; do
  stale_jar="$work_dir/$(basename "$jar")"
  if [[ -e "$stale_jar" ]]; then
    rm -f -- "$stale_jar"
    echo "[Cluster] Removed stale fetched jar: $stale_jar"
  fi
done
if [[ "$mode" != native ]]; then "$here/build_executor_manifest.sh" "$arm"; fi

mkdir -p "$result_root/runs"
run_dir="$(mktemp -d "$result_root/runs/${arm}_${distribution}_${mode}_XXXXXXXX")"
mkdir -p "$run_dir/result_plot"
echo "[Run] $run_dir"
echo "[Config] arm=$arm mode=$mode rows=2^$rows_power keys=2^$keys_power repetitions=$repetitions executor-heap=$executor_heap driver-heap=$driver_heap"
echo "[Config] input=$input_files"
if [[ "$arm" == rya ]]; then
  echo "[Config] rya: BITONIC_VERSION=${BITONIC_VERSION:-recursive} OALLOC_SECURITY=${OALLOC_SECURITY:-lambda} LAMBDA=${LAMBDA:-20}"
fi
export SPARK_HOME="$spark_home" SPARK_CONF_DIR="$runtime/conf" SPARK_LOCAL_IP=127.0.0.1
real_java="$(readlink -f "$(command -v java)")"
common_java=(
  "-Xms1g" "-Xmx$driver_heap" -XX:+UseG1GC -XX:MaxMetaspaceSize=512m
  -XX:ReservedCodeCacheSize=256m -XX:MaxDirectMemorySize=4g
  --add-opens=java.base/java.nio=ALL-UNNAMED
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED
  --add-opens=java.base/java.lang.invoke=ALL-UNNAMED
  --add-opens=java.base/java.util=ALL-UNNAMED
  --add-opens=java.base/java.lang=ALL-UNNAMED
  "-Dlog4j.configuration=file:$log4j"
  "-DTIMING_EXEC_MODE=$mode" "-DINPUT_DIRECTORY=$input_dir" "-DINPUT_FILES=$input_files"
  "-DKEY_COLUMN_NAMES=$key_columns" -DNUM_WORKERS=4 "-DNUM_UNIQUE_KEYS=$num_keys"
  -DALPHA=2 -DSPARK_COMPRESSION=false -DSTORE_IN_CACHE=false
  -DCHECK_CORRECTNESS=false -DSAVE_RESULT=false "-DREPETITIONS=$repetitions"
  -DSLEEPING_TIME=20000 -DREDUCER_JOBS=perkeymedian -DDOC_ID_COLUMN_INDEX=1
  -DVALUE_COLUMN_INDEX=1 -DVALUE_STRING=false -DVALUE_STRING_WIDTH=14
  -DMANUALLY_SET_SPARK_MEMORY=false -DMEMORY_MONITOR=false
)
executor_opts="-XX:ActiveProcessorCount=2 -XX:+UseG1GC -XX:MaxMetaspaceSize=512m -XX:CompressedClassSpaceSize=512m -XX:ReservedCodeCacheSize=256m -XX:MaxDirectMemorySize=2g --add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.lang=ALL-UNNAMED -Dlog4j.configuration=file:$log4j -DTIMING_EXEC_MODE=$mode -DNUM_UNIQUE_KEYS=$num_keys $executor_props"

cd "$run_dir"
"$real_java" "${common_java[@]}" "${driver_props[@]}" \
  -cp "$runtime/conf:$spark_home/jars/*" org.apache.spark.deploy.SparkSubmit \
  --master "spark://127.0.0.1:$master_port" --deploy-mode client \
  --class "$main_class" \
  --conf spark.driver.host=127.0.0.1 --conf spark.driver.bindAddress=127.0.0.1 \
  --conf spark.ui.enabled=false --conf spark.eventLog.enabled=false \
  --conf spark.executor.cores=1 --conf "spark.executor.memory=$executor_heap" \
  --conf spark.cores.max=4 --conf spark.scheduler.minRegisteredResourcesRatio=1.0 \
  --conf spark.scheduler.maxRegisteredResourcesWaitingTime=3600s \
  --conf "spark.local.dir=$runtime/spark-local" \
  --conf "spark.executorEnv.RYA_ENCLAVE_MODE=$mode" \
  --conf "spark.executorEnv.RYA_MANIFEST_BASE=$runtime/manifests/executor_$arm" \
  --conf "spark.executorEnv.RYA_ENCLAVE_LOGDIR=$runtime/logs" \
  --conf "spark.executor.extraJavaOptions=$executor_opts" \
  "local:$jar" 2>&1 | tee "$run_dir/run.log.txt"
echo "[Done] $run_dir"
