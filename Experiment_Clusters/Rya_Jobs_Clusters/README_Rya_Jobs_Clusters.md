# Rya-Spark Integration

This repository integrates of the **Rya** protocol with Apache Spark. It provides a highly scalable, oblivious data processing pipeline designed to securely shuffle and distribute data from Mappers to Reducers within a distributed environment and Trusted Execution Environments (like Gramine SGX).

## Stages
* **Step 1: Uniformly Distribution (Mappers to Weavers):**
  Mappers randomly distribute their input records to independent "Weaver" partitions. We utilize Spark's `mapPartitions` to localize data processing. Each partition acts as an independent "Weaver."
* **Step 2: Rya OHIST (Oblivious Histogram Creation):**
  Executed locally on each Weaver. Each Weaver computes a local histogram of key frequencies using `OHIST`. Then, using Spark's `treeAggregate` and `broadcast` to efficiently securely share the local histograms and build a global histogram across the cluster.
* **Step 3: Rya OALLOC (Oblivious Balanced Allocation):**
  Executed locally on each Weaver. Based on the global histogram, each Weave uses a Best-Fit strategy to assign real key-value pairs to Reducers, and then execute `OALLOC`. After that, each Weaver use Spark's `partitionBy(new HashPartitioner(config.numReducers))` to physically send the data obtained from OALLOC from Weavers directly to the Reducers.
* **Step 4: Reducer-side Jobs:**
  Reducers receive the record batches from Weavers, decrypt them, and discard the fake records (DUMMY). Then each reducer will execute the Reducer Jobs and saving the results locally. Our implemented options: `histogram`, `globalsort`, `median`, `invertedindex`, and `pagerank`. Notice that since our main contribution is not Reducer-side Jobs, we are not 100% sure that all the codes are optimized. It's just give you a sense of how Rya + Spark works.

## How to Run (cross-node)
The driver runs on the master; every Rya worker (one weaver + one reducer) is one Spark executor with one core, 4 per worker node, 32 in total. Prerequisites: `Clusters_Setup` 00/01/02 on all nodes, `Test_Gramine_SparkPi/build.sh` on all nodes, and the cluster started with `$SPARK_HOME/sbin/start-all.sh`. It stays up across runs, modes and arms: all four arms (Rya, NativeSpark, Weave, Opaque) share the same cluster, the same executor enclave and the same configuration below, so their numbers are directly comparable.

1. **Execution Modes (`EXEC_MODE`)**
   Set `EXEC_MODE` in the run script: `"native"` (plain JVMs), `"direct"` (Gramine-direct) or `"sgx"` (Gramine-SGX). It applies to the driver **and** all executors; no worker restart is needed to switch.
2. **Memory**
   * Driver heap `spark.driver.memory` (96g, 128G driver enclave built by `Makefile` as `rya-driver.manifest`) and executor heap `spark.executor.memory` (25g, 32G executor enclave built by `Test_Gramine_SparkPi/build.sh`) come from `spark-defaults.conf`, written by `Clusters_Setup/01-setup-spark-scala.sh`.
   * `MANUALLY_SET_SPARK_MEMORY` lowers Spark's own storage/execution pools (`SPARK_MEMORY_FRACTION`); only useful when a run dies with `OutOfMemoryError` while Spark still believes it has memory.
   * `MEMORY_MONITOR="true"` prints `[5] MEMORY BREAKDOWN` at the end of every repetition: where each executor's memory went (Java heap, Spark's pools, Netty, the JVM's reservations and, in sgx, Gramine).
3. **Input data** must be under `/opt/rya/data/` on the master; the script copies it to the same path on every worker.
4. Other configurations with **Input, NUM_WORKERS (= weavers = reducers = executors, ≤ 32), Algorithms (OSORT, OCompact, OShuffle, OHIST), Rya Parameters (BATCH_SIZE, ALPHA), Reducer Jobs ("histogram", "globalsort", "median", "invertedindex", "pagerank"), ...** are edited at the top of the run scripts. The shared launch steps live in `cmds_Rya_Jobs_Clusters.sh`.

```bash
./run_Rya_Jobs_Clusters.sh                  # one experiment
./run_Rya_Jobs_Clusters_Loops.sh            # several groups of experiments with retries
./run_Rya_Jobs_Clusters_Scaling.sh          # 8 / 16 / 32 workers (1 / 2 / 4 executors per node)
```
Each run prints `[Executors] 32 registered, all in runtime '<mode>'` and fails if an executor runs in a different runtime than the driver or sees different executor-side settings. With `EXEC_MODE="sgx"` and `VERIFY_ENCLAVES="true"`, `../Test_Gramine_SparkPi/verify-enclaves.sh` runs alongside and its report is appended to the log. Driver output is saved under `logs/`, metrics in `result_plot/result.csv`; with `SAVE_RESULT="true"` every reducer writes its own file to `/opt/rya/results/Reducer_Results/` on its node.

## Environment
* **Java:** OpenJDK 17 (Required for JPMS `--add-opens` compatibility)
* **Scala:** 2.12.15 (the version Spark 3.2.2 is built with; Spark and Scala are `provided` by `$SPARK_HOME/jars`)
* **SBT:** 1.12.0
* **Apache Spark:** 3.2.2 (standalone cluster)
* **TEE:** Gramine SGX (Tested with native, direct and sgx modes)
