# Rya-OHIST Benchmark Pipeline

## 📌 Experiment Overview
This module conducts a comprehensive performance comparison between the **Standard Global Sort-and-Scan Strategy (Baseline)** and proposed **RYA OHIST (Oblivious Histogram Creation)** algorithm. 

In our earlier iterations, we relied on a global Oblivious Bin Packing (`OBIN`) circuit to route intermediate counters. However, `OBIN` requires two internal `OSORT` invocations and involves significantly more variable manipulations per iteration. This version introduces a newly optimized architecture: **OHIST with `OALIGN`**. OHIST divides the key-value pairs into smaller disjoint partitions. It employs a novel oblivious bin-and-sum algorithm over each partition to aggregate counts in a cache-friendly manner. Finally, it uses an oblivious alignment algorithm, `OALIGN`, to place the count for each key at the correct deterministic index using `OSORT` + `Reverse OCompact`.

## 📊 Benchmark Logic
* **Baseline (Generic Approach)**:
  1. Uses `OSORT` to sort the entire dataset of records monotonically by key.
  2. Performs a linear scan over the sorted array to count frequencies, tagging differences and padding dummies to hide the distribution.
  3. Instead of the legacy `OBIN`, the optimized baseline now applies an `OCompact` + `ReverseOCompact` strategy to push all valid counters to the front of the array into a canonical histogram order, leaving dummies at the back.

* **OHIST (Proposed Algorithm)**:
  Partitions the input into small, cache-resident batches. For each batch, it:
  1. Dynamically labels records via Bit-Reversed Lexicographical Order (`OLABEL`).
  2. Merges counts using a branchless butterfly network (`OBINSUM` / `OCNT`).
  3. Replaces the legacy `OBIN` with `OALIGN` (`OSORT` + `Reverse OCompact`), tracking keys and counts, sorting them, and using reverse compaction to safely align the sparse distributed counts into a unified local histogram.
  4. Linearly aggregates local histograms into a histogram.

* **EnigMap-HIST (optional)**:
  1. Initializes one EnigMap entry for each key in the CSV's complete key universe, with its count set to zero.
  2. Processes each input record with one `SearchAndIncrement` traversal; the matched node's counter is incremented inside that traversal.
  3. Reads every key's final count back in key order. Initialization, record updates, and readback are reported separately, and the total is comparable to OHIST on the same records and key universe.

The EnigMap paper defines bulk initialization and map operations such as search and insert; the one-pass counter increment is a small extension to this repository's `SearchOrUpdate` implementation. Since the benchmark files provide the key universe in advance, preinitializing the `k` counters avoids dynamic insertion and gives a fixed map size. If the key universe is not known, a separate dynamic-key experiment should be measured because its insertion work changes the cost being compared.


## ⚙️ Configuration
You can easily execute the protocol in different environments using our provided bash scripts. 
1. **Execution Modes (`EXEC_MODE`)**
   Open `run_Benchmark_OHIST.sh` and set the `EXEC_MODE` variable (`"native"`, `"direct"`, or `"sgx"`) to seamlessly switch between environments.
2. **Critical Memory Configuration**
   Running a JVM inside SGX requires careful memory tuning to avoid aggressive paging:
   * **JVM Heap (`XMX_MEM`, `XMS_MEM`)**: Configured in the shell script. This is the memory given to the Scala algorithm.
   * **SGX Enclave Size (`sgx.enclave_size`)**: Configured in `java.manifest.template`. This is the physical boundary of the SGX enclave (EPC + Swap).
   * **⚠️ RULE:** `sgx.enclave_size` MUST be larger than `XMX_MEM` (usually by at least 2GB-4GB) to prevent immediate OOM kills by the OS.
3. Other configurations such as **Algorithms(OSORT, OCompact), OHIST-k** can be easily edited in `run_Benchmark_OHIST.sh`.

For the EnigMap histogram arm, set `ENIGMAP_HIST_FILES` to one or more CSV basenames also listed in `OHIST_FILES`. `ENIGMAP_HIST_PAGE_SIZE` defaults to 8192. `ENIGMAP_HIST_CHECK_CORRECTNESS` controls EnigMap's plaintext check independently of `CHECK_CORRECTNESS`; when unset by a caller, it inherits `CHECK_CORRECTNESS`. `BENCHMARK_RECORD_LIMIT=0` uses the whole CSV; setting it to a positive value benchmarks the same leading-record prefix for Baseline, OHIST, and EnigMap while retaining the complete CSV key universe.

Use `run_benchmark_EnigMap_HIST.sh` to run only EnigMap-HIST. It defaults to `REPETITIONS=4`, correctness enabled, the three k=2^20 files with n=2^20, 2^22, and 2^24, and recursive bitonic. If `ENIGMAP_HIST_KEY_COUNT` is unset, the script infers the public key-domain size from a common `2^NKeys` filename component (for example, `2^14Keys` means 16,384 keys). If that metadata is unavailable or differs across files, it passes `0` and the benchmark derives observed distinct keys from the CSV. Set `ENIGMAP_HIST_KEY_COUNT=0` to explicitly request that fallback. Set `BITONIC_VERSION=padded` to select the existing next-power-of-two sorter. Both versions cover every EnigMap OBIN sort call. Set `EXEC_MODE=native` for a local run, or override `INPUT_DIR`, `ENIGMAP_HIST_FILES`, `ENIGMAP_HIST_KEY_COUNT`, `ENIGMAP_HIST_KEY_BASE`, `XMX_MEM`, and `XMS_MEM` as needed. Results are version-specific: `result_plot/benchmark_EnigMap_HIST_padded.csv` or `result_plot/benchmark_EnigMap_HIST_recursive.csv`, with matching logs.

The current Scala EnigMap is a benchmark implementation, not a strong-obliviousness implementation. `SearchAndIncrement` uses fixed logical steps, masked value/route selection, and CSPRNG remapping, but `PathORAM` still has stash-length-dependent loops and data-dependent branches. Initialization's sort/bin-placement code also has conditional swaps and data-dependent branches. The plaintext correctness oracle is intentionally data-dependent and must be treated as validation instrumentation. Do not claim the full SGX execution trace is strongly oblivious until these components are replaced and the generated JVM/native traces are reviewed.

Run the WSL EnigMap-HIST correctness test with the same script, overriding its server defaults (`INPUT_DIR` is the directory of the generated CSVs):

```bash
EXEC_MODE=native REPETITIONS=1 XMX_MEM=12G XMS_MEM=4G INPUT_DIR="$PWD/../../Python_Generate_Data/data_benchmark" ENIGMAP_HIST_FILES=random_2^20Rows_2^14Keys_2Cols.csv bash run_benchmark_EnigMap_HIST.sh
```

This runs all records of that file once, in native Java mode, with correctness enabled and recursive bitonic. The script infers the public key domain from the `2^NKeys` filename component. Set `ENIGMAP_HIST_KEY_COUNT=0` to derive the actual distinct key set from the CSV, or provide an explicit public domain size and `ENIGMAP_HIST_KEY_BASE`. For an SGX run where the key universe must remain public, use the filename metadata or an explicit key count instead of deriving it from record values. Results use `benchmark_EnigMap_HIST_padded.csv` or `benchmark_EnigMap_HIST_recursive.csv`.


## 🚀 How to Run the
1. **Generate Test Input**:
   To run a meaningful benchmark (especially to observe cache efficiency drops), generate synthetic data first.
   ```bash
   cd Python_Generate_Data
   ./generate_data_benchmark.sh
   ```
2. **Configure**:
   Open `run_benchmark_OHIST.sh` and edit the [CONFIGURATION SECTION] to set your `INPUT_DIR` (must point to the generated CSVs), `EXEC_MODE`, and JVM memory limits.
3. **Verify SGX Limits**:
   If using "sgx" mode, ensure `java.manifest.template` has an adequate `sgx.enclave_size`.
4. **Execute**:
   ```bash
   sudo chmod 666 /dev/sgx_enclave
   chmod +x run_benchmark_OHIST.sh
   ./run_benchmark_OHIST.sh
   ```
   
## 📝 Result Logging & Analysis
The script automatically generates execution logs and flat CSV data files inside the `result_plot/` directory. All recorded times represent core algorithm execution time (excluding Disk I/O).
* **Detailed Log**: `result_plot/benchmark_OHIST_log.txt` records human-readable, fine-grained timing breakdowns.
* **CSV Tabular Data**: `result_plot/benchmark_Baseline.csv`, `result_plot/benchmark_OHIST.csv`, and the versioned EnigMap files `result_plot/benchmark_EnigMap_HIST_padded.csv` / `result_plot/benchmark_EnigMap_HIST_recursive.csv` contain flat-format benchmark data ready for automated plotting.
*  You can use the provided `Experiment_Result/Microbenchmark/paper_plot_OHIST.py` script to instantly parse the CSVs and generate comparison plots (copy the CSVs into `Experiment_Result/Microbenchmark/` first). `Experiment_Result/Microbenchmark/paper_plot_Microbenchmark_Combined.py` renders the OHIST and OALLOC results as the combined paper figure.
