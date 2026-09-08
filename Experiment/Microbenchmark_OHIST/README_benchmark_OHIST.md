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
* **CSV Tabular Data**: `result_plot/benchmark_Baseline.csv` and `result_plot/benchmark_OHIST.csv` contain parsed, flat-format test data seamlessly ready for automated Python plotting.
*  You can use the provided `1Experiment_Result/Microbenchmark_OHIST/paper_plot_OHIST.py` script to instantly parse the CSVs and generate comparison plots.
