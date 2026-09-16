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

## How to Run the Protocol (cross-node)
The driver runs on the master; every Rya worker (one weaver + one reducer) is one Spark executor with one core, 4 per worker node, 32 in total. Prerequisites: `Clusters_Setup` 00/01/02 on all nodes, `Test_Gramine_SparkPi/build.sh` on all nodes, and the cluster started with `$SPARK_HOME/sbin/start-all.sh`. It stays up across runs and modes.

1. **Execution Modes (`EXEC_MODE`)**
   Set `EXEC_MODE` in the run script: `"native"` (plain JVMs), `"direct"` (Gramine-direct) or `"sgx"` (Gramine-SGX). It applies to the driver **and** all executors; no worker restart is needed to switch.
2. **Memory**
   * Driver heap `spark.driver.memory` (96g, 128G driver enclave built by `Makefile`) and executor heap `spark.executor.memory` (25g, 32G executor enclave built by `Test_Gramine_SparkPi/build.sh`) come from `spark-defaults.conf`, written by `Clusters_Setup/01-setup-spark-scala.sh`.
3. **Input data** must be under `/opt/rya/data/` on the master; the script copies it to the same path on every worker.
4. Other configurations with **Input, Algorithms(OSORT, OCompact), NUM_WORKERS (= weavers = reducers = executors, ≤ 32), Rya Parameters (OHIST-k, OALLOC-alpha), ...** are edited at the top of the run scripts. The shared launch steps live in `common_Rya_Jobs_Clusters.sh`.

```bash
./TEST_Rya_Jobs_Clusters.sh                 # quick test: one small file, one repetition
./run_Rya_Jobs_Clusters.sh                  # one experiment
./run_Rya_Jobs_Clusters_Loops.sh            # several groups of experiments with retries
# sgx: also prove the executors are in enclaves
./run_Rya_Jobs_Clusters.sh & ../Test_Gramine_SparkPi/verify-enclaves.sh; wait
```
Each run prints `[Executors] 32 registered, all in runtime '<mode>'` and fails if an executor runs in a different runtime than the driver or sees different algorithm settings. Driver output is saved under `logs/`, metrics in `result_plot/result.csv`.

## Environment
To ensure the Rya protocol runs smoothly and avoids reflective access issues or serialization errors, please ensure your environment matches the following verified versions:
* **Java:** OpenJDK 17 (Required for JPMS `--add-opens` compatibility)
* **Scala:** 2.12.15 (the version Spark 3.2.2 is built with; Spark and Scala are `provided` by `$SPARK_HOME/jars`)
* **SBT:** 1.12.0
* **Apache Spark:** 3.2.2
* **TEE:** Gramine SGX (Tested with direct and sgx modes)

## Notice
If you encounter errors like `"Unrecognized option: --add-opens=java.base/java.nio=ALL-UNNAMED"`, it means your Java version is too old. Please make sure you are using OpenJDK 17. You can fix the environment variables by doing the following:
```bash
nano ~/.bashrc

# Add these 2 lines at the end of .bashrc
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export PATH=$JAVA_HOME/bin:$PATH

source ~/.bashrc
```
