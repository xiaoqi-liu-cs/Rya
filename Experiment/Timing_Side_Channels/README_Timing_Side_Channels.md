# Timing Side Channels: Weave and Rya

## Goal and measurement
Use four Spark `local[4]` logical workers and `perkeymedian` to measure:
1. For a **fixed key universe** of 2^20, whether one chosen Weave worker statistic (max or median) for `HIST_CPU + ALLOC_CPU` changes as the key distribution changes, while the same Rya statistic stays stable.
2. Within one input, whether Weave's four `REDUCER_CPU` values differ as real records and dummies land on different workers, while Rya's remain similar.

| Setting | Current value |
|---|---|
| Data rows (header excluded) | 2^27 = 134,217,728 |
| Public key universe | 2^20 = 1,048,576 |
| Workers / reducers | 4 |
| Reducer job | `perkeymedian` |
| Alpha | 2.0 for both arms |
| CSV data format | two seven-digit integers, fixed row width 16 bytes |
| Hot key | key 0; exact percentage of data rows |

The default execution mode is `sgx`. Use `EXEC_MODE=native` on the initial command to run in native mode.

## Why the last distribution is 49%
At alpha 2.0, each reducer's nominal envelope is `2N/4 = 67,108,864` rows. Rya's OALLOC reserves `4 * ceil(6 * sqrt((n_r/4) * (3/4))) = 85,136` rows to keep each weaver-to-reducer pair inside its public quota. Its Next-Fit capacity is therefore **67,023,728**. A 50% hot key has exactly 67,108,864 rows, exceeding that capacity.

## Input generation
Run this from the data-generation directory:

```bash
cd ~/Rya/Python_Generate_Data
bash generate_data_timing_check_all.sh
```

The script writes eleven files named `{distribution}_2^27Rows_2^20Keys_2Cols.csv`: `random`, then `identical5%`, `10%`, `15%`, `20%`, `25%`, `30%`, `35%`, `40%`, `45%`, and `49%`.

## Six-stage execution order

Start from the Weave project directory:

```bash
cd ~/Rya/Experiment/Timing_Side_Channels/Baseline_Weave_Jobs_Timing
./run_baseline_Weave_Jobs_Timing.sh
```

The scripts continue through these six stages:

| Stage | Arm and script | Inputs |
|---:|---|---|
| 1 | Weave `run_baseline_Weave_Jobs_Timing.sh` | random, 30%, 49% |
| 2 | Rya `run_Rya_Jobs_Timing.sh` | random, 30%, 49% |
| 3 | Weave `run_baseline_Weave_Jobs_Timing2.sh` | 10%, 20%, 40% |
| 4 | Rya `run_Rya_Jobs_Timing2.sh` | 10%, 20%, 40% |
| 5 | Weave `run_baseline_Weave_Jobs_Timing3.sh` | 5%, 15%, 25%, 35%, 45% |
| 6 | Rya `run_Rya_Jobs_Timing3.sh` | 5%, 15%, 25%, 35%, 45% |

## Per-worker runtime diagnostics

Each arm writes its overall metrics to `result_plot/result.csv` and its worker breakdown to `result_plot/result_per_worker_runtime.csv`, with one row per phase and Spark partition. New runs no longer write `result_per_worker.csv`; existing copies of that historical file are left untouched. The full log still prints each reducer's real-record count in `[1b]` and the new runtime breakdown in `[1c]`.

The runtime CSV covers `HIST`/`OHIST`, `ALLOC`/`OALLOC`, and `REDUCER` for `perkeymedian`. Blank runtime cells mean the JVM does not support that counter or that reducer job has not been instrumented.

| Column | Meaning |
|---|---|
| `COMPUTE_WALL(s)` | The existing `CPU(s)`: elapsed phase time minus input pull and output build. It includes pauses and scheduling delays. |
| `THREAD_CPU_COMPUTE(s)` | Current task thread CPU time over the same phase, minus thread CPU used for input pull and output build. It excludes CPU used by GC threads. |
| `NONCPU_COMPUTE(s)` | `max(0, COMPUTE_WALL - THREAD_CPU_COMPUTE)`. This includes GC pauses, scheduling delays, and other waits. |
| `JVM_GC_WINDOW(s)` | Change in the JVM-wide GC collection-time counter during this partition's timed phase intervals. It includes input/output intervals. |

The four `local[4]` tasks share one JVM. A GC collection can appear in several workers' `JVM_GC_WINDOW(s)` values, so those values must not be summed across workers or subtracted from `NONCPU_COMPUTE(s)`. To compare key distributions, use `COMPUTE_WALL(s)` for the original timing question and inspect `THREAD_CPU_COMPUTE(s)`, `NONCPU_COMPUTE(s)`, and `JVM_GC_WINDOW(s)` to interpret outliers.

To summarize the per-worker protocol and reducer times after a run:

```bash
python3 summarize_timing.py \
  Baseline_Weave_Jobs_Timing/result_plot/result_per_worker_runtime.csv \
  Rya_Jobs_Timing/result_plot/result_per_worker_runtime.csv \
  --output timing_summary.csv
```
