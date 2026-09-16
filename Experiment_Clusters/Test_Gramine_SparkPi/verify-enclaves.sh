#!/usr/bin/env bash
# =============================================================================
# Prove that the running Spark executors really are inside SGX enclaves.
#
#     ./verify-enclaves.sh [expected_per_node] [timeout_seconds]
#     ./verify-enclaves.sh              # 4 per node, wait up to 420s
#
# Run from the master WHILE an application is running, typically as
#
#     ./run-sparkpi.sh sgx & ./verify-enclaves.sh; wait
#
# No sleep needed: this polls until the expected executors appear. Executors
# exist only for the lifetime of an application, so the job still has to
# outlast the enclave creation - use a large partition count if it does not.
# =============================================================================

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
read_hosts() { sed -e 's/#.*//' -e 's/\r$//' -e '/^[[:space:]]*$/d' "$1"; }
mapfile -t WORKERS < <(read_hosts "$SCRIPT_DIR/../Clusters_Setup/workers.txt")

# The [C] bracket in the pgrep pattern below is load-bearing. pgrep -f matches
# full command lines, and the shell running this probe has the pattern in its
# own command line, as does pgrep itself - so a literal pattern reports two
# phantom "executors" that are never enclaved and make every check fail. The
# character class matches the same text without the pattern matching itself.
#
# List every process whose command line mentions CoarseGrainedExecutorBackend,
# with its start time and whether /dev/sgx_enclave is mapped into it. A plain
# JVM never maps that device.
#
# The per-process detail matters because two things otherwise look identical to
# a bare count: executors left over from a previous run, and executors whose
# enclave is still being created. A 32 GiB enclave takes around 160 s to build,
# so a check run too early reports processes that are alive but not yet mapped.
PROBE='
total=0; enclaved=0
for p in $(pgrep -f "[C]oarseGrainedExecutorBackend" 2>/dev/null); do
    total=$((total+1))
    comm=$(cat /proc/$p/comm 2>/dev/null)
    age=$(ps -o etimes= -p $p 2>/dev/null | tr -d " ")
    if grep -q "/dev/sgx_enclave" /proc/$p/maps 2>/dev/null; then
        enclaved=$((enclaved+1)); mark="ENCLAVE"
    else
        mark="plain  "
    fi
    echo "  pid=$p ${mark} comm=$comm age=${age}s"
done
echo "executors=$total in_enclave=$enclaved"
'

# Poll rather than sample once. Creating four 32 GiB enclaves takes minutes,
# and the nodes are seconds out of step with each other, so a single snapshot
# at a fixed sleep routinely catches one node with its enclaves up and the
# other with none - which looks exactly like a real failure and is not.
EXPECTED="${1:-4}"
TIMEOUT="${2:-6000}"

echo "waiting for $EXPECTED executors per node, up to ${TIMEOUT}s"
echo "(four 32 GiB enclaves take roughly 160-280s to create)"
echo

FAIL=0
for w in "${WORKERS[@]}"; do
    echo "--- $w ---"
    OUT=""; TOTAL=0
    DEADLINE=$(( $(date +%s) + TIMEOUT ))
    while true; do
        OUT=$(ssh -n "$w" "$PROBE" 2>/dev/null)
        TOTAL=$(echo "$OUT" | grep -oP 'executors=\K[0-9]+')
        TOTAL="${TOTAL:-0}"
        [[ "$TOTAL" -ge "$EXPECTED" ]] && break
        [[ $(date +%s) -ge $DEADLINE ]] && break
        sleep 10
    done

    echo "$OUT" | grep -E '^  pid=' || true
    ENCLAVED=$(echo "$OUT" | grep -oP 'in_enclave=\K[0-9]+')
    echo "  executors: ${TOTAL:-?}   in enclaves: ${ENCLAVED:-?}"

    if [[ "${TOTAL:-0}" -eq 0 ]]; then
        echo "  FAIL: no executors appeared within ${TIMEOUT}s."
        echo "        Is an application running? Executors exist only while one is."
        FAIL=1
    elif [[ "$ENCLAVED" -ne "$TOTAL" ]]; then
        echo "  FAIL: only $ENCLAVED of $TOTAL executors are enclaved. Check, in order:"
        echo "    - ages above: a process younger than ~160 s may still be building"
        echo "      its enclave. Re-check later rather than concluding anything."
        echo "    - widely differing ages mean leftovers from an earlier run are"
        echo "      being counted. pkill -f CoarseGrainedExecutorBackend and retry."
        echo "    - RYA_ENCLAVE_MODE in /opt/rya/enclave-env.sh, and that the"
        echo "      workers were restarted after it changed."
        FAIL=1
    else
        echo "  OK: all $TOTAL executors are inside enclaves."
    fi

    echo "  recent launches:"
    ssh -n "$w" "tail -3 /opt/rya/logs/enclave-launch.log 2>/dev/null || echo '(launcher never invoked)'" \
        | sed 's/^/    /'
done

echo
if [[ $FAIL -eq 0 ]]; then
    echo "All executors verified inside enclaves."
else
    echo "VERIFICATION FAILED - results from this run carry no TEE guarantee."
fi
exit $FAIL
