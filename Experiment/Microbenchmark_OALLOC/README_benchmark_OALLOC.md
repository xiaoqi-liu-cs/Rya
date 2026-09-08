# Rya-OALLOC Benchmark Pipeline

## 📌 Experiment Overview
This module conducts a comprehensive performance comparison between the **Standard EnigMap Method (Baseline)** and the proposed **RYA OALLOC (Metadata Aligned Router)** algorithm.

As discussed in the RYA paper, routing massive records to non-associative reducers obliviously is the most challenging phase. For massive datasets, the `EnigMap` method is severely bottlenecked by the ORAM search phase (a root-to-leaf traversal for every single record).RYA introduces a newly optimized architecture: **OALLOC**. This approach generates compressed metadata tuples (Reducer Assignment Array), safely aligns these distributed sparse tags to exact physical locations using Forward/Reverse Oblivious Compaction, and finally perfectly aligns the tags with the massive records via a key-based OSORT. This completely eliminates the expensive $O(N)$ ORAM accesses.

## 📊 Benchmark Logic & Algorithms Evaluated
* **Baseline (EnigMap Router)**:
  1. Computes the Next-Fit assignments to determine global key-to-reducer assignments.
  2. Bulk-loads ALL `<key, reducer>` assignments into a massive `EnigMap`.
  3. Iterates through every local record, performing an EnigMap search to retrieve its target Reducer tag (the primary performance bottleneck).
  4. Used biased coin to pad dummies with their corresponding tags obtained from Best-Fit.
  4. `OSORT` based on the tags to physically route the records to Reducers.

* **OALLOC (Metadata Aligned Router / Proposed)**:
  1. Computes the Next-Fit assignments and aggregates local unique keys into metadata tuples (`R_Arr`).
  2. Used unbiased coin to pad dummies with their corresponding first_key obtained from Next-Fit.
  2. Uses `Forward OCompact` to safely move empty keys (count = 0) to the end, then uses `Reverse OCompact` to expand and precisely route keys to their target physical array slots.
  3. `OSORT` the records based on the keys to perfectly align with the expanded tag array (completely bypassing ORAM searches).

* **Correctness Verification**:
  The benchmark includes an automatic verification module (enabled when `CHECK_CORRECTNESS=true`) ensuring:
  1. **Conservation**: Total allocated real records exactly match the original input records.
  2. **Content Match**: Original data and distributed data match perfectly in key frequencies (no corruption or loss).
  3. **Atomicity**: All records sharing the same key are strictly isolated to the **same** Reducer (no split keys).

## ⚙️ Configuration
You can easily execute the protocol in different environments using our provided bash scripts. 
1. **Execution Modes (`EXEC_MODE`)**
   Open `run_Benchmark_OALLOC.sh` and set the `EXEC_MODE` variable (`"native"`, `"direct"`, or `"sgx"`) to seamlessly switch between environments.
2. **Critical Memory Configuration**
   Running a JVM inside SGX requires careful memory tuning to avoid aggressive paging:
   * **JVM Heap (`XMX_MEM`, `XMS_MEM`)**: Configured in the shell script. This is the memory given to the Scala algorithm.
   * **SGX Enclave Size (`sgx.enclave_size`)**: Configured in `java.manifest.template`. This is the physical boundary of the SGX enclave (EPC + Swap).
   * **⚠️ RULE:** `sgx.enclave_size` MUST be larger than `XMX_MEM` (usually by at least 2GB-4GB) to prevent immediate OOM kills by the OS.
3. Other configurations such as **Algorithms(OSORT, OCompact), OALLOC-alpha** can be easily edited in `run_Benchmark_OALLOC.sh`.
4. **Note**: When handling large-scale datasets, if the EnigMap baseline ORAM search takes too long, you can skip the baseline by setting `ALGOS_ENIGMAP=""` in the `.sh` script, focusing purely on evaluating the optimized OALLOC algorithm.

## 🚀 How to Run
1. **Generate Test Input**:
   To run a meaningful benchmark (especially to observe cache efficiency drops), generate synthetic data first.
   ```bash
   cd Python_Generate_Data
   ./generate_data_benchmark.sh
   ```
2. **Configure**:
   Open `run_benchmark_OALLOC.sh` and edit the [CONFIGURATION SECTION] to set your `INPUT_DIR` (must point to the generated CSVs), `EXEC_MODE`, and JVM memory limits.
3. **Verify SGX Limits**:
   If using "sgx" mode, ensure `java.manifest.template` has an adequate `sgx.enclave_size`.
4. **Execute**:
   ```bash
   sudo chmod 666 /dev/sgx_enclave
   chmod +x run_benchmark_OALLOC.sh
   ./run_benchmark_OALLOC.sh
   ```

## 📝 Result Logging & Analysis
The script automatically generates execution logs and flat CSV data files inside the `result_plot/` directory. All recorded times represent core algorithm execution time (excluding Disk I/O).
* **Detailed Log**: `result_plot/benchmark_OALLOC_log.txt` records human-readable, fine-grained timing breakdowns (Best-Fit, EnigMap Init, ForwardOCompact, RevOCompact, OSORT-Key, etc.).
* **CSV Tabular Data**: `result_plot/benchmark_EnigMap.csv` and `result_plot/benchmark_OALLOC.csv` contain parsed, flat-format test data seamlessly ready for automated Python plotting.
*  You can use the provided `1Experiment_Result/Microbenchmark_OHIST/paper_plot_OALLOC.py` script to instantly parse the CSVs and generate comparison plots.
