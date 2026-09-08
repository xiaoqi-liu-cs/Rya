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

## How to Run the Protocol
You can easily execute the protocol in different environments using our provided bash scripts. 
1. **Execution Modes (`EXEC_MODE`)**
   Open `run_Rya_Jobs.sh` and set the `EXEC_MODE` variable (`"native"` for pure Java, `"direct"` for Gramine-direct, or `"sgx"` for Gramine-SGX) to seamlessly switch between environments.
2. **Critical Memory Configuration**
   Running a JVM inside SGX requires careful memory tuning to avoid aggressive paging:
   * **JVM Heap (`XMX_MEM`, `XMS_MEM`)**: Configured in the bash script. This is the memory given to the Scala algorithm.
   * **SGX Enclave Size (`sgx.enclave_size`)**: Configured in `java.manifest.template`. This is the physical boundary of the SGX enclave (EPC + Swap).
   * **⚠️ CRITICAL RULE:** `sgx.enclave_size` MUST be larger than `XMX_MEM` (usually by at least 2GB-4GB) to prevent immediate OOM kills by the OS.
3. Other configurations with **Input, Algorithms(OSORT, OCompact), Spark Partitions (NUM_REDUCERS/NUM_WEAVERS), Rya Parameters (OHIST-k, OALLOC-alpha), JVM, ...** can be easily edited in `run_RyaProtocol.sh`.

```bash
sudo chmod 666 /dev/sgx_enclave
chmod +x run_Rya_Jobs.sh
./run_Rya_Jobs.sh
```

## Environment
To ensure the Rya protocol runs smoothly and avoids reflective access issues or serialization errors, please ensure your environment matches the following verified versions:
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
