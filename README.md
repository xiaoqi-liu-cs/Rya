# Rya: Doubly Oblivious Distributed Data Analytics

This repository contains the code, scripts, and experiment data of the paper *Rya: Doubly Oblivious Distributed Data Analytics* by Xiaoqi Liu, Xiaoguang Wang and Anrin Chakraborti, to appear in PVLDB. [`Experiment_Result/`](Experiment_Result/README_Experiment_Result.md) holds the data and the plotting script of every figure in the paper's evaluation.

Rya replaces the shuffle of Apache Spark with a doubly oblivious shuffle for MapReduce jobs that run in TEEs (Intel SGX, through the Gramine LibOS). The mappers send every key-value pair to a uniformly random weaver. The weavers build the global key histogram with **OHIST** (oblivious histogram creation) and assign the keys to the reducers with **OALLOC** (oblivious balanced allocation): every weaver sends the same number of pairs, real or dummy, to every reducer. Neither the network traffic nor the memory accesses and the execution time inside the enclaves depend on the key distribution.

## 🗂️ Project Structure

| Folder | Content |
|---|---|
| `Rya_Example/` | Single-weaver examples of OHIST and OALLOC. `Example_with_Visualization` prints every step; `Example_NO_Visualization` runs the same code without the prints. |
| `Rya_Jobs/` | The full Rya protocol in Apache Spark (local mode) with the reducer jobs: histogram, global sort, global and per-key median, inverted index, PageRank. Runs natively, in Gramine-direct or in Gramine-SGX. |
| `Python_Generate_Data/` | Synthetic CSV inputs with uniform (`random`), skewed (`identical`) and fixed-popularity (`identicalX%`) key distributions. |
| `Datasets/` | Download and preprocessing scripts for the real datasets: NYC Taxi, Enron Email, Pokec. |
| `Client_Data_Process/` | Trusted-client tool: maps the keys to integers `0 .. k-1` before the run and maps the results back afterwards. |
| `Experiment_Clusters/` | Multi-node experiments: the cluster setup notes (`rya-9nodes.txt`, `experiment.txt`) and scripts (`Clusters_Setup/`), Rya alone (`Rya_Jobs_Clusters/`), the comparison of the four systems (`4Arms_All_Together_Clusters/`) and the baselines (`Baseline_*_Jobs_Clusters/`). |
| `Experiment/` | Single-machine experiments: micro-benchmarks (`Microbenchmark_OHIST`, `Microbenchmark_OALLOC`, `Sort+Align_vs_SODA`), side channels (`Memory_Access_Patterns`, `Timing_Side_Channels`), local baselines (`Baseline_*`) and tests of the oblivious primitives (`ObliviousPrimitives`). |
| `Experiment_Result/` | The data and plotting scripts of the paper's evaluation figures (Figs. 4-8), and the source of each number quoted in the paper's text. |

Every folder has its own README with the details.

### ⚠️ Input Data Format
Rya computes on **integer keys from 0 to numUniqueKeys - 1**. If the key column holds strings, or integers outside this range, run `Client_Data_Process` first:
* **PreProcess** (`MODE=PRE`): maps the keys to integers (`_Rya_Input.csv`) and writes the secret key mapping (`_Rya_Mapping.csv`), which stays on the client.
* **AfterProcess** (`MODE=AFTER`): maps the integer keys of the server's output back to the original keys with `_Rya_Mapping.csv`.

## ⚙️ Environment
To ensure the Rya protocol runs smoothly and avoids reflective access issues or serialization errors, please ensure your environment matches the following verified versions:
* **Java:** OpenJDK 17
* **Scala:** 2.12
* **SBT:** 1.12.5
* **Apache Spark:** 3.2.2
* **TEE:** Gramine SGX (Tested with direct and sgx modes)

`Experiment_Clusters/Clusters_Setup/` has the scripts that install them on Ubuntu: `00-install-prereqs.sh` (OpenJDK 17, sbt, Spark 3.2.2) and `02-setup-sgx-gramine.sh` (SGX runtime, Gramine).

## 💡 Recommended Workflow

1. **Learn how Rya works: `Rya_Example`.** Run `Example_with_Visualization/OHIST` and `Example_with_Visualization/OALLOC` with `sbt run` on the small `Weaver_0.csv`. They print every step of OHIST (labelling, bin-and-sum, alignment) and of OALLOC (Next-Fit, how the security parameter `LAMBDA` sets the number of pairs per weaver and reducer `C(lambda)`, the dummies, the oblivious sort and the partitions). `Example_NO_Visualization` runs the same code without the prints.
2. **Test locally: `Python_Generate_Data` + `Rya_Jobs`.** Generate a small input with `Python_Generate_Data/generate_data_benchmark.sh` (e.g. `random_2^20Rows_2^14Keys_2Cols.csv`), set `INPUT_DIRECTORY`, `INPUT_FILES` and `KEY_COLUMN_NAMES` (one per file) in `Rya_Jobs/run_Rya_Jobs.sh` and run it with `EXEC_MODE="native"`, `REPETITIONS="1"` and `CHECK_CORRECTNESS="true"` (which verifies the output of the protocol and of every job). `Rya_Jobs/TEST_Rya_Jobs.sh` is a version of `run_Rya_Jobs.sh` with these settings already made (one input, four workers, all reducer jobs): set its `INPUT_DIRECTORY`, `INPUT_FILES` and `KEY_COLUMN_NAMES` and run it. The options (`OALLOC_SECURITY`/`LAMBDA`, `BITONIC_VERSION`, `SAMPLING`, ...) are explained in `Rya_Jobs/README_Rya_Jobs.md`.
3. **Prepare the real datasets: `Datasets` + `Client_Data_Process`.** Download and process NYC Taxi, Enron Email and Pokec as described in `Datasets/README_Datasets.md`, convert them into Rya inputs (`_Rya_Input.csv`) with the PreProcess mode of `Client_Data_Process`, and cut inputs of power-of-two sizes with `Datasets/get_first_power_of_2_data.sh`.
4. **Set up the cluster: `Experiment_Clusters`.** Follow `rya-9nodes.txt` to reserve the nodes on Chameleon Cloud, connect them and install Java, sbt, Spark, SGX and Gramine on every node (scripts in `Clusters_Setup/`). Then follow `experiment.txt` to deploy the Spark configuration and the enclaves, distribute the datasets and run the experiments.
5. **Run on the cluster.** Use `Experiment_Clusters/Rya_Jobs_Clusters` to run Rya alone (`run_Rya_Jobs_Clusters.sh`, or `run_Rya_Jobs_Clusters_Loops.sh` / `run_Rya_Jobs_Clusters_Scaling.sh` for series of runs), or `Experiment_Clusters/4Arms_All_Together_Clusters` for the full experiment, which runs native Spark, Weave, Rya and Opaque with identical settings (`run_4Arms_All_Together_Clusters_Loops.sh`; `run_4Arms_Rya_Only.sh` re-runs only Rya).
6. **(Optional) See the leakage that Rya fixes.** `Experiment/Memory_Access_Patterns` records memory-access heatmaps with DAMON: Weave's hash-map histogram and allocation access memory differently for skewed and uniform inputs, Rya's OHIST and OALLOC do not. `Experiment/Timing_Side_Channels` measures the per-step and per-worker execution times of Weave and Rya as the popularity of the most frequent key grows.

## 📄 Citation
If you use Rya, please cite our paper. The volume, pages and DOI will be added once PVLDB publishes it.

```bibtex
@article{liu2027rya,
  author  = {Xiaoqi Liu and Xiaoguang Wang and Anrin Chakraborti},
  title   = {{Rya}: Doubly Oblivious Distributed Data Analytics},
  journal = {Proceedings of the VLDB Endowment},
  year    = {2027},
  note    = {To appear}
}
```
