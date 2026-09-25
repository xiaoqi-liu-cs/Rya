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
Run this:
```bash
/Rya/Python_Generate_Data/generate_data_timing_check_all.sh
```
It writes all eleven inputs to with the `{distribution}_2^27Rows_2^20Keys_2Cols.csv` filenames. It generates `random`, then `identical5%`, `10%`, `15%`, `20%`, `25%`, `30%`, `35%`, `40%`, `45%`, and `49%`. 

## Six-stage execution order

Start from the Weave project directory. 
| Stage | Arm and script | Inputs |
|---:|---|---|
| 1 | Weave `run_baseline_Weave_Jobs_Timing.sh` | random, 30%, 49% |
| 2 | Rya `run_Rya_Jobs_Timing.sh` | random, 30%, 49% |
| 3 | Weave `run_baseline_Weave_Jobs_Timing2.sh` | 10%, 20%, 40% |
| 4 | Rya `run_Rya_Jobs_Timing2.sh` | 10%, 20%, 40% |
| 5 | Weave `run_baseline_Weave_Jobs_Timing3.sh` | 5%, 15%, 25%, 35%, 45% |
| 6 | Rya `run_Rya_Jobs_Timing3.sh` | 5%, 15%, 25%, 35%, 45% |

Check the order without reading inputs or starting a JVM:

```bash
cd /home/cc/Rya/Experiment/Timing_Side_Channels/Baseline_Weave_Jobs_Timing
TIMING_PLAN_ONLY=true ./run_baseline_Weave_Jobs_Timing.sh
```