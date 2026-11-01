#!/usr/bin/env bash
# =============================================================================
# Cross-node launcher, sourced by run_Rya_Jobs_Clusters*.sh and which hold the experiment configuration.
#
# One Rya worker (weaver + reducer) = one Spark executor with one core:
#   master  : the driver (run everything from here)
#   workers : 8 nodes x 4 executors = 32 Rya workers
#
# EXEC_MODE applies to the driver AND to every executor:
#   native  plain JVMs
#   direct  Gramine LibOS without SGX
#   sgx     SGX enclaves: 128G for the driver, 32G for each executor
#
# The standalone cluster (Master + Worker daemons) must already be running:
#     $SPARK_HOME/sbin/start-all.sh
# and it stays up across runs and across modes. The executors are what come and
# go: Spark launches them for every SparkContext and stops them with it, and the
# executor runtime is passed per application (spark.executorEnv.RYA_ENCLAVE_MODE,
# read by /opt/rya/enclave-java/bin/java), so switching modes restarts nothing.
# =============================================================================

# Exported: SparkSubmit finds spark-defaults.conf through $SPARK_HOME, and without
# it the driver would silently run without the executor heap and the auth secret.
export SPARK_HOME="${SPARK_HOME:-/opt/spark}"
RYA_ROOT="${RYA_ROOT:-/opt/rya}"
RYA_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$RYA_DIR" || exit 1

read_hosts() { sed -e 's/#.*//' -e 's/\r$//' -e '/^[[:space:]]*$/d' "$1"; }
MASTER_IP="$(read_hosts ../Clusters_Setup/master.txt | head -1)"
mapfile -t WORKERS < <(read_hosts ../Clusters_Setup/workers.txt)
LOCAL_IP="$(ip -4 route get "$MASTER_IP" | grep -oP 'src \K\S+' | head -1)"
JAR="$RYA_ROOT/jars/RyaJobs.jar"
INPUT_DIRECTORY="${INPUT_DIRECTORY%/}/"

die() { echo -e "\n[Error] $*" >&2; exit 1; }

# -----------------------------------------------------------------------------
# Host file-descriptor limit. MUST be raised before any gramine-sgx run.
#
# Under Gramine every file and socket the enclave opens costs a descriptor in the UNTRUSTED host
# process, and that process keeps the soft RLIMIT_NOFILE of the shell that started it - 1024 in a
# login shell. The JVM's usual protection does not apply: HotSpot raises RLIMIT_NOFILE to the hard
# limit at startup (-XX:+MaxFDLimit), but inside an enclave that setrlimit only updates Gramine's
# emulated limit and never reaches the host process. That is the whole reason native mode never
# hits this and sgx always does.
#
# 235 of the driver's descriptors are the /opt/spark/jars classpath, which the JVM holds open for
# the entire run, so the remaining ~750 are consumed by Netty sockets once a few SparkContexts
# with 8-32 executors have come and gone. Everything then fails at once, and never as EMFILE:
# Gramine maps the host's EMFILE to PAL_ERROR_DENIED, which reaches the JVM as EACCES. The
# symptoms are therefore
#   "create_pipe failed: Permission denied (EACCES)"
#   "PalStreamOpen / PalStreamWaitForClient failed: Operation denied (PAL_ERROR_DENIED)"
#   java.nio.file.AccessDeniedException: /var/tmp/spark-local/blockmgr-*/NN
#   "pthread_create failed (EAGAIN)" -> "OutOfMemoryError: unable to create native thread"
#   "Input path does not exist: file:/opt/rya/data/....csv"   for a file that IS there,
#       because java.io.File.exists() returns false for any stat that fails.
# Measured in an enclave with the host soft limit at 1024: the 960th open fails.
# -----------------------------------------------------------------------------
_hard_nofile="$(ulimit -Hn)"
[[ "$_hard_nofile" == unlimited ]] && _hard_nofile=1048576
ulimit -n "$_hard_nofile" 2>/dev/null \
    || echo "[Warning] could not raise the open-file limit above $(ulimit -n); sgx runs may fail." >&2

# Run a command on all workers at once. Fails if it failed on any of them.
all_workers() {
    local pids=() rc=0 w p
    for w in "${WORKERS[@]}"; do ssh -n "$w" "$@" & pids+=($!); done
    for p in "${pids[@]}"; do wait "$p" || rc=1; done
    return $rc
}

# Copy a local file to the same directory on all workers at once.
copy_to_workers() {
    local file="$1" dir="$2" pids=() rc=0 w p
    all_workers "mkdir -p '$dir'" || return 1
    for w in "${WORKERS[@]}"; do rsync -a "$file" "$w:$dir/" & pids+=($!); done
    for p in "${pids[@]}"; do wait "$p" || rc=1; done
    return $rc
}

# -----------------------------------------------------------------------------
# 0. The cluster is up, idle and configured.
#    $1 = every NUM_WORKERS list of this run, e.g. "8,16,32"
# -----------------------------------------------------------------------------
check_cluster() {
    local need defaults="$SPARK_HOME/conf/spark-defaults.conf" free master_log
    need="$(tr ', ' '\n\n' <<< "$1" | grep -v '^$' | sort -n | tail -1)"

    [[ "$LOCAL_IP" == "$MASTER_IP" ]] || die "Run this on the master ($MASTER_IP), not on $LOCAL_IP."
    case "$EXEC_MODE" in native|direct|sgx) ;; *) die "EXEC_MODE must be native, direct or sgx." ;; esac

    # A driver from an earlier run that is still alive - stopped with Ctrl+Z, left behind by a
    # killed terminal, or simply never reaped - keeps its whole enclave alive, and without EDMM
    # that enclave is committed: its backing store stays resident in this node's memory (Shmem in
    # /proc/meminfo, ~90G for the 128G driver). The next sgx run then finds neither EPC nor RAM
    # for its own enclave, and Gramine reports that in ways that look like anything but memory:
    #   "PalStreamOpen / PalStreamWaitForClient failed: Operation denied (PAL_ERROR_DENIED)"
    #   "pthread_create failed (EAGAIN)" -> "OutOfMemoryError: unable to create native thread"
    #   "Input path does not exist: file:/opt/rya/data/....csv"  for a file that IS there,
    #       because java.io.File.exists() returns false for any stat that fails.
    # Refuse to start instead of debugging that again.
    local stale
    stale="$(pgrep -f 'gramine/sgx/loader .*libpal\.so init' | tr '\n' ' ')"
    [[ -z "$stale" ]] || die "A Gramine driver enclave from an earlier run is still alive: PID(s) $stale
       It pins its enclave in this node's memory, so this run would fail with PAL_ERROR_DENIED,
       'unable to create native thread' or a missing input file. Stop it and wait for the kernel
       to release the enclave (about a minute):
           kill -9 $stale
           grep Shmem: /proc/meminfo        # a few MB when the memory is really back"

    # The driver heap is the cluster-wide setting from 01-setup-spark-scala.sh. spark-submit would turn
    # it into -Xmx; this script starts the driver JVM itself (the only way to put it in an enclave).
    DRIVER_MEM="$(awk '$1 == "spark.driver.memory" {print $2}' "$defaults" 2>/dev/null)"
    [[ -n "$DRIVER_MEM" ]] || die "spark.driver.memory not in $defaults. Run Clusters_Setup/01-setup-spark-scala.sh."

    # RyaJobs enables spark.authenticate; see "RPC authentication secret" in 01-setup-spark-scala.sh.
    grep -q '^spark.authenticate.secret' "$defaults" \
        || die "No spark.authenticate.secret in $defaults. Re-run 01-setup-spark-scala.sh on all nodes, then restart the cluster."
    master_log="$(ls -t "$SPARK_HOME"/logs/*deploy.master.Master*.out 2>/dev/null | head -1)"
    grep -q "authentication disabled" "$master_log" 2>/dev/null \
        && die "The running Spark Master was started without authentication. Restart the cluster: \$SPARK_HOME/sbin/stop-all.sh; \$SPARK_HOME/sbin/start-all.sh"

    free="$(curl -s "http://$MASTER_IP:8080/json/" \
        | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["cores"] - d["coresused"])' 2>/dev/null)"
    [[ -n "$free" ]] || die "Spark Master not reachable at $MASTER_IP:8080. Start the cluster: \$SPARK_HOME/sbin/start-all.sh"
    (( free >= need )) || die "The cluster has $free free cores, NUM_WORKERS needs $need. Missing workers, or another application still running?"
    echo "  [✓] cluster: $free free executor cores, driver heap $DRIVER_MEM, authentication on, $(ulimit -n) open files"
}

# -----------------------------------------------------------------------------
# 1. Input files: validate on the master, then copy to every worker.
#    $1 = INPUT_FILES, $2 = KEY_COLUMN_NAMES (comma-separated, same length)
#
# Spark reads file:// paths on the node where each task runs, so every worker
# needs the file at the same path. rsync -a skips a file whose size and mtime
# already match, so only the first run of a dataset pays for the copy.
# -----------------------------------------------------------------------------
sync_inputs() {
    local files keys i f
    IFS=',' read -r -a files <<< "$1"
    IFS=',' read -r -a keys <<< "$2"
    (( ${#files[@]} == ${#keys[@]} )) \
        || die "INPUT_FILES has ${#files[@]} entries but KEY_COLUMN_NAMES has ${#keys[@]}."
    # The enclaves mount no data path other than $RYA_ROOT.
    [[ "$EXEC_MODE" == native || "$INPUT_DIRECTORY" == "$RYA_ROOT"/* ]] \
        || die "INPUT_DIRECTORY must be under $RYA_ROOT in $EXEC_MODE mode (e.g. $RYA_ROOT/data/)."

    for i in "${!files[@]}"; do
        f="$INPUT_DIRECTORY${files[$i]}"
        [[ -f "$f" ]] || die "File does not exist on the master: $f"
        head -n 1 "$f" | tr -d '\r' | grep -q "${keys[$i]}" \
            || die "Key column '${keys[$i]}' not in the header of $f: $(head -n 1 "$f")"
        copy_to_workers "$f" "$INPUT_DIRECTORY" || die "Copying $f to the workers failed."
        echo "  [✓] ${files[$i]} (key ${keys[$i]}) present on master + ${#WORKERS[@]} workers"
    done
}

# -----------------------------------------------------------------------------
# 2. RyaJobs.jar: built once on the master, identical bytes at $JAR on every node.
#    The driver passes it as local:$JAR, so each executor loads it from its own
#    disk instead of fetching it from the driver.
# -----------------------------------------------------------------------------
build_and_distribute_jar() {
    local sum
    if [[ "$RE_BUILD" == "true" ]]; then
        echo "  [RE_BUILD] sbt assembly ..."
        # stdin redirected: sbt can leave the terminal in non-blocking mode, which
        # breaks the shell's own read of this script.
        sbt -batch clean assembly < /dev/null || die "sbt assembly failed."
    fi
    [[ -f target/scala-2.12/RyaJobs.jar ]] || die "target/scala-2.12/RyaJobs.jar missing; set RE_BUILD=true."
    install -D -m 644 target/scala-2.12/RyaJobs.jar "$JAR"
    copy_to_workers "$JAR" "$RYA_ROOT/jars" || die "Copying $JAR to the workers failed."
    sum="$(sha256sum "$JAR" | cut -d' ' -f1)"
    all_workers "echo '$sum  $JAR' | sha256sum -c --quiet" || die "$JAR differs on a worker."
    # In sgx mode every executor of a node runs in $SPARK_HOME/work itself (Gramine fixes the start
    # directory when the manifest is built), so they all share one ./RyaJobs.jar there. Spark refuses to
    # start an executor whose ./RyaJobs.jar differs from the JAR it was given, which after a rebuild stops
    # every executor. Placing the new JAR there first also keeps 4 executors from copying it at once.
    all_workers "install -m 644 '$JAR' '$SPARK_HOME/work/RyaJobs.jar'" || die "Placing $JAR in $SPARK_HOME/work failed."
    echo "  [✓] $JAR identical on master + ${#WORKERS[@]} workers (sha256 ${sum:0:12})"
}

# -----------------------------------------------------------------------------
# 3. Runtime for EXEC_MODE: the driver command and the executor mode.
# -----------------------------------------------------------------------------
prepare_mode() {
    case "$EXEC_MODE" in
        native) DRIVER_CMD=(java);                      EXECUTOR_MODE="off" ;;
        direct) DRIVER_CMD=(gramine-direct rya-driver); EXECUTOR_MODE="direct" ;;
        sgx)    DRIVER_CMD=(gramine-sgx rya-driver);    EXECUTOR_MODE="sgx" ;;
    esac
    if [[ "$EXEC_MODE" != native ]]; then
        make SGX=$([[ "$EXEC_MODE" == sgx ]] && echo 1 || echo 0) >/dev/null || die "Building the driver manifest failed (make)."
        all_workers "test -f $RYA_ROOT/manifests/executor.manifest.sgx -a -x $RYA_ROOT/enclave-java/bin/java" \
            || die "Executor enclave missing on a worker. Run Test_Gramine_SparkPi/build.sh on every worker."
        # The signed manifests list the real JVM binary as a TRUSTED file, by hash. An unattended
        # openjdk security upgrade (17.0.20+8 -> 17.0.20.1+1, which hit 3 workers on 2026-09-22 and
        # the master + 1 more worker at 06:10 on 2026-09-23) replaces that binary and Gramine then
        # refuses to start the enclave with
        #     [P1:T1:] error: libos_init() failed in init_exec_handle: Operation not permitted (EPERM)
        # On a WORKER that message appears only in /opt/spark/work/<appId>/<execId>/stderr, never in
        # the driver log: the executor exits with code 1, the Master launches another one, and
        # because maxExecutorRetries counts only CONSECUTIVE failures the healthy nodes keep
        # resetting it, so it respawns forever (ids past 130) while the driver waits for
        # minRegisteredResourcesRatio=1.0 and eventually reports "only 28 of 32 executors
        # registered". On the MASTER the driver dies with no Spark output at all.
        # Compare the hashes here instead. One sha256 of a 14 KB file per node.
        if [[ "$EXEC_MODE" == sgx ]]; then
            all_workers 'M=/opt/rya/manifests/executor.manifest; J=$(sed -n "s/^entrypoint = \"\(.*\)\"$/\1/p" $M | head -1); W=$(grep -A1 -F "uri = \"file:$J\"" $M | sed -n "s/.*sha256 = \"\(.*\)\"/\1/p" | head -1); A=$(sha256sum "$J" | cut -d" " -f1); [ -n "$W" ] && [ "$W" = "$A" ]' \
                || die "A worker's JVM no longer matches its signed executor enclave - usually an unattended openjdk upgrade.
       Find the odd node(s):
           for w in \$(cat ../Clusters_Setup/workers.txt); do echo -n \"\$w \"; ssh -n \$w 'sha256sum /usr/lib/jvm/java-17-openjdk-amd64/bin/java'; done
       Re-sign on each of them:
           ssh <node> 'cd ~/Rya/Experiment_Clusters/Test_Gramine_SparkPi && JAVA_HOME_REAL=/usr/lib/jvm/java-17-openjdk-amd64 ./build.sh'
       To stop it recurring:
           sudo apt-mark hold openjdk-17-jre-headless openjdk-17-jdk-headless openjdk-17-jdk openjdk-17-jre
       NOTE the master cannot ssh to itself, so a 'for h in \$(cat {master,workers}.txt)' loop
       silently skips it - run the hold on the master locally, without ssh."
            # Same check for the DRIVER's own manifest here on the master. The Makefile now lists
            # $(JAVA_HOME)/bin/java as a prerequisite, so the `make` above re-signs by itself; this
            # catches a stale signature that slipped through anyway.
            local dm dj dw da
            dm="${DRIVER_CMD[1]}.manifest"
            dj="$(sed -n 's/^entrypoint = "\(.*\)"$/\1/p' "$dm" 2>/dev/null | head -1)"
            dw="$(grep -A1 -F "uri = \"file:$dj\"" "$dm" 2>/dev/null | sed -n 's/.*sha256 = "\(.*\)"/\1/p' | head -1)"
            da="$([[ -n "$dj" ]] && sha256sum "$dj" | cut -d' ' -f1)"
            [[ -n "$dw" && "$dw" == "$da" ]] \
                || die "The driver manifest $dm no longer matches $dj - the master's JVM changed.
       Re-sign it:  make clean && make"
        fi
    fi
    echo "  [✓] mode $EXEC_MODE: driver '${DRIVER_CMD[*]}', executors RYA_ENCLAVE_MODE=$EXECUTOR_MODE"
}

# -----------------------------------------------------------------------------
# 4. Start the driver.
#    $1 = INPUT_FILES  $2 = KEY_COLUMN_NAMES  $3 = REDUCER_JOBS  $4 = NUM_WORKERS
#    Returns the driver's exit code; the output also goes to logs/.
# -----------------------------------------------------------------------------
ADD_OPENS=(
    # Kryo and Spark 3.2 reach into JDK internals; JDK 17 refuses without these.
    --add-opens=java.base/java.nio=ALL-UNNAMED
    --add-opens=java.base/sun.nio.ch=ALL-UNNAMED
    --add-opens=java.base/java.lang.invoke=ALL-UNNAMED
    --add-opens=java.base/java.util=ALL-UNNAMED
    --add-opens=java.base/java.lang=ALL-UNNAMED
)

run_rya() {
    local log algo_props executor_opts args
    # Read INSIDE the executors (RyaJobs.ExecutorSideProps), so they must reach the executor JVMs as
    # well as the driver. RyaJobs checks that every executor sees the same values as the driver.
    algo_props=(
        -DOSORT_ALGO="$OSORT_ALGO"
        -DBITONIC_VERSION="${BITONIC_VERSION:-recursive}"
        -DOALLOC_SECURITY="${OALLOC_SECURITY:-lambda}"
        -DLAMBDA="${LAMBDA:-20}"
        -DBITONIC_BLOCK_KB="$BITONIC_BLOCK_KB"
        -DOCOMPACT_ALGO="$OCOMPACT_ALGO"
        -DOSHUFFLE_ALGO="$OSHUFFLE_ALGO"
        -DOHIST_METHOD="$OHIST_METHOD"
        -DMEMORY_MONITOR="${MEMORY_MONITOR:-false}"
    )
    # Executor JVM: the flags measured with Test_Gramine_SparkPi/tune-executor-memory.sh, identical in
    # every mode and every arm. -XX:ActiveProcessorCount=2: under Gramine the JVM sees all 160 host
    # CPUs and sizes its GC thread pools for them, which leaves no room for a 25g heap in a 32G
    # enclave. The heap itself is spark.executor.memory (25g) from spark-defaults.conf.
    executor_opts="-XX:ActiveProcessorCount=2 -XX:+UseG1GC -XX:MaxMetaspaceSize=512m"
    executor_opts+=" -XX:CompressedClassSpaceSize=512m -XX:ReservedCodeCacheSize=256m -XX:MaxDirectMemorySize=2g"
    executor_opts+=" ${ADD_OPENS[*]} -Dlog4j.configuration=file:$RYA_ROOT/spark-log4j.properties ${algo_props[*]}"

    args=(
        -cp "$SPARK_HOME/conf:$SPARK_HOME/jars/*"
        -Xms1g "-Xmx$DRIVER_MEM"
        # Explicit limits are required in an enclave: by default the JVM sizes them from the
        # host's RAM, which does not fit the ELRANGE. 8g direct memory as in the single-node runs,
        # for PageRank's large direct task results arriving at the driver.
        -XX:+UseG1GC -XX:MaxMetaspaceSize=512m -XX:CompressedClassSpaceSize=512m
        -XX:ReservedCodeCacheSize=256m -XX:MaxDirectMemorySize=8g
        "${ADD_OPENS[@]}"
        # Mutes the harmless "rm -rf" fallback traces (forks are disallowed in the enclave).
        "-Dlog4j.configuration=file:$RYA_DIR/spark-log4j.properties"
        # Under Gramine the JVM finds no locale and prints the progress marks as '?'.
        -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8
        "${algo_props[@]}"
        -DINPUT_DIRECTORY="$INPUT_DIRECTORY"
        -DINPUT_FILES="$1"
        -DKEY_COLUMN_NAMES="$2"
        -DREDUCER_JOBS="$3"
        -DNUM_WORKERS="$4"
        -DBATCH_SIZE="$BATCH_SIZE"
        -DNUM_UNIQUE_KEYS="$NUM_UNIQUE_KEYS"
        -DSAMPLING="${SAMPLING:-false}"
        -DHIST_PADDING="${HIST_PADDING:-false}"
        # Empty when SAMPLING="false" (not used); unset -> the default, as in RyaConfig.
        -DSAMPLING_METHOD="${SAMPLING_METHOD-ohist_without_oalign}"
        -DBETA="${BETA:-0.01}"
        -DGLOBAL_SEED="${GLOBAL_SEED:-42}"
        -DALPHA="$ALPHA"
        -DSPARK_COMPRESSION="$SPARK_COMPRESSION"
        -DSTORE_IN_CACHE="$STORE_IN_CACHE"
        -DCHECK_CORRECTNESS="$CHECK_CORRECTNESS"
        -DSAVE_RESULT="$SAVE_RESULT"
        -DREPETITIONS="$REPETITIONS"
        -DSLEEPING_TIME="$SLEEPING_TIME"
        -DDOC_ID_COLUMN_INDEX="$DOC_ID_COLUMN_INDEX"
        -DVALUE_COLUMN_INDEX="$VALUE_COLUMN_INDEX"
        -DVALUE_STRING="$VALUE_STRING"
        -DVALUE_STRING_WIDTH="$VALUE_STRING_WIDTH"
        -DMANUALLY_SET_SPARK_MEMORY="$MANUALLY_SET_SPARK_MEMORY"
        -DSPARK_MEMORY_FRACTION="$SPARK_MEMORY_FRACTION"
        -DSPARK_MEMORY_STORAGE_FRACTION="$SPARK_MEMORY_STORAGE_FRACTION"
        # SparkSubmit is invoked as a class, not through the spark-submit shell script: that
        # script forks java, and the enclave does not allow forks.
        org.apache.spark.deploy.SparkSubmit
        --master "spark://$MASTER_IP:7077"
        --class Rya.RyaJobsClusters
        --conf "spark.driver.host=$LOCAL_IP"
        --conf "spark.driver.bindAddress=$LOCAL_IP"
        --conf "spark.executorEnv.RYA_ENCLAVE_MODE=$EXECUTOR_MODE"
        --conf "spark.executor.extraJavaOptions=$executor_opts"
        "local:$JAR"
    )

    # result_plot/ and Reducer_Results/ are written by the driver, relative to this folder.
    mkdir -p Reducer_Results result_plot logs
    # One log per run, named after what it ran, e.g.
    #   logs/sgx_w32_yellow_tripdata_20152026_Rya_Input_2^27_shuffle+globalsort_0915-0310.log.txt
    local jobs_arr j jobs_tag=""
    IFS=',' read -r -a jobs_arr <<< "$3"
    (( ${#jobs_arr[@]} )) || jobs_arr=("")
    for j in "${jobs_arr[@]}"; do jobs_tag+="${jobs_tag:+,}${j:-shuffle}"; done
    log="logs/${EXEC_MODE}_w${4//,/+}_$(sed -e 's/\.csv//g' -e 's/,/+/g' <<< "$1")_${jobs_tag//,/+}_$(date +%m%d-%H%M).log.txt"
    echo "  driver log: $RYA_DIR/$log"

    # sgx: also prove from the workers' side that every executor is an enclave. verify-enclaves.sh
    # polls until the given number of executors per node exist, so it is only meaningful when this
    # run's first NUM_WORKERS uses every executor slot of the cluster (4 per node normally, fewer when
    # the Worker daemons were started with fewer instances); its report is appended to the log.
    local verify_pid="" verify_out="$log.verify" slots
    if [[ "$EXEC_MODE" == sgx && "$VERIFY_ENCLAVES" == true ]]; then
        slots="$(curl -s "http://$MASTER_IP:8080/json/" | python3 -c 'import json,sys; print(json.load(sys.stdin)["cores"])')"
        if (( ${4%%,*} == slots && slots % ${#WORKERS[@]} == 0 )); then
            # Invoked through bash on purpose: git stores this file as mode 100644, so a fresh
            # clone or checkout drops its exec bit and running it directly dies with
            # "Permission denied" at the very end of an otherwise good run.
            bash ../Test_Gramine_SparkPi/verify-enclaves.sh $(( slots / ${#WORKERS[@]} )) > "$verify_out" 2>&1 &
            verify_pid=$!
        else
            echo "  verify-enclaves skipped: NUM_WORKERS ${4%%,*} does not fill all $slots executor slots"
        fi
    fi
    # MALLOC_ARENA_MAX=4: the driver must stay inside its 128G enclave for the WHOLE run, across every
    # SparkContext. glibc gives each contending thread its own malloc arena, reserving 64 MB of address
    # space per arena, up to 8 x the 160 visible CPUs. Measured natively with the flags above, the
    # driver's virtual size grew from 104G to 127G in the first SparkContext and 139G in the second;
    # in SGX the second one died ("Failed to initialize secure pipe ... PAL_ERROR_NOMEM"). With 4
    # arenas it stays at 101G through both. Same for every mode, so the driver is identical in all.
    MALLOC_ARENA_MAX=4 "${DRIVER_CMD[@]}" "${args[@]}" 2>&1 | tee "$log"
    local rc="${PIPESTATUS[0]}"

    if [[ -n "$verify_pid" ]]; then
        # Still waiting means the driver ended before the executors of every node were seen
        # (e.g. it crashed while starting); stop it rather than let it wait out its timeout.
        kill -0 "$verify_pid" 2>/dev/null && { kill "$verify_pid"; echo "(stopped: the driver exited first)" >> "$verify_out"; }
        wait "$verify_pid" 2>/dev/null
        { echo -e "\n==================== verify-enclaves.sh ===================="; cat "$verify_out"; } | tee -a "$log"
        rm -f "$verify_out"
    fi
    echo "DRIVER EXIT CODE: $rc" | tee -a "$log"
    return "$rc"
}

# After a crashed driver the Master stops its executors, but their shuffle and
# spill files stay behind on the local disks.
clean_spark_local() {
    rm -rf /var/tmp/spark-local/*
    all_workers "rm -rf /var/tmp/spark-local/*"
}

# -----------------------------------------------------------------------------
# Bring the cluster back after a crashed attempt.
# $1 = the group's NUM_WORKERS, "32" or "8,16,32"; the largest value is what has to come back.
# -----------------------------------------------------------------------------
recover_cluster() {
    local want i state alive cores free
    want="$(tr ', ' '\n\n' <<< "${1:-0}" | grep -v '^$' | sort -n | tail -1)"
    [[ -n "$want" ]] || want=0

    # The driver's command line contains org.apache.spark.deploy.SparkSubmit in every mode: native
    # runs it as `java ... SparkSubmit ...`, direct and sgx as `gramine-* rya-driver ... SparkSubmit`.
    # The Master and Worker daemons are deploy.master.Master / deploy.worker.Worker, so they do not
    # match and are left to stop-all.sh below.
    echo "     [Recover] Killing the leftover driver and executors ..."
    pkill -9 -f '[S]parkSubmit' || true
    all_workers "pkill -9 -f '[C]oarseGrainedExecutorBackend'" || true
    sleep 5

    echo "     [Recover] Restarting the cluster so the Master forgets the dead executors ..."
    "$SPARK_HOME/sbin/stop-all.sh"  > /dev/null 2>&1
    sleep 5
    "$SPARK_HOME/sbin/start-all.sh" > /dev/null 2>&1

    # Poll rather than sleep a fixed amount: the daemons are back in a few seconds on a good day and
    # in half a minute on a bad one, and one fixed wait is wrong in both directions.
    for i in $(seq 30); do
        sleep 5
        state="$(curl -s "http://$MASTER_IP:8080/json/" \
            | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["aliveworkers"], d["cores"], d["cores"]-d["coresused"])' 2>/dev/null)"
        [[ -z "$state" ]] && continue
        read -r alive cores free <<< "$state"
        (( free >= want )) && break
    done

    echo "     [Recover] alive workers: ${alive:-?}  cores: ${cores:-?}  free: ${free:-?}  (need $want)"
    grep -h "authentication" "$SPARK_HOME"/logs/*Master*.out 2>/dev/null | tail -1
    if [[ -z "$free" ]] || (( free < want )); then
        echo "     [Recover] [!] The cluster did not come back with $want free cores. The next attempt"
        echo "     [Recover]     will probably fail too - check the Worker logs on the nodes."
    fi
}
