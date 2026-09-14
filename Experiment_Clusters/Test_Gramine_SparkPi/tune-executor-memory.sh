#!/usr/bin/env bash
# =============================================================================
# Find the largest executor heap that fits, with the real number of concurrent
# enclaves.
#
#     ./tune-executor-memory.sh                  # 4 concurrent, 4..14 GiB
#     ./tune-executor-memory.sh 4 8 10 12 14 16  # concurrency, then heaps
#
# Run ON A WORKER NODE. It uses /opt/rya/manifests/executor, the same manifest
# the Worker daemon will launch, so the answer applies directly.
#
# Two things make this different from a naive `java -Xmx<n>g -version`:
#
#   -XX:+AlwaysPreTouch with -Xms equal to -Xmx forces the JVM to write to
#   every heap page at startup. Without it the JVM merely reserves address
#   space and a heap far too large for the enclave still "starts" fine, only
#   to die later under load.
#
#   Concurrency matters more than the single-enclave limit. Four executors run
#   at once on a worker, and without EDMM each one commits its whole ELRANGE to
#   EPC at creation, so they compete for the same ~127 GiB.
#
# Read the output for two things:
#
#   started  must be N/N. The failure is abrupt, not gradual - a heap that does
#            not fit fails outright (0/N) rather than degrading, because the
#            JVM cannot reserve its heap inside the ELRANGE at all.
#
#   elapsed  should stay roughly level across heap sizes at a fixed enclave
#            size. Most of it is enclave creation, which depends on
#            enclave_size and not on the heap, so a sharp rise means EPC is
#            oversubscribed and the driver has started paging.
#
# Ignore the s/GiB column as a health signal: elapsed is dominated by a fixed
# per-enclave cost, so it falls as the heap grows whether or not anything is
# wrong. It is there only to make the fixed cost visible.
# =============================================================================

set -uo pipefail

CONCURRENCY="${1:-4}"
shift 2>/dev/null || true
HEAPS=("${@:-4 6 8 10 12 14}")
[[ $# -gt 0 ]] && HEAPS=("$@")

MANIFEST="${RYA_MANIFEST_DIR:-/opt/rya/manifests}/executor"
[[ -f "${MANIFEST}.manifest.sgx" ]] || {
    echo "ERROR: ${MANIFEST}.manifest.sgx not found." >&2
    echo "       Run ./build.sh on this node first (it must be a worker)." >&2
    exit 1
}

ENCLAVE_SIZE=$(grep -E 'enclave_size' "${MANIFEST}.manifest" | head -1 \
                 | sed 's/.*=//' | tr -d '" ' )
ENCLAVE_SIZE="${ENCLAVE_SIZE:-unknown}"
echo "=============================================================="
echo " executor heap sweep on $(hostname)"
echo " enclave_size : $ENCLAVE_SIZE   concurrency: $CONCURRENCY"
echo " EPC in use   : $CONCURRENCY x $ENCLAVE_SIZE committed at creation"
echo "=============================================================="
echo

printf "%-8s %-10s %-12s %-10s\n" "heap" "started" "elapsed" "s/GiB"

for h in "${HEAPS[@]}"; do
    pids=(); ok=0
    t0=$(date +%s.%N)

    for ((i = 0; i < CONCURRENCY; i++)); do
        # Same executor flags as spark.executor.extraJavaOptions in
        # run-sparkpi.sh. ActiveProcessorCount changes the answer: without it
        # the JVM sizes its GC thread pools for all 160 host CPUs, and with
        # 4 x 32G enclaves on JDK 17 the ceiling drops from 29g to 22g.
        gramine-sgx "$MANIFEST" \
            -XX:ActiveProcessorCount=2 \
            -Xms"${h}"g -Xmx"${h}"g -XX:+AlwaysPreTouch \
            -XX:MaxMetaspaceSize=512m \
            -XX:CompressedClassSpaceSize=512m \
            -XX:ReservedCodeCacheSize=256m \
            -XX:MaxDirectMemorySize=2g \
            -version >/dev/null 2>&1 &
        pids+=($!)
    done

    for p in "${pids[@]}"; do wait "$p" && ok=$((ok + 1)); done

    t1=$(date +%s.%N)
    elapsed=$(echo "$t1 - $t0" | bc)
    per_gib=$(echo "scale=2; $elapsed / $h" | bc)

    if [[ $ok -eq $CONCURRENCY ]]; then
        printf "%-8s %-10s %-12s %-10s\n" "${h}g" "$ok/$CONCURRENCY" \
               "$(printf '%.1f' "$elapsed")s" "$per_gib"
    else
        printf "%-8s %-10s %-12s %-10s  <- FAILED, stop here\n" "${h}g" \
               "$ok/$CONCURRENCY" "$(printf '%.1f' "$elapsed")s" "$per_gib"
        break
    fi
done

echo
echo "Pick the largest heap that started $CONCURRENCY/$CONCURRENCY without elapsed rising"
echo "sharply, then back off one step for headroom - this test only pre-touches"
echo "the heap, while a real job also allocates off-heap buffers and metaspace."
echo
echo "Set EXECUTOR_MEM in Clusters_Setup/01-setup-spark-scala.sh to that value and"
echo "redeploy on every node, so every arm of the comparison shares it."
