# Baseline NativeSpark - Reducer Jobs

## Overview
This repository contains the **Native Spark** implementation of our MapReduce jobs. Unlike communication-oblivious Weave, this baseline utilizes pure native Apache Spark Shuffling Strategy without any network access pattern protection, dummy record padding, or oblivious routing overhead.

## Stages
* **Step 1: Native Spark Shuffle (Mappers to Weavers):**
  Mappers distribute their input records directly to Reducer partitions over the network. This step dynamically applies different routing strategies based on the job type:
  - Uses Spark's Shuffling Strategy: `HashPartitioner` as default. Distributes data pseudo-randomly based on key hashes. It is lightning-fast but leaves data globally scrambled. Used for `histogram`, `invertedindex`, and `pagerank`.
  - Uses Spark's Shuffling Strategy: `RangePartitioner` when the reducer jobs need a  global sort. Used for `globalsort` and `median`. Because `HashPartitioner` scrambles data, a pure local sort is insufficient to achieve Global Sort. Spark must utilize `RangePartitioner`, which performs Reservoir Sampling to find boundaries, triggers a shuffle, and then applies a local quicksort to guarantee cross-cluster global ordering.
* **Step 4: Reducer-side Jobs:**
  Reducers receive the raw record batches from the network layer. Without needing to filter out any fake (DUMMY) records, each reducer directly executes the assigned analytic job and saves the results locally. Our implemented options: `histogram`, `globalsort`, `median`, `invertedindex`, and `pagerank`. These jobs are optimized for hardware-constrained TEEs and tested to work correctly. Readers are encouraged to write their own Reducer Jobs code for further use.

## How to Run
You can easily execute the protocol in different environments using the provided bash script.
1. **Execution Modes (`EXEC_MODE`)**
   Open `run_baseline_NativeSpark_Jobs.sh` and set the `EXEC_MODE` variable (`"native"` for pure Java, `"direct"` for Gramine-direct, or `"sgx"` for Gramine-SGX) to seamlessly switch between environments.
2. **Critical Memory Configuration**
   Running a JVM inside SGX requires extremely careful memory tuning to avoid aggressive OS paging crashes:
   * **JVM Heap (`XMX_MEM`, `XMS_MEM`)**: Configured in the bash script. This is the memory allocated to the Scala application layer.
   * **SGX Enclave Size (`sgx.enclave_size`)**: Configured in `java.manifest.template`. This is the total physical boundary of the SGX enclave (EPC + Swap).
   * **⚠️ CRITICAL RULE:** `sgx.enclave_size` MUST be larger than `XMX_MEM` (usually by at least 2GB-4GB) to prevent immediate OOM kills by the OS.
3. *Other configurations with **Input, Spark Partitions (NUM_REDUCERS/NUM_WEAVERS), Weave Parameters (ALPHA, BETA, DELTA), Global Random Seed, ...** can be easily edited in `run_baseline_NativeSpark_Jobs.sh`.

```bash
sudo chmod 666 /dev/sgx_enclave
chmod +x run_baseline_NativeSpark_Jobs.sh
./run_baseline_NativeSpark_Jobs.sh
```

## Environment
To ensure the our code runs smoothly and avoids reflective access issues or serialization errors, please ensure your environment matches the following verified versions:
* **Java:** OpenJDK 11 (Required for JPMS `--add-opens` compatibility)
* **Scala:** 2.12
* **SBT:** 1.12.5
* **Apache Spark:** 3.2.2
* **TEE:** Gramine SGX (Tested with direct and sgx modes)

## Notice
If you encounter errors like `"Unrecognized option: --add-opens=java.base/java.nio=ALL-UNNAMED"`, it means your Java version is too old. Please make sure you are using OpenJDK 11. You can fix the environment variables by doing the following:
```bash
nano ~/.bashrc

# Add these 2 lines at the end of .bashrc
export JAVA_HOME=/usr/lib/jvm/java-11-openjdk-amd64
export PATH=$JAVA_HOME/bin:$PATH

source ~/.bashrc
```
