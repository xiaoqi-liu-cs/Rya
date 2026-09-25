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
| Weave sampling / slack | `BETA=1`, `DELTA=0` (exact histogram for this run) |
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

The mapper routes row `i` to weaver `i mod 4`, then shuffles the order within each mapper chunk. It does not randomly choose a destination. In these generated inputs, the contiguous hot-key block is split across the four weavers within one row, and the other keys are generated randomly. Arbitrary input ordering need not have the same balance.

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

Each arm appends three files after every repetition (including warm-up): `result_plot/result.csv` for overall metrics, `result_plot/result_per_worker.csv` for the original worker breakdown, and `result_plot/result_per_worker_runtime.csv` for extra runtime diagnostics. The two worker files have one row per phase and Spark partition. The original worker CSV retains its old header so new runs can append to existing results. Failed group retries roll back rows appended to all three files before restarting.

At the start of stage 1 for each arm, existing copies of these three CSVs are moved into a timestamped `result_plot/archive_*` directory so an earlier partial run cannot mix with the new six-stage campaign. Stages 2 and 3 append to the new CSVs.

The original `result_per_worker.csv` includes `REALS_OWNED` and `CPU_SPREAD_MAXOVERMIN`. Its `CPU(s)` is the elapsed compute interval shown in `[1b]`, not OS thread CPU time. Use this column to compare worker timing in SGX. The runtime CSV adds GC and thread-CPU diagnostics; the log prints them in `[1c]`.

Fixed-length encoding runs before the four-weaver shuffle. Both implementations charge that encoding to the overall ALLOC/OALLOC `OUT` and `TOTAL`, but it has no individual weaver slot. The overall `OUT`/`TOTAL` values therefore need not equal the average of the worker rows. The extra encoding time cancels in `CPU = TOTAL - IN - OUT`, which is the metric used in this experiment.

The runtime CSV covers `HIST`/`OHIST`, `ALLOC`/`OALLOC`, and `REDUCER` for `perkeymedian`. Blank thread-CPU and non-CPU cells mean a trustworthy per-thread CPU clock was unavailable; blank cells can also occur for a reducer job that has not been instrumented.

| Column | Meaning |
|---|---|
| `COMPUTE_WALL(s)` | The existing `CPU(s)`: elapsed phase time minus input pull and output build. It includes pauses and scheduling delays. |
| `THREAD_CPU_COMPUTE(s)` | Current task thread CPU time over the same phase, minus thread CPU used for input pull and output build. It excludes CPU used by GC threads. |
| `NONCPU_COMPUTE(s)` | `max(0, COMPUTE_WALL - THREAD_CPU_COMPUTE)`. This includes GC pauses, scheduling delays, and other waits. |
| `JVM_GC_WINDOW(s)` | Change in the JVM-wide GC collection-time counter during this partition's timed phase intervals. It includes input/output intervals. |

In `sgx` and `direct` mode, the scripts pass their execution mode to the JVM and report `THREAD_CPU_COMPUTE(s)` and `NONCPU_COMPUTE(s)` as blank (`NA` in the console). Gramine 1.9 does not provide a distinct thread CPU clock: its [documented clock implementation](https://gramine.readthedocs.io/en/v1.9/devel/features.html#date-and-time) emulates all clocks using realtime. Native runs retain thread CPU diagnostics when the clock advances. Earlier SGX runs that printed `THREAD_CPU = 0` and `NONCPU = COMPUTE_WALL` used an invalid clock reading; treat those two fields as unavailable. Their `COMPUTE_WALL(s)` and `JVM_GC_WINDOW(s)` remain usable.

The four `local[4]` tasks share one JVM. A GC collection can appear in several workers' `JVM_GC_WINDOW(s)` values. GC pauses during compute may lengthen `COMPUTE_WALL(s)`, but the GC window is measured over the full phase and can also include input/output time. Do not sum GC windows across workers or subtract a GC window from `COMPUTE_WALL(s)` or `NONCPU_COMPUTE(s)` to infer per-worker CPU time. Compare key distributions using `COMPUTE_WALL(s)`. In SGX/direct runs, inspect `JVM_GC_WINDOW(s)` for GC-related outliers; native runs can also use `THREAD_CPU_COMPUTE(s)` and `NONCPU_COMPUTE(s)`.

The `JVM_GC_TIME(s)` value in `result.csv` and the `[4] Summed Spark Task GC` log line sum Spark task GC measurements. Shared JVM collections can contribute to multiple tasks, so this sum is not the elapsed time spent in GC by the process.

These measurements test observed timing. They do not establish constant-time execution of the Scala/JVM implementation: the current oblivious sort, compaction, and median-output code still contain data-dependent branches. Weave's dummy padding also uses random draws, so per-link output counts are not exactly fixed on every run.

To summarize the per-worker protocol and reducer times, including actual real-record counts, after a run:

```bash
python3 summarize_timing.py \
  Baseline_Weave_Jobs_Timing/result_plot/result_per_worker.csv \
  Rya_Jobs_Timing/result_plot/result_per_worker.csv \
  --output timing_summary.csv
```
