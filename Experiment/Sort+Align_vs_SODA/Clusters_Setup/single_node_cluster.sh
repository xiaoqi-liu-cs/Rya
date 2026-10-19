#!/usr/bin/env bash
# Local Spark standalone cluster: one Master plus CLUSTER_WORKERS one-core Worker daemons.
# Each Worker launches exactly one executor JVM through executor-java (in sgx mode: one enclave each).
# Usage: single_node_cluster.sh start|status|stop
#
# Copied from Experiment/Timing_Side_Channels/Clusters_Setup/single_node_cluster.sh. Changes:
#   - the number of Workers is CLUSTER_WORKERS (default 4) instead of a fixed 4;
#   - its own runtime directory (./runtime) and ports (Master 17177 / UI 18180, Workers 17190+i / 18180+i),
#     so it never touches a Timing cluster on the same machine; variables CLUSTER_* instead of TIMING_*;
#   - spark.local.dir: a runtime directory on a /mnt passthrough (WSL) is replaced by a local Linux
#     directory (CLUSTER_LOCAL_DIR overrides), as run_SortAlign_vs_SODA_Spark.sh does for spark_tmp.
set -euo pipefail
action="${1:-status}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
runtime="$here/runtime"
spark_home="${SPARK_HOME:-/opt/spark}"
workers="${CLUSTER_WORKERS:-4}"
master_port="${CLUSTER_MASTER_PORT:-17177}"
master_ui_port="${CLUSTER_MASTER_UI_PORT:-18180}"
executor_heap="${CLUSTER_EXECUTOR_MEM:-24g}"
master="spark://127.0.0.1:$master_port"
real_java="$(readlink -f "$(command -v java)")"
[[ "$workers" =~ ^[1-9][0-9]*$ ]] || { echo "CLUSTER_WORKERS must be a positive integer" >&2; exit 2; }

owned_pid() {
  local file="$1" class="$2" pid args
  [[ -f "$file" ]] || return 1
  pid="$(cat "$file")"
  [[ "$pid" =~ ^[0-9]+$ ]] || return 1
  args="$(ps -p "$pid" -o args= 2>/dev/null || true)"
  [[ "$args" == *"$class"* ]]
}

# A Worker can outlive its PID file (for example, after an interrupted chain).
# Match only Workers launched with this cluster's private work directories.
owned_worker_pids() {
  ps -ewwo pid=,comm=,args= | awk -v marker="--work-dir $runtime/work/worker" \
    '$2 == "java" && index($0, "org.apache.spark.deploy.worker.Worker") && index($0, marker) {print $1}'
}

stop_workers() {
  local pid attempt
  local -a pids=()
  mapfile -t pids < <(owned_worker_pids)
  for pid in "${pids[@]}"; do
    echo "[Stop] org.apache.spark.deploy.worker.Worker PID $pid"
    kill "$pid" 2>/dev/null || true
    # SIGTERM is held while a process is job-control suspended (state T).
    kill -CONT "$pid" 2>/dev/null || true
  done
  for (( attempt=0; attempt<20; attempt++ )); do
    [[ -z "$(owned_worker_pids)" ]] && return 0
    sleep 1
  done
  # Restrict the forced cleanup to Workers still using this runtime directory.
  mapfile -t pids < <(owned_worker_pids)
  for pid in "${pids[@]}"; do
    echo "[Stop] Forcing stalled Worker PID $pid"
    kill -KILL "$pid" 2>/dev/null || true
  done
  for (( attempt=0; attempt<5; attempt++ )); do
    [[ -z "$(owned_worker_pids)" ]] && return 0
    sleep 1
  done
  echo "[Error] Could not stop all Workers owned by $runtime" >&2
  return 1
}

stop_master() {
  local pid attempt
  owned_pid "$runtime/pids/master.pid" 'org.apache.spark.deploy.master.Master' || return 0
  pid="$(cat "$runtime/pids/master.pid")"
  echo "[Stop] org.apache.spark.deploy.master.Master PID $pid"
  kill "$pid" 2>/dev/null || true
  kill -CONT "$pid" 2>/dev/null || true
  for (( attempt=0; attempt<20; attempt++ )); do
    if ! owned_pid "$runtime/pids/master.pid" 'org.apache.spark.deploy.master.Master'; then return 0; fi
    sleep 1
  done
  if owned_pid "$runtime/pids/master.pid" 'org.apache.spark.deploy.master.Master'; then
    echo "[Stop] Forcing stalled Master PID $pid"
    kill -KILL "$pid" 2>/dev/null || true
  fi
  for (( attempt=0; attempt<5; attempt++ )); do
    if ! owned_pid "$runtime/pids/master.pid" 'org.apache.spark.deploy.master.Master'; then return 0; fi
    sleep 1
  done
  echo "[Error] Could not stop Master PID $pid" >&2
  return 1
}

stop_cluster() {
  local failed=0
  stop_workers || failed=1
  stop_master || failed=1
  (( failed == 0 )) || return 1
  rm -f "$runtime"/pids/worker*.pid "$runtime/pids/master.pid"
}

# "alive cores used one-core" of the Master, e.g. "4 4 0 4" for four idle one-core Workers.
master_state() {
  curl --max-time 3 -fsS "http://127.0.0.1:$master_ui_port/json/" 2>/dev/null \
    | python3 -c 'import json,sys; d=json.load(sys.stdin); w=[x for x in d["workers"] if x["state"] == "ALIVE"]; print(len(w), d["cores"], d["coresused"], sum(x["cores"] == 1 for x in w))' 2>/dev/null || true
}

case "$action" in
  stop) stop_cluster; exit 0 ;;
  status)
    if owned_pid "$runtime/pids/master.pid" 'org.apache.spark.deploy.master.Master'; then
      echo "[Master] PID $(cat "$runtime/pids/master.pid") at $master; (alive, cores, used, one-core) = ($(master_state))"
    else
      echo "[Master] stopped"
    fi
    exit 0
    ;;
  # Exit 0 when the Master answers with exactly CLUSTER_WORKERS idle one-core Workers.
  check) [[ "$(master_state)" == "$workers $workers 0 $workers" ]]; exit $? ;;
  start) ;;
  *) echo "Usage: $0 start|status|check|stop" >&2; exit 2 ;;
esac

[[ -x "$spark_home/bin/spark-class" ]] || { echo "Missing Spark at $spark_home" >&2; exit 1; }
if owned_pid "$runtime/pids/master.pid" 'org.apache.spark.deploy.master.Master'; then
  echo "[Cluster] Already running; use '$0 status' or '$0 stop'." >&2
  exit 1
fi
if curl --max-time 2 -fsS "http://127.0.0.1:$master_ui_port/json/" >/dev/null 2>&1; then
  echo "[Cluster] A Master already answers on port $master_ui_port; refusing to replace it." >&2
  exit 1
fi
# The previous Master may be gone while its Workers keep reconnecting. Remove
# those Workers before a new Master starts, so exactly CLUSTER_WORKERS can register.
stop_workers
mkdir -p "$runtime"/{conf,logs,pids,work,manifests,wrapper/bin}
for (( i=1; i<=workers; i++ )); do mkdir -p "$runtime/work/worker$i"; done
cp "$here/executor-java" "$runtime/wrapper/bin/java"
chmod 755 "$runtime/wrapper/bin/java"

# Spark's shuffle is a many-small-writes workload: keep it off a /mnt passthrough (9p under WSL).
local_dir="${CLUSTER_LOCAL_DIR:-}"
if [[ -z "$local_dir" ]]; then
  case "$runtime" in
    /mnt/*) local_dir="$HOME/spark_clusters_local_$(id -u)" ;;
    *)      local_dir="$runtime/spark-local" ;;
  esac
fi
mkdir -p "$local_dir"

# Isolated configuration: never rewrite the system-wide /opt/spark/conf files.
secret_file="$runtime/spark-auth.secret"
if [[ ! -s "$secret_file" ]]; then (umask 077; openssl rand -hex 32 > "$secret_file"); fi
chmod 600 "$secret_file"
secret="$(cat "$secret_file")"
cat > "$runtime/conf/spark-env.sh" <<EOF
#!/usr/bin/env bash
export JAVA_HOME="$runtime/wrapper"
export RYA_REAL_JAVA="$real_java"
export RYA_ENCLAVE_LOGDIR="$runtime/logs"
export SPARK_HOME="$spark_home"
export SPARK_LOCAL_IP=127.0.0.1
export SPARK_LOCAL_DIRS="$local_dir"
_hard_nofile=\$(ulimit -Hn); [ \$_hard_nofile = unlimited ] && _hard_nofile=1048576
ulimit -n \$_hard_nofile 2>/dev/null || true
EOF
cat > "$runtime/conf/spark-defaults.conf" <<EOF
spark.master $master
spark.authenticate true
spark.authenticate.secret $secret
spark.network.crypto.enabled true
spark.local.dir $local_dir
spark.eventLog.enabled false
spark.ui.enabled false
EOF
chmod 600 "$runtime/conf/spark-defaults.conf"
export SPARK_HOME="$spark_home" SPARK_CONF_DIR="$runtime/conf" SPARK_LOCAL_IP=127.0.0.1

# A direct spark-class process execs the daemon JVM, so its PID can be stopped
# without touching other Spark experiments on this host.
nohup "$spark_home/bin/spark-class" org.apache.spark.deploy.master.Master \
  --host 127.0.0.1 --port "$master_port" --webui-port "$master_ui_port" \
  > "$runtime/logs/master.log" 2>&1 < /dev/null &
echo "$!" > "$runtime/pids/master.pid"

ready=false
for _ in {1..30}; do
  if curl --max-time 2 -fsS "http://127.0.0.1:$master_ui_port/json/" >/dev/null 2>&1; then ready=true; break; fi
  sleep 1
done
if [[ "$ready" != true ]]; then
  echo "[Error] Master did not start; see $runtime/logs/master.log" >&2
  stop_cluster
  exit 1
fi

for (( i=1; i<=workers; i++ )); do
  RYA_WORKER_INDEX="$i" nohup "$spark_home/bin/spark-class" org.apache.spark.deploy.worker.Worker \
    --host 127.0.0.1 --port "$((17190+i))" --webui-port "$((18180+i))" \
    --cores 1 --memory "$executor_heap" --work-dir "$runtime/work/worker$i" "$master" \
    > "$runtime/logs/worker$i.log" 2>&1 < /dev/null &
  echo "$!" > "$runtime/pids/worker$i.pid"
done

ready=false
state=""
for _ in {1..60}; do
  state="$(master_state)"
  if [[ "$state" == "$workers $workers 0 $workers" ]]; then ready=true; break; fi
  sleep 1
done
if [[ "$ready" != true ]]; then
  echo "[Error] Expected $workers idle one-core Workers; Master state: ${state:-unavailable} (alive, cores, used, one-core). See $runtime/logs/worker*.log" >&2
  stop_cluster
  exit 1
fi
echo "[Cluster] $master: $workers Worker daemons, one core each, $executor_heap executor heap each, spark.local.dir $local_dir"
