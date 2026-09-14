#!/usr/bin/env bash
# =============================================================================
# Run the Echo throughput test over every link that matters, in one mode.
#
#     ./run-matrix.sh <mode> [megabytes] [reps] [links]
#
#     ./run-matrix.sh native 2048 3
#     ./run-matrix.sh direct 2048 3
#     ./run-matrix.sh sgx    2048 3
#     ./run-matrix.sh sgx    2048 0 ring     # every node, one run per link
#
# Each link gets one discarded warmup pass plus <reps> measured passes; take
# the median. Do not report a single 64 MB transfer: at 25 GbE that is about
# 20 ms, and TCP slow start and JIT warmup dominate it so thoroughly that
# gramine-direct can appear faster than native, which is impossible.
#
# Shrinking the transfer does not make the matrix noticeably faster either: most
# of every run is enclave creation and JVM startup on both ends, and 2048 MB
# crosses 25 GbE in under a second. What sets the running time is the number of
# links and reps. reps=0 leaves only the warmup pass - one run per link - which
# is enough to check that every enclave can listen, connect and receive, but
# not a throughput figure.
#
# [links] selects which links to run:
#   core  (default) master <-> worker-1 and worker-1 <-> worker-2. The four
#         links behind the throughput comparison. The nodes are the same
#         hardware on the same switch, so these represent the rest.
#   ring  a ring through the master and every worker, once in each direction:
#         2*N links for N nodes. Every node sends and receives, over both
#         master<->worker and worker<->worker links.
#   all   every ordered pair of nodes: N*(N-1) links, 72 for 9 nodes.
#
# Run from the master. Reads master.txt / workers.txt from ../Clusters_Setup.
#
# Why a matrix and not a single link: Rya's shuffle is weaver-to-reducer
# all-to-all, so most traffic moves BETWEEN workers, not between the master and
# a worker. A star-shaped measurement would miss the links that carry the bulk
# of the data. The worker-to-worker rows are the important ones.
#
# Each row starts the server on the destination, detached from the ssh session
# (setsid + all three fds redirected, otherwise ssh waits for accept() forever),
# then runs the client on the source. No sleep is needed: the client retries.
# =============================================================================

set -uo pipefail   # no -e: one failing link must not abort the whole matrix

MODE="${1:-sgx}"
SIZE_MB="${2:-2048}"
# Repetitions per link, matching the median-of-N methodology run_Rya_Jobs.sh
# already uses. One transfer is not a measurement: at 25 GbE even 2 GB takes
# under a second, and TCP slow start plus JIT warmup are a real fraction of it.
REPS="${3:-3}"
LINKS="${4:-core}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REMOTE_DIR="$SCRIPT_DIR"
CONF_DIR="$SCRIPT_DIR/../Clusters_Setup"

read_hosts() { sed -e 's/#.*//' -e 's/\r$//' -e '/^[[:space:]]*$/d' "$1"; }

MASTER="$(read_hosts "$CONF_DIR/master.txt" | head -1)"
mapfile -t WORKERS < <(read_hosts "$CONF_DIR/workers.txt")
LOCAL_IP="$(ip -4 route get "$MASTER" | grep -oP 'src \K\S+' | head -1)"

ALL=("$MASTER" "${WORKERS[@]}")

# The links to run, as parallel source/destination lists.
SRCS=(); DSTS=()
add_link() { SRCS+=("$1"); DSTS+=("$2"); }

case "$LINKS" in
    core)
        # master  -> worker    driver shipping data to an executor
        # worker  -> master    executor returning results (collect)
        # worker  -> worker    the shuffle path, where most Rya traffic goes
        add_link "$MASTER"       "${WORKERS[0]}"
        add_link "${WORKERS[0]}" "$MASTER"
        if [[ ${#WORKERS[@]} -ge 2 ]]; then
            add_link "${WORKERS[0]}" "${WORKERS[1]}"
            add_link "${WORKERS[1]}" "${WORKERS[0]}"
        fi
        ;;
    ring)
        N=${#ALL[@]}
        for ((i = 0; i < N; i++)); do add_link "${ALL[i]}" "${ALL[(i + 1) % N]}"; done
        for ((i = 0; i < N; i++)); do add_link "${ALL[(i + 1) % N]}" "${ALL[i]}"; done
        ;;
    all)
        for s in "${ALL[@]}"; do
            for d in "${ALL[@]}"; do
                [[ "$s" != "$d" ]] && add_link "$s" "$d"
            done
        done
        ;;
    *)
        echo "unknown link set: $LINKS (expected core, ring or all)" >&2
        exit 1
        ;;
esac

echo "=============================================================="
echo " Echo matrix | mode=$MODE | size=${SIZE_MB} MB | reps=$REPS (+1 warmup)"
echo " master  : $MASTER"
echo " workers : ${WORKERS[*]}"
echo " links   : $LINKS - ${#SRCS[@]} links, $(( ${#SRCS[@]} * (REPS + 1) )) runs"
echo "=============================================================="

# Kill any leftover servers. The [E] bracket keeps the pattern from matching
# the very shell that is running pkill, which would kill it before it finishes.
for n in "${ALL[@]}"; do
    ssh -n "$n" "pkill -f '[E]cho server' 2>/dev/null || true"
done

# Runs that did not end with the server receiving data. Collected so a failure
# on one of dozens of links is reported at the end instead of scrolling past.
FAILED=()

# One server-start / client-run / read-log cycle. The server exits after a
# single transfer, so each repetition needs its own server.
run_once() {
    local src="$1" dst="$2" label="$3"
    local log="srv-${MODE}-${dst//./_}.log"

    # Delete the previous log BEFORE starting. Without this, a server that
    # fails to start leaves the old file in place and the report below shows
    # stale results from an earlier run - which reads exactly like a server
    # that started and then timed out.
    #
    # The detachment needs all of: setsid (new session), all three fds
    # redirected, a subshell around the background job, and a short sleep so
    # setsid takes effect before the remote shell exits. Dropping any one of
    # them either hangs ssh or lets the job die with its parent.
    ssh -n "$dst" "cd $REMOTE_DIR && rm -f $log && (setsid ./run.sh server $dst $MODE $SIZE_MB </dev/null >$log 2>&1 &) && sleep 1"

    # Poll for the listening socket rather than guessing with a fixed sleep.
    # Enclave creation plus JVM startup ranges from about a second to tens of
    # seconds, so any constant is either too short or wasteful. This also makes
    # the failure mode unambiguous: if the port never opens, the server is at
    # fault, not the client.
    local ready=0 i
    for ((i = 0; i < 60; i++)); do
        if ssh -n "$dst" "ss -ltn 2>/dev/null | grep -q ':9999'"; then ready=1; break; fi
        sleep 2
    done

    if [[ $ready -eq 0 ]]; then
        echo "  $label SERVER NEVER LISTENED on $dst. Its log:"
        ssh -n "$dst" "cat $REMOTE_DIR/$log 2>/dev/null || echo '(log file was never created)'" | sed 's/^/    /'
        FAILED+=("$src -> $dst  $label  (server never listened)")
        return
    fi

    # Client on the source. Runs locally when the source is this node.
    if [[ "$src" == "$LOCAL_IP" ]]; then
        (cd "$SCRIPT_DIR" && ./run.sh client "$dst" "$MODE" "$SIZE_MB") >/dev/null 2>&1 || true
    else
        ssh -n "$src" "cd $REMOTE_DIR && ./run.sh client $dst $MODE $SIZE_MB" >/dev/null 2>&1 || true
    fi

    # The server's line carries the throughput; the client only reports how
    # long its writes took, which is buffer behaviour rather than link speed.
    sleep 2
    local out
    out=$(ssh -n "$dst" "cat $REMOTE_DIR/$log 2>/dev/null" | grep -E "received|no client|Exception" | head -1)
    echo "  $label ${out:-(no server output)}"
    [[ "$out" == *received* ]] || FAILED+=("$src -> $dst  $label")
}

run_link() {
    local src="$1" dst="$2"

    echo
    echo "--- $src  ->  $dst ---"

    # A discarded warmup pass. The first transfer over a fresh connection pays
    # TCP slow start and JIT compilation, and on an untouched enclave it also
    # pays first-touch EPC faults. Including it would understate throughput.
    run_once "$src" "$dst" "warmup(discard)"

    local r
    for ((r = 1; r <= REPS; r++)); do
        run_once "$src" "$dst" "rep $r/$REPS"
    done
}

for ((k = 0; k < ${#SRCS[@]}; k++)); do
    run_link "${SRCS[k]}" "${DSTS[k]}"
done

echo
echo "=============================================================="
echo " matrix done: mode=$MODE size=${SIZE_MB}MB reps=$REPS links=$LINKS (${#SRCS[@]})"
echo " elapsed    : $((SECONDS / 60)) min $((SECONDS % 60)) s"
if [[ ${#FAILED[@]} -eq 0 ]]; then
    echo " failures   : none - every run received data"
else
    echo " failures   : ${#FAILED[@]}"
    printf '   %s\n' "${FAILED[@]}"
fi
echo " Take the median of the reps per link; discard the warmup line."
echo "=============================================================="
