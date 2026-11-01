# Rya-OALLOC Benchmark Pipeline

## 📌 Experiment Overview
This module conducts a comprehensive performance comparison between the **Standard EnigMap Method (Baseline)** and the proposed **RYA OALLOC (Metadata Aligned Router)** algorithm.

As discussed in the RYA paper, routing massive records to non-associative reducers obliviously is the most challenging phase. For massive datasets, the `EnigMap` method is severely bottlenecked by the ORAM search phase (a root-to-leaf traversal for every single record).RYA introduces a newly optimized architecture: **OALLOC** (paper Alg. 5). After Next-Fit it pads every reducer with dummy records keyed by the reducer's last key, sorts the reals and the dummies together by key, so that the records of every reducer form one contiguous block, and cuts the blocks by key range. This completely eliminates the expensive $O(N)$ ORAM accesses.

## 📊 Benchmark Logic & Algorithms Evaluated
* **Baseline (EnigMap Router)**:
  1. Computes the Next-Fit assignments to determine global key-to-reducer assignments.
  2. Bulk-loads ALL `<key, reducer>` assignments into a massive `EnigMap`.
  3. Iterates through every local record, performing an EnigMap search to retrieve its target Reducer tag (the primary performance bottleneck).
  4. Used biased coin to pad dummies with their corresponding tags obtained from Best-Fit.
  4. `OSORT` based on the tags to physically route the records to Reducers.

* **OALLOC (Rya, paper Alg. 5, `OALLOC.scala`)**:
  1. Computes the Next-Fit assignments over the global histogram (capacity `n_r`): `LastKey`, and this weaver's real records per reducer, `RealCnt`.
  2. Pads every reducer z with dummy records keyed by `LastKey[z]` (how many: `OALLOC_SECURITY` below).
  3. `OSORT` the reals and the dummies by key (a real sorts before a dummy of the same key), so the records of every reducer form one contiguous block (completely bypassing ORAM searches).
  4. Partition z = the records with `LastKey[z-1] < key <= LastKey[z]`: its reals in key order, then its dummies.

  `OALLOC_SECURITY="lambda"` (default): `C(lambda) - RealCnt[z]` dummies for reducer z, so the weaver sends exactly `C(lambda) = ceil(n_r/w + sqrt(4 * lambda * n_r/w) + 2 * lambda)` records to every reducer (Thm. 5.4), with `LAMBDA` (default 20); a weaver holding more than `C(lambda)` reals for a reducer aborts (Alg. 5 L12-13). `"off"`: the previous padding, `n_r - C_z` coin flips per reducer z, each adding a dummy with probability `1/w` (as the EnigMap arm). The benchmark plays one weaver whose global histogram is `NUM_WEAVERS` times its local one.

* **Correctness Verification**:
  The benchmark includes an automatic verification module (enabled when `CHECK_CORRECTNESS=true`) ensuring:
  1. **Conservation**: Total allocated real records exactly match the original input records.
  2. **Content Match**: Original data and distributed data match perfectly in key frequencies (no corruption or loss).
  3. **Atomicity**: All records sharing the same key are strictly isolated to the **same** Reducer (no split keys).
  4. **Dummy positioning**: within every partition the real records come first.
  5. **Shape** (OALLOC, `OALLOC_SECURITY="lambda"`): every partition holds exactly `C(lambda)` records.

  `java -cp target/scala-2.12/Rya_Benchmark_OALLOC_Assembly.jar Rya.TestOALLOC [numCases]` additionally tests OALLOC against a direct reference on random small inputs (empty middle reducers, skewed keys, both security modes, both bitonic versions, the aborts).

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
   * `BITONIC_VERSION` (only with the `bitonic` OSORT): `"recursive"` (default) sorts arbitrary sizes without padding to a power of two, `"padded"` pads every sort to the next power of two. Both arms sort with `OSORT_Record`, so it applies to both.
   * `OALLOC_SECURITY` and `LAMBDA` (`[Configure Rya]`, the OALLOC arm only): see above.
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
* **Detailed Log**: `result_plot/benchmark_OALLOC_log.txt` records human-readable, fine-grained timing breakdowns (Best-Fit, EnigMap Init, EnigMap Search, OSORT-by-ReducerID; Next-Fit, OSORT-Key).
* **CSV Tabular Data**: `result_plot/benchmark_EnigMap.csv` and `result_plot/benchmark_OALLOC.csv` contain parsed, flat-format test data seamlessly ready for automated Python plotting. `benchmark_OALLOC.csv`: `1.Next-Fit`, `2.OSORT-by-Key` (the reals and the dummies), `3.OALLOC-Rest`, then `BITONIC_VERSION`, `OALLOC_SECURITY`, `LAMBDA` of the run; `benchmark_EnigMap.csv` ends with `BITONIC_VERSION`. The plot scripts read the columns by name.
*  You can use the provided `Experiment_Result/Microbenchmark/paper_plot_OALLOC.py` script to instantly parse the CSVs and generate comparison plots (copy the CSVs into `Experiment_Result/Microbenchmark/` first). `Experiment_Result/Microbenchmark/paper_plot_Microbenchmark_Combined.py` renders the OHIST and OALLOC results as the combined paper figure.
