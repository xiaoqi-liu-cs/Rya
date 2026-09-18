# Baseline Opaque — Oblivious MapReduce Shuffle + Reducer Jobs (Clusters)

Implementation of the **Opaque** baseline (Zheng et al., *Opaque: An Oblivious and Encrypted Distributed Analytics Platform*, NSDI '17) for the Rya evaluation.

## How Opaque differs from Weave and Rya

|                          | Weave / Rya                                              | Opaque                                                                    |
| ------------------------ | -------------------------------------------------------- | ------------------------------------------------------------------------- |
| How traffic is equalized | histogram → next-fit allocation → data-dependent dummies | column sort's **partition balance**: every partition always holds `r` items |
| Padding                  | pad each reducer to `α·N/R`                              | pad `N` up to `s·r`, where `r` is a public function of `N` and `s`         |
| Same key → same reducer  | guaranteed by next-fit                                   | **not** guaranteed (Opaque §5.1.2); handled by boundary processing         |
| Network rounds           | 2 shuffles                                               | 5 shuffles (1 padding + 4 column sort rounds)                              |

## Pipeline

* **Step 0 — Padding (§5.1.2).**
  The `N` intermediate key-value pairs are laid out into `s` columns of exactly `r` slots by global record index, padding with dummies (`key = Int.MaxValue`). `r` is the smallest multiple of `lcm(s, 2)` that is at least `ceil(N/s)` and at least `2(s-1)²`.

* **Steps 1–8 — Column sort (§5.1.2, Fig. 4).**
  Four per-column sorts (steps 1, 3, 5, 7) alternating with four deterministic shuffles: transpose, untranspose, shift down by `r/2` into an extra column padded with ±∞, and shift up by `r/2`. Every shuffle routes an item by its **current slot index**, never by its key, so the traffic matrix depends only on the public `(s, r)`.

* **Reducer jobs.**
  Rya's doubly oblivious reducer jobs are reused so that a Rya-vs-Opaque comparison varies only the shuffle. `histogram` is the exception: Opaque never builds a histogram, so it is computed here by Opaque's own distributed oblivious aggregation (§5.2.2, stages 2–5). Available jobs: `histogram`, `globalsort`, `pagerank`.

## How to Run (cross-node)
The driver runs on the master; every Opaque worker is one Spark executor with one core, 4 per worker node, 32 in total. Prerequisites: `Clusters_Setup` 00/01/02 on all nodes, `Test_Gramine_SparkPi/build.sh` on all nodes, and the cluster started with `$SPARK_HOME/sbin/start-all.sh`. It stays up across runs, modes and arms: all four arms (Rya, NativeSpark, Weave, Opaque) share the same cluster, the same executor enclave and the same configuration below, so their numbers are directly comparable.

1. **Execution Modes (`EXEC_MODE`)**
   Set `EXEC_MODE` in the run script: `"native"` (plain JVMs), `"direct"` (Gramine-direct) or `"sgx"` (Gramine-SGX). It applies to the driver **and** all executors; no worker restart is needed to switch.
2. **Memory**
   * Driver heap `spark.driver.memory` (96g, 128G driver enclave built by `Makefile` as `opaque-driver.manifest`) and executor heap `spark.executor.memory` (25g, 32G executor enclave built by `Test_Gramine_SparkPi/build.sh`) come from `spark-defaults.conf`, written by `Clusters_Setup/01-setup-spark-scala.sh`.
   * `MANUALLY_SET_SPARK_MEMORY` lowers Spark's own storage/execution pools (`SPARK_MEMORY_FRACTION`); only useful when a run dies with `OutOfMemoryError` while Spark still believes it has memory.
   * `MEMORY_MONITOR="true"` prints `[5] MEMORY BREAKDOWN` at the end of every repetition: where each executor's memory went (Java heap, Spark's pools, Netty, the JVM's reservations and, in sgx, Gramine).
3. **Input data** must be under `/opt/rya/data/` on the master; the script copies it to the same path on every worker.
4. Other configurations with **Input, NUM_WORKERS (= reducers = executors, ≤ 32), Opaque Parameters (OPAQUE_LOCAL_SORT, OM_SIZE_RECORDS, OSORT_ALGO, OCOMPACT_ALGO, BITONIC_BLOCK_KB), Reducer Jobs ("histogram", "globalsort", "pagerank"), ...** are edited at the top of the run scripts. The shared launch steps live in `cmds_baseline_Opaque_Jobs_Clusters.sh`.

```bash
./run_baseline_Opaque_Jobs_Clusters.sh                  # one experiment
./run_baseline_Opaque_Jobs_Clusters_Loops.sh            # several groups of experiments with retries
```
Each run prints `[Executors] 32 registered, all in runtime '<mode>'` and fails if an executor runs in a different runtime than the driver or sees different executor-side settings. With `EXEC_MODE="sgx"` and `VERIFY_ENCLAVES="true"`, `../Test_Gramine_SparkPi/verify-enclaves.sh` runs alongside and its report is appended to the log. Driver output is saved under `logs/`, metrics in `result_plot/result.csv`; with `SAVE_RESULT="true"` every reducer writes its own file to `/opt/rya/results/Reducer_Results/` on its node.

## Environment
* **Java:** OpenJDK 17 (Required for JPMS `--add-opens` compatibility)
* **Scala:** 2.12.15 (the version Spark 3.2.2 is built with; Spark and Scala are `provided` by `$SPARK_HOME/jars`)
* **SBT:** 1.12.0
* **Apache Spark:** 3.2.2 (standalone cluster)
* **TEE:** Gramine SGX (Tested with native, direct and sgx modes)
