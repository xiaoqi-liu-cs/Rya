# Rya-EnigMap Benchmark Experiment

## 📌 Experiment Overview
This module conducts a comprehensive scalability and performance benchmarking of **ENIGMAP**, an External-Memory Oblivious Map optimized for Secure Enclaves (e.g., Intel SGX). 

## 📊 EnigMap Initialization Logic
* **Warmup Initialization (Canonical Strategy)**: 
  As proposed in the paper, this strategy splits the tree initialization into two phases:
  1. **Bottom 2/3 of the Tree**: Uses an Oblivious Bin Packing (`OBIN`) pipeline. Since the number of nodes is massive at the bottom, the Law of Large Numbers guarantees minimal overflow. The algorithm can safely truncate the remainder arrays by half (`take(N/2)`) without losing real data.
  2. **Top 1/3 of the Tree**: Switches to a strict branchless **Naive Linear Scan**. Because the node count is extremely small at the top, invoking a heavy $O(N \log^2 N)$ bitonic sort pipeline incurs unnecessary constant overhead. More importantly, statistical variance is high at the top levels; thus, switching to linear scan prevents real data from being destroyed by forced truncations.

## 🌳 Dynamic Capacity Planning & ORAM Architecture
To guarantee the safety of the ORAM Stash and prevent *Stash Overflow* during heavy dynamic insertions, EnigMap dynamically computes a `maxCapacity` based on the initial dataset $N$ plus the expected `queryCount` (insertions).
* **Physical Alignment**: The underlying `PathORAM` tree's physical bucket slots are strictly padded to the next power of 2 of the `maxCapacity` to ensure flawless tree-routing logic and maintain the $Z=4$ bucket density.
* **Oblivious Search Depth**: The logical AVL tree strictly traverses $1.44 \log_2(\text{maxCapacity})$ steps. By using the maximum theoretical bound instead of the current real size, it perfectly obfuscates the current volume of the tree from cache-timing attacks.

## 🧪 Verification & Insertion Stress-Test
The benchmark rigorously tests the tree's structural integrity, and rotation algorithms through a 4-step validation lifecycle:
1. **Step A (Pre-Insertion Search)**: Verifies the success of the EnigMap Initialization by searching originally loaded keys.
2. **Step B (Oblivious Insertions)**: Stresses the tree with a massive batch of dynamic insertions. The test uniformly distributes 4 edge-case insertion patterns to trigger all possible complex ORAM Double-Rotations (ROT2/ROT3):
    * *Update*: Overwriting existing keys.
    * *Leftmost*: Inserting elements smaller than the current minimum (negative keys).
    * *Rightmost*: Inserting elements larger than the current maximum.
    * *Middle Gap*: Inserting elements in the gaps of the existing dataset.
3. **Step C1 (New Keys Integrity)**: Post-insertion search of all newly inserted elements to verify data consistency.
4. **Step C2 (Old Keys Integrity)**: Post-insertion re-search of original elements to ensure that extreme AVL rotations did not corrupt the existing tree pointer topology.

## ⏱️ Timing & JVM Performance Management
To eliminate internal profiling overhead and side-effects, micro-metrics were stripped in favor of pure **End-to-End macro benchmarking**:
* **Init Time**: Time for Pre-Sort and Oblivious Bulk Loading.
* **Query Time**: End-to-end time to obliviously search $K$ elements.
* **Insert Time**: End-to-end time to obliviously insert $K$ elements (including stash evictions and rebalancing).
* **Post-Query Time**: Search time *after* the tree has dynamically grown. (This is usually the fastest, as the heavy insert loop forces the JVM's C2 JIT Compiler to optimize the ORAM primitives into peak native machine code).

**Memory & GC**: Given the massive $O(N \cdot Z)$ 2D arrays utilized by PathORAM, the benchmark enforces explicit pointer nullification (`free()`) and strict Garbage Collection (`System.gc()`) between testing iterations to prevent Out-Of-Memory (OOM) errors on billion-scale tests.

## 🧮 Oblivious Sorting Primitives (OSORT)
To achieve extreme performance and zero-GC overhead, we implemented the entire OBIN pipeline using a **Flattened Struct-of-Arrays (SoA)** memory layout. We support three interchangeable Oblivious Sorting primitives for the `OBIN` pipeline:
1. `bitonic`: The standard $O(N \log^2 N)$ Bitonic Sort network.
2. `bucket`: An optimized $O(N \log N)$ Bucket Oblivious Sort network.
3. `bucket_strict`: A Strict Bucket Oblivious Sort utilizing strict Oblivious Compaction and Shuffle to eliminate side-channel leaks during the final butterfly routing.


## Dynamic Locality-Friendly Configuration
The EnigMap system supports dynamic `PageSize` configuration to optimize for different TEE/OS physical page boundaries.
- **L_page Auto-Calculation**: The optimal subtree height `L_page` is no longer hardcoded. It is now automatically derived from the target `PageSize` (in bytes) using `EnigMapUtils.calculateOptimalLPage`.

### How to Run Multi-PageSize Benchmarks
export 

## ⚙️ Automated Experiment Matrix
We use `sbt-assembly` to compile a Fat Jar and execute it using a dynamically driven bash script.
The script `run_benchmark_EnigMap.sh` automatically iterates through the selected `SORT_ALGOS`, testing modes side-by-side on exactly the same randomly generated dataset to ensure absolute fairness.

## 🛡️ Gramine-SGX Deployment
This module is fully equipped to run securely inside an Intel SGX Enclave using Gramine Library OS.
1. **Execution Modes** (`EXEC_MODE`)
Open `run_benchmark_EnigMap.sh` and set `EXEC_MODE` to `"native"`, `"direct"`, or `"sgx"`.
2. **Dedicated Gramine Config**
The EnigMap benchmark uses its own isolated `java_enigmap.manifest.template` and `Makefile_enigmap` to ensure minimum privilege and avoid mounting unnecessary host directories.

## 🚀 Configuration (Editable in `run_benchmark_EnigMap.sh`)
* `EXEC_MODE`: Can be "native", "direct", or "sgx".
* `SORT_ALGOS`: Defines the pipeline primitives to test (e.g., `"bitonic,bucket,bucket_strict"`). The script will run the full benchmark for each algorithm sequentially.
* `MIN_POWER` & `MAX_POWER`: The scale of the dataset. $N = 2^{k}$. (e.g., `10` to `20` tests datasets from 1,024 up to 1,048,576 records).
* `ITERATIONS`: Number of times to run each scale for statistical averaging.
* `QUERY_COUNT`: Number of oblivious queries/insertions to execute after the tree is built.
* `PAGE_SIZES`: "1024,2048,4096,8192,16384", the list of pageSize you want to test.
* `XMX_MEM` & `XMS_MEM`: JVM Heap Size. Must be smaller than `sgx.enclave_size`.

## 🚀 How to Run the Pipeline
1. **Configure Parameters**: Adjust powers, memory, and algorithms in `run_benchmark_EnigMap.sh`.
2. **Execute**:
```bash
sudo chmod 666 /dev/sgx_enclave
./run_benchmark_EnigMap.sh
```

📝 Result Logging
* Log File: `result_plot/benchmark_EnigMap_log.txt` records human-readable detailed timing.
* Flat CSV Data: A dedicated CSV is generated (`result_plot/benchmark_EnigMap.csv`) containing flattened tabular data.
