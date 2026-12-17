# Baseline Weave - Reducer Jobs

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
In `run_baseline_Weave_Jobs.sh` and `WeaveConfig.scala`, there are three critical Weave parameters used to balance security and performance:
* **`ALPHA` ($\alpha$) - Load Capacity Multiplier:**
  Determines the fixed target record count (quota capacity `kv_tot`) assigned to each Reducer.
* **`BETA` ($\beta$) - Histogram Sampling Rate:**
  Weavers do not count the frequency of all records; instead, they perform a coin flip (Bernoulli trial) for each received record, including it in the local histogram with a probability of $\beta$.
* **`DELTA` ($\delta$) - Noise Compensation Factor (Sampling Variance Compensation):**
  Because we use $\beta$ sampling to estimate the global histogram, the estimates inherently have statistical variance, which could lead to slightly distinguishable fluctuations in final traffic volumes. Based on the Chernoff bound, Weave introduces $\delta$ as additional noise redundancy during the Balanced-shuffle phase.

### `SAMPLING` and `HIST_PADDING` (runs `WeaveProtocolSampling.scala`)
Only for inputs whose number of keys is not known (Enron, Pokec); with a small known number of keys (NY Taxi) keep both `"false"`, which runs `WeaveProtocol.scala`.
* `SAMPLING="true"`: the sampled histogram of the Weave paper (Sec. 3.4). Each weaver counts exactly `s = ceil(BETA * n/w)` of its pairs (selection sampling), the merged counts are scaled by `1/BETA`, Next-Fit packs each reducer up to `kv_tot = ALPHA * n / r`, and every reducer is filled with fake pairs up to `kv_tot` (DELTA was removed on 2026-10-26: with fakes computed from the estimate it only added the same fakes to every reducer; the DELTA bullet above describes the paper's parameter). A key that no weaver sampled goes to the reducer of the largest sampled key below it, so `globalsort` and `globalmedian` stay ordered; `globalmedian` gets the exact per-reducer real counts from the weavers, which count their own pairs before the shuffle (the same round as Rya). With `SAMPLING="false"`, `BETA = 1`. The `histogram` job always runs with `BETA = 1`.
* `HIST_PADDING="true"`: each local histogram leaves its weaver padded to `ceil(BETA * n/w)` entries (`n/w` without sampling, Sec. 3.2), and the global histogram broadcast back is padded to `w` times that.
* `REDUCER_JOBS="histogram-k=n"` (first named `samplinghistogram`, still accepted): the exact histogram for an unknown k. The map emits `(key, 1)`, the run is always sampled, and every reducer counts the keys it owns (the reducer of the `histogram` job, `runHistogram`).

## How to Run
You can easily execute the protocol in different environments using the provided bash script.
1. **Execution Modes (`EXEC_MODE`)**
   Open `run_baseline_Weave_Jobs.sh` and set the `EXEC_MODE` variable (`"native"` for pure Java, `"direct"` for Gramine-direct, or `"sgx"` for Gramine-SGX) to seamlessly switch between environments.
2. **Critical Memory Configuration**
   Running a JVM inside SGX requires extremely careful memory tuning to avoid aggressive OS paging crashes:
   * **JVM Heap (`XMX_MEM`, `XMS_MEM`)**: Configured in the bash script. This is the memory allocated to the Scala application layer.
   * **SGX Enclave Size (`sgx.enclave_size`)**: Configured in `java.manifest.template`. This is the total physical boundary of the SGX enclave (EPC + Swap).
   * **⚠️ CRITICAL RULE:** `sgx.enclave_size` MUST be larger than `XMX_MEM` (usually by at least 2GB-4GB) to prevent immediate OOM kills by the OS.
3. *Other configurations with **Input, Spark Partitions (NUM_REDUCERS/NUM_WEAVERS), Weave Parameters (ALPHA, BETA, DELTA), Global Random Seed, ...** can be easily edited in `run_baseline_Weave_Jobs.sh`.

```bash
sudo chmod 666 /dev/sgx_enclave
chmod +x run_baseline_Weave_Jobs.sh
./run_baseline_Weave_Jobs.sh
```

## Environment
To ensure the our code runs smoothly and avoids reflective access issues or serialization errors, please ensure your environment matches the following verified versions:
* **Java:** OpenJDK 17 (Required for JPMS `--add-opens` compatibility)
* **Scala:** 2.12
* **SBT:** 1.12.5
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
