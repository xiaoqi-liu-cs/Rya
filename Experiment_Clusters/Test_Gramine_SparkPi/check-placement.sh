#!/usr/bin/env bash
# =============================================================================
# Show which hosts actually executed the tasks of a Spark run.
#
#     ./check-placement.sh run-sgx.log      # read a driver log (default source)
#     ./check-placement.sh                  # most recent run-*.log
#
# Reads the driver's own "Finished task ... on <host> (executor N)" lines.
# =============================================================================

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

LOG="${1:-}"
if [[ -z "$LOG" ]]; then
    LOG=$(ls -t run-*.log 2>/dev/null | head -1)
    [[ -n "$LOG" ]] || { echo "no run-*.log found; pass one explicitly" >&2; exit 1; }
fi
[[ -f "$LOG" ]] || { echo "$LOG not found" >&2; exit 1; }

echo "log      : $LOG"
grep -m1 -E "^Pi is" "$LOG" || true
grep -m1 -E "^real" "$LOG" || true
JOBTIME=$(grep -oP 'Job 0 finished:.*took \K[0-9.]+' "$LOG" | head -1)
[[ -n "$JOBTIME" ]] && echo "job time : ${JOBTIME} s"

TOTAL=$(grep -c 'Finished task' "$LOG")
echo "tasks    : $TOTAL"
echo

if [[ "$TOTAL" -eq 0 ]]; then
    echo "No task-completion lines in this log. Either the job never ran, or the"
    echo "driver's log level hides them. Look for the first error instead:"
    grep -m5 -nE "ERROR|Exception|error:" "$LOG" | sed 's/^/  /'
    exit 1
fi

echo "tasks per host:"
grep -oP 'Finished task.* on \K[0-9.]+' "$LOG" | sort | uniq -c | sed 's/^/ /'
echo
echo "tasks per executor:"
grep -oP 'Finished task.* on \K[0-9.]+ \(executor [0-9]+\)' "$LOG" \
    | sort | uniq -c | sort -k3 | sed 's/^/ /'
echo

HOSTS=$(grep -oP 'Finished task.* on \K[0-9.]+' "$LOG" | sort -u | wc -l)
if [[ "$HOSTS" -le 1 ]]; then
    echo "WARNING: all $TOTAL tasks ran on a single host. Not a distributed run."
    exit 1
fi
echo "OK: work was spread across $HOSTS hosts."
