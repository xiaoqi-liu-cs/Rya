# Single-Node Clusters Timing

This directory contains the Rya and Weave single-node Spark Standalone timing experiments. The Spark Master and driver run natively on one machine. Four one-core Spark Workers each launch a separate executor JVM. In `sgx` mode, the four executors enter four separate SGX enclaves. The desktop `TEST.sh` scripts run one CSV in `native` mode. This is a timing study, not an end-to-end SGX deployment: the driver handles protocol metadata outside an enclave.

## Layout

- `Rya_Jobs_Single_Node_Clusters_Timing/`: Rya Scala source, build files, arm launcher, and editable `TEST.sh`.
- `Baseline_Weave_Jobs_Single_Node_Clusters_Timing/`: Weave Scala source, build files, arm launcher, and editable `TEST.sh`.
- `Clusters_Setup/`: local Master/Worker lifecycle, common arm runner, executor wrapper, and SGX manifest.
- `run_Clusters_Timing.sh`: the group chain (Rya G1-G3 by default; `TIMING_ARMS="weave rya"` for the six-group chain).

## Experiment design

Hold the row count, key universe, and four-worker layout fixed while changing the key distribution.

1. **Across distributions:** choose one worker statistic consistently, such as the maximum or median Protocol compute-wall time among the four workers. Compare Weave HIST+ALLOC against Rya OHIST+OALLOC. The hypothesis is that Rya remains approximately stable while Weave can vary with key population and its hashmap work.
2. **Within one distribution:** compare the four workers' `perkeymedian` Reducer compute-wall times. Balanced allocation sends each key to one reducer. In Weave, workers handling uniform data, a popular key, or dummy data may take different amounts of time; Rya's oblivious reducer is expected to be more even.

The server campaign uses `2^27` rows, `2^20` keys, `alpha=2.0`, four one-core workers, and `perkeymedian`. Weave uses `beta=1` and `delta=0`. The most skewed file is `identical49%`, leaving room below the `N/2` capacity for extra occurrences of the popular key in the remaining random rows.

| Group | Distributions |
| --- | --- |
| 1 | random, identical30%, identical49% |
| 2 | identical10%, identical20%, identical40% |
| 3 | identical5%, identical15%, identical25%, identical35%, identical45% |

By default the chain runs Rya only: Rya G1 → Rya G2 → Rya G3. `TIMING_ARMS="weave rya"` runs the original order Weave G1 → Rya G1 → Weave G2 → Rya G2 → Weave G3 → Rya G3.

## Input data and dependencies

Input files must use the fixed-width Timing CSV format: header `column0,column1`, total size `16 × (row count + 1)` bytes, and names such as `identical30%_2^27Rows_2^20Keys_2Cols.csv`.

Use `Python_Generate_Data/generate_data_timing_check.sh` to generate simulated data for the test, the data will be stored at `Python_Generate_Data/data_benchmark/`.

The SGX manifest mounts this directory into each executor enclave. The manifest's allowed-file policy is intended only for this timing diagnostic.

Java 17, Spark 3.2.2, Scala/sbt are required. SGX runs also need Gramine and access to `/dev/sgx_enclave`. `SPARK_HOME` defaults to `/opt/spark`. The arm runner uses `SBT_BIN` if set, otherwise `/opt/sbt/bin/sbt` or an `sbt` executable on `PATH`. It builds an assembly JAR on demand when the JAR is missing or older than its Scala sources.

## Run the chain

From this `Timing_Side_Channels` directory:

```bash
./run_Clusters_Timing.sh sgx 27 20 6                          # Rya G1 -> Rya G2 -> Rya G3
TIMING_ARMS="weave rya" ./run_Clusters_Timing.sh sgx 27 20 6  # the six-group chain with Weave
```

Rya runs the paper's OALLOC (Alg. 5: dummies keyed by LastKey, OSORT of reals and dummies, partitions by key range) with the settings of the `[Configure Rya]` part of `run_Clusters_Timing.sh`: `BITONIC_VERSION="recursive"`, `OALLOC_SECURITY="lambda"` (every weaver sends `C(lambda)` pairs to every reducer, Thm. 5.4) and `LAMBDA="20"`; Step 1 sends every pair to the weaver an independent w-sided die picks (paper Sec. 5, Phase 1). `Clusters_Setup/run_timing_arm.sh` passes the three settings to the driver and to every executor, and they can also be set in the environment, e.g. `LAMBDA=40 ./run_Clusters_Timing.sh sgx 27 20 6`. `result.csv` records them after `OSORT_ALGO`.

The defaults are a 25 GiB executor heap and a 32 GiB enclave per executor; override them with `TIMING_EXECUTOR_HEAP` and `TIMING_ENCLAVE_SIZE`. The Master and driver remain native.

To resume from a group, pass its name as the fifth argument:

```bash
./run_Clusters_Timing.sh sgx 27 20 6 rya1
```

Valid starting points are the groups of the chain: `rya1`, `rya2`, `rya3` (and `weave1`, `weave2`, `weave3` with `TIMING_ARMS="weave rya"`). Use `Ctrl+C` to end a chain; `Ctrl+Z` merely suspends the shell, Master, Workers, and executors while leaving resources occupied.

## One-file native tests

Each project has a `TEST.sh` with the same **configuration section → numbered execution steps** layout. These tests start one local Master and four separate one-core Workers, run exactly one CSV, and stop the cluster on exit.

Edit `INPUT_DIRECTORY`, `INPUT_FILES`, and `REPETITIONS` at the top of either TEST, or pass a file path and repetitions on the command line:

```bash
./Rya_Jobs_Single_Node_Clusters_Timing/TEST.sh /mnt/c/Users/lenovo/Desktop/VM_Shared_Data/New-Rya/Python_Generate_Data/data_benchmark/random_2^20Rows_2^14Keys_2Cols.csv 1
./Baseline_Weave_Jobs_Single_Node_Clusters_Timing/TEST.sh /mnt/c/Users/lenovo/Desktop/VM_Shared_Data/New-Rya/Python_Generate_Data/data_benchmark/random_2^20Rows_2^14Keys_2Cols.csv 1
```

Both TEST scripts default to a 2 GiB heap per executor and a 2 GiB driver heap; adjust `TIMING_EXECUTOR_HEAP` and `TIMING_DRIVER_HEAP` if needed. Recommend to use larger simulated dataset as input to avoid the noise.


## Results and timing interpretation

Each arm invocation creates a unique `runs/<arm>_<group-or-distribution>_<mode>_XXXXXXXX/` directory within its project. It contains `run.log.txt` and `result_plot/result.csv`, `result_per_worker.csv`, and `result_per_worker_runtime.csv`. Chain logs are saved under `Clusters_Setup/runtime/logs/chain_*.log.txt`.

The reported `CPU` column is **compute wall time** after the recorded shuffle-in and build-out windows are removed. It is not hardware thread CPU time. In SGX, `THREAD_CPU` may be `NA`. `GC_WINDOW` is the executor JVM's collection time observed during the phase; it is already included in compute wall time and must not simply be subtracted to claim a true CPU measurement.
