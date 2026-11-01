# Monitor Memory Access Patterns by DAMON

This guide outlines the steps to monitor and compare the memory access patterns and execution timing of the non-oblivious Weave protocol against the doubly oblivious RYA protocol. By leveraging the DAMON tool, you will observe how different input distributions (highly skewed vs. uniformly random) leak information through memory footprints in non-oblivious systems.

## 1. Generate Benchmark Data

Generate input with different key distributions using provided script: `./Python_Generate_Data/generate_data_benchmark.sh`.
Generate the following files:
* `identical_2^24Rows_2^20Keys_2Cols.csv`: Highly skewed with a fixed integer.
* `random_2^24Rows_2^20Keys_2Cols.csv`: Random distribution, uniformly random integers.

## 2. Install and Configure DAMON

To compute the memory usage and timing statistics, you need to install and configure the DAMON tool. 
* Install and configure DAMON from the official repository: `https://github.com/damonitor/damo/tree/next`

## 3. Monitor Weave's Memory Access Patterns

The Weave protocol relies on HashMaps for its local histogram aggregation and balanced allocation. Consequently, its memory access footprint is highly correlated with the input data distribution.
* First, configure the Weave dependency code from: `https://github.com/MattSlm/spark-weave-shuffle/tree/main`
* Next, Enter the `Weave` foler, and execute the provided script with Weave's algorithm:
```bash
./run_DAMON_Weave.sh
```
* You will observe that the highly skewed identical dataset causes frequent memory accesses to the exact same locations, leading to a higher cache hit rate and faster resolution.
* Conversely, the uniformly random dataset will incur substantial delays due to continuous memory fetching and bucket lookups, demonstrating clear timing and memory access leaks. 
* Result: (identical: 20s, random: 90s)

## 4. Monitor RYA's Doubly Oblivious Primitives

Finally, evaluate the RYA protocol, which utilizes doubly oblivious algorithms to hide memory access patterns and execution timing even when an adversary can observe all accesses inside the TEE memory.

* Enter the `OHIST` foler, and execute the following script to monitor the memory access patterns and timing for OHIST (oblivious histogram):
```bash
./run_DAMON_OHIST.sh
```
* Enter the `OALLOC` foler, and execute the following script to monitor the memory access patterns and timing for OALLOC (oblivious balanced allocation):
```bash
./run_DAMON_OALLOC.sh
```
* **Configuration** (top of each script; the same options as `Rya_Jobs`):
  - `BITONIC_VERSION` (all four Rya scripts, only with `OSORT_ALGO="bitonic"`): `"recursive"` (default) sorts arbitrary sizes without padding; `"padded"` pads every sort to the next power of two.
  - `OALLOC_SECURITY` and `LAMBDA` (`run_OALLOC.sh`, `run_DAMON_OALLOC.sh`): `"lambda"` (default, paper Alg. 5 and Thm. 5.4) makes the weaver send exactly `C(lambda) = ceil(n_r/w + sqrt(4*lambda*n_r/w) + 2*lambda)` pairs to every reducer, `C(lambda) - RealCnt` of them dummies (a weaver with more real pairs for a reducer aborts); `"off"` keeps the previous coin-flip padding. `LAMBDA` defaults to 20.
* Result (recorded before these options existed, i.e. with padded bitonic sorts and coin-flip padding; re-run the scripts to regenerate the heatmaps):
 - OHIST: (identical: 26.7s, random: 26.9s)
 - OALLOC: (identical: 176.8s, random: 178.3s)
* **Note**: To integrate with Apache Spark, the Rya protocol is implemented in Scala and runs on the Java Virtual Machine (JVM). Because the JVM lacks direct access to hardware instructions (CMOV in C/C++), you may observe minor execution time variations between different data distributions. These discrepancies are probably driven by JVM GC pauses and JIT compilation—rather than algorithmic leakage, and are considered acceptable within this execution environment.
* Monitor **branches and branch-misses** by changing the input file inside `run_OHIST.sh`:
```bash
perf stat -e branches,branch-misses,cycles,instructions -- ./run_OHIST.sh
```
