# Baseline NativeSpark - Reducer Jobs (Clusters)

## Overview
This repository contains the **Native Spark** implementation of our MapReduce jobs. Unlike communication-oblivious Weave, this baseline utilizes pure native Apache Spark Shuffling Strategy without any network access pattern protection, dummy record padding, or oblivious routing overhead.

## Stages
* **Step 1: Native Spark Shuffle (Mappers to Weavers):**
  Mappers distribute their input records directly to Reducer partitions over the network. This step dynamically applies different routing strategies based on the job type:
  - Uses Spark's Shuffling Strategy: `HashPartitioner` as default. Distributes data pseudo-randomly based on key hashes. It is lightning-fast but leaves data globally scrambled. Used for `histogram`, `invertedindex`, and `pagerank`.
  - Uses Spark's Shuffling Strategy: `RangePartitioner` when the reducer jobs need a  global sort. Used for `globalsort` and `median`. Because `HashPartitioner` scrambles data, a pure local sort is insufficient to achieve Global Sort. Spark must utilize `RangePartitioner`, which performs Reservoir Sampling to find boundaries, triggers a shuffle, and then applies a local quicksort to guarantee cross-cluster global ordering.
* **Step 4: Reducer-side Jobs:**
  Reducers receive the raw record batches from the network layer. Without needing to filter out any fake (DUMMY) records, each reducer directly executes the assigned analytic job and saves the results locally. Our implemented options: `histogram`, `globalsort`, `median`, `invertedindex`, and `pagerank`. These jobs are optimized for hardware-constrained TEEs and tested to work correctly. Readers are encouraged to write their own Reducer Jobs code for further use.

## How to Run (cross-node)
The driver runs on the master; every NativeSpark worker is one Spark executor with one core, 4 per worker node, 32 in total. Prerequisites: `Clusters_Setup` 00/01/02 on all nodes, `Test_Gramine_SparkPi/build.sh` on all nodes, and the cluster started with `$SPARK_HOME/sbin/start-all.sh`. It stays up across runs, modes and arms: all four arms (Rya, NativeSpark, Weave, Opaque) share the same cluster, the same executor enclave and the same configuration below, so their numbers are directly comparable.

1. **Execution Modes (`EXEC_MODE`)**
   Set `EXEC_MODE` in the run script: `"native"` (plain JVMs), `"direct"` (Gramine-direct) or `"sgx"` (Gramine-SGX). It applies to the driver **and** all executors; no worker restart is needed to switch.
2. **Memory**
   * Driver heap `spark.driver.memory` (96g, 128G driver enclave built by `Makefile` as `nativespark-driver.manifest`) and executor heap `spark.executor.memory` (25g, 32G executor enclave built by `Test_Gramine_SparkPi/build.sh`) come from `spark-defaults.conf`, written by `Clusters_Setup/01-setup-spark-scala.sh`.
   * `MANUALLY_SET_SPARK_MEMORY` lowers Spark's own storage/execution pools (`SPARK_MEMORY_FRACTION`); only useful when a run dies with `OutOfMemoryError` while Spark still believes it has memory.
   * `MEMORY_MONITOR="true"` prints `[5] MEMORY BREAKDOWN` at the end of every repetition: where each executor's memory went (Java heap, Spark's pools, Netty, the JVM's reservations and, in sgx, Gramine).
3. **Input data** must be under `/opt/rya/data/` on the master; the script copies it to the same path on every worker.
4. Other configurations with **Input, NUM_WORKERS (= reducers = executors, ≤ 32), no protocol parameters, Reducer Jobs ("histogram", "globalsort", "median", "invertedindex", "pagerank"), ...** are edited at the top of the run scripts. The shared launch steps live in `cmds_baseline_NativeSpark_Jobs_Clusters.sh`.

```bash
./run_baseline_NativeSpark_Jobs_Clusters.sh                  # one experiment
./run_baseline_NativeSpark_Jobs_Clusters_Loops.sh            # several groups of experiments with retries
```
Each run prints `[Executors] 32 registered, all in runtime '<mode>'` and fails if an executor runs in a different runtime than the driver or sees different executor-side settings. With `EXEC_MODE="sgx"` and `VERIFY_ENCLAVES="true"`, `../Test_Gramine_SparkPi/verify-enclaves.sh` runs alongside and its report is appended to the log. Driver output is saved under `logs/`, metrics in `result_plot/result.csv`; with `SAVE_RESULT="true"` every reducer writes its own file to `/opt/rya/results/Reducer_Results/` on its node.

## Environment
* **Java:** OpenJDK 17 (Required for JPMS `--add-opens` compatibility)
* **Scala:** 2.12.15 (the version Spark 3.2.2 is built with; Spark and Scala are `provided` by `$SPARK_HOME/jars`)
* **SBT:** 1.12.0
* **Apache Spark:** 3.2.2 (standalone cluster)
* **TEE:** Gramine SGX (Tested with native, direct and sgx modes)
