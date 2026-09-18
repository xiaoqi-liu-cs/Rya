# Baseline Weave - Reducer Jobs (Clusters)

## Disclaimer Regarding the Original Weave Authors' Code
The original Weave authors' open-source code can be found here: https://github.com/yale-nova/weave/tree/main.
However, because the authors' uploaded GitHub code lacks the ReducerJob component, and our emails to them went unanswered, **we strictly followed the algorithmic requirements outlined in the Weave paper and, drawing inspiration from their uploaded code, wrote our own Weave core logic and complete ReducerJobs. We also tested the code with SGX.**
If you are able to successfully run the original authors' code, please refer to their repository as the standard.

## Stages
* **Step 1: Random-shuffle (Mappers to Weavers):**
  Mappers randomly distribute their input records to independent "Weaver" partitions.
* **Step 2: WEAVE Histogram:**
  Executed locally on each Weaver. Each Weaver computes a local histogram of key frequencies using a $\beta$ (Beta) sampling rate. Then, using Spark's `treeAggregate` and `broadcast` to efficiently securely share the local histograms and build a global histogram across the cluster.
* **Step 3: WEAVE Balanced Allocation:**
  Executed locally on each Weaver. Based on the global histogram, Weavers use a Best-Fit strategy to assign real key-value pairs to Reducers. Next, dummy records are injected via Bernoulli trials to ensure that the data traffic from each Weaver to any Reducer meets a fixed quota.
* **Step 4: Reducer-side Jobs:**
  Reducers receive the record batches from Weavers, decrypt them, and discard the fake records (DUMMY). Then each reducer will execute the Reducer Jobs and saving the results locally. Our implemented options: `histogram`, `globalsort`, `median`, `invertedindex`, and `pagerank`. These jobs are optimized for hardware-constrained TEEs and tested to work correctly. Readers are encouraged to write their own Reducer Jobs code for further use.

## Weave Core Security Parameters
In `run_baseline_Weave_Jobs_Clusters.sh` and `WeaveConfig.scala`, there are three critical Weave parameters used to balance security and performance:
* **`ALPHA` ($\alpha$) - Load Capacity Multiplier:**
  Determines the fixed target record count (quota capacity `kv_tot`) assigned to each Reducer.
* **`BETA` ($\beta$) - Histogram Sampling Rate:**
  Weavers do not count the frequency of all records; instead, they perform a coin flip (Bernoulli trial) for each received record, including it in the local histogram with a probability of $\beta$.
* **`DELTA` ($\delta$) - Noise Compensation Factor (Sampling Variance Compensation):**
  Because we use $\beta$ sampling to estimate the global histogram, the estimates inherently have statistical variance, which could lead to slightly distinguishable fluctuations in final traffic volumes. Based on the Chernoff bound, Weave introduces $\delta$ as additional noise redundancy during the Balanced-shuffle phase.

## How to Run (cross-node)
The driver runs on the master; every Weave worker is one Spark executor with one core, 4 per worker node, 32 in total. Prerequisites: `Clusters_Setup` 00/01/02 on all nodes, `Test_Gramine_SparkPi/build.sh` on all nodes, and the cluster started with `$SPARK_HOME/sbin/start-all.sh`. It stays up across runs, modes and arms: all four arms (Rya, NativeSpark, Weave, Opaque) share the same cluster, the same executor enclave and the same configuration below, so their numbers are directly comparable.

1. **Execution Modes (`EXEC_MODE`)**
   Set `EXEC_MODE` in the run script: `"native"` (plain JVMs), `"direct"` (Gramine-direct) or `"sgx"` (Gramine-SGX). It applies to the driver **and** all executors; no worker restart is needed to switch.
2. **Memory**
   * Driver heap `spark.driver.memory` (96g, 128G driver enclave built by `Makefile` as `weave-driver.manifest`) and executor heap `spark.executor.memory` (25g, 32G executor enclave built by `Test_Gramine_SparkPi/build.sh`) come from `spark-defaults.conf`, written by `Clusters_Setup/01-setup-spark-scala.sh`.
   * `MANUALLY_SET_SPARK_MEMORY` lowers Spark's own storage/execution pools (`SPARK_MEMORY_FRACTION`); only useful when a run dies with `OutOfMemoryError` while Spark still believes it has memory.
   * `MEMORY_MONITOR="true"` prints `[5] MEMORY BREAKDOWN` at the end of every repetition: where each executor's memory went (Java heap, Spark's pools, Netty, the JVM's reservations and, in sgx, Gramine).
3. **Input data** must be under `/opt/rya/data/` on the master; the script copies it to the same path on every worker.
4. Other configurations with **Input, NUM_WORKERS (= reducers = executors, ≤ 32), Weave Parameters (ALPHA, BETA, DELTA, GLOBAL_SEED), Reducer Jobs ("histogram", "globalsort", "median", "invertedindex", "pagerank"), ...** are edited at the top of the run scripts. The shared launch steps live in `cmds_baseline_Weave_Jobs_Clusters.sh`.

```bash
./run_baseline_Weave_Jobs_Clusters.sh                  # one experiment
./run_baseline_Weave_Jobs_Clusters_Loops.sh            # several groups of experiments with retries
```
Each run prints `[Executors] 32 registered, all in runtime '<mode>'` and fails if an executor runs in a different runtime than the driver or sees different executor-side settings. With `EXEC_MODE="sgx"` and `VERIFY_ENCLAVES="true"`, `../Test_Gramine_SparkPi/verify-enclaves.sh` runs alongside and its report is appended to the log. Driver output is saved under `logs/`, metrics in `result_plot/result.csv`; with `SAVE_RESULT="true"` every reducer writes its own file to `/opt/rya/results/Reducer_Results/` on its node.

## Environment
* **Java:** OpenJDK 17 (Required for JPMS `--add-opens` compatibility)
* **Scala:** 2.12.15 (the version Spark 3.2.2 is built with; Spark and Scala are `provided` by `$SPARK_HOME/jars`)
* **SBT:** 1.12.0
* **Apache Spark:** 3.2.2 (standalone cluster)
* **TEE:** Gramine SGX (Tested with native, direct and sgx modes)
