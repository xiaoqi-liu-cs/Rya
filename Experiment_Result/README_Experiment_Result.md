# Experiment Results of the Paper

Data and plotting scripts of the paper's evaluation figures (Figs. 4-8) and of the measured numbers quoted in its text. Every CSV is the unmodified output of the experiment harnesses in `Experiment/` and `Experiment_Clusters/`.

## Reproducing the Figures
Requirements: Python 3 with `numpy` and `matplotlib` (the figures in this folder were made with Python 3.13, numpy 2.3.5 and matplotlib 3.11.2). Run each script from its own folder; it writes the figure (`.pdf`, the version in the paper, and `.png`) next to itself.

| Paper | Script (run in its folder) | Data | Figure |
|---|---|---|---|
| Fig. 4 | `Microbenchmark/paper_plot_Microbenchmark_Combined_SCD_AfterOLF.py` | `benchmark_OHIST.csv` (a, b), `benchmark_OALLOC.csv` (c), `benchmark_SODA_Final.csv` (SODA at k = 2^20 and k = 2^14); the script also reads `benchmark_SODA.csv` | `Microbenchmark_Combined_SCD_AfterOLF_SODA_k20_k14.pdf` |
| Fig. 5 | `E2E_RealDatasets_Clusters/E2E_MapReduce_Jobs/paper_plot_Figures_Sampling_k=n_HistCt_Versions.py` | `NativeSpark.csv`, `Weave.csv`, `Rya.csv`, `Opaque-OsortWhole.csv` (`Opaque-IntraSort.csv` is loaded but not drawn), `Rya-Sampling-k=n.csv`, `Weave-Sampling.csv`, `run_overrides.csv` | `Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT_Sampling_k=n_HistCt=histogram-k=n.pdf` |
| Fig. 6 | the same run as Fig. 5 | the same | `Figure1_NoReducerJob_Enron_vs_NYTaxi_OnlyOpaqueOSORT_Sampling_k=n.pdf` |
| Fig. 7 | `E2E_RealDatasets_Clusters/E2E_MapReduce_Shuffle_Trend/paper_plot_All_Together_Trend_Sampling_k=n.py` | the five per-system CSVs of that folder, `Rya-Sampling-k=n.csv`, `Weave-Sampling.csv` | `Trend_E2E_NoOpaqueQuicksort_Workers=32_LinearY_Sampling_k=n.pdf` |
| Fig. 8 | `Timing_Side_Channels/paper_plot_Timing_Combined_Paper.py` (imports `paper_plot_Timing.py`) | `Weave_per_worker.csv`, `Rya_per_worker.csv` | `Timing_Combined_Paper.pdf` |

The wrapper scripts execute their base scripts unchanged and only replace data in memory: Figs. 5 and 6 run `paper_plot_Figures_Sampling_k=n_HistCt_Versions.py` -> `paper_plot_Figures_Sampling_k=n.py` -> `paper_plot_Figure2_2x2_NYTaxi_11_5yr.py` -> `paper_plot_All_Together.py`; Fig. 7 runs `paper_plot_All_Together_Trend_Sampling_k=n.py` -> `paper_plot_All_Together_Trend.py`. The scripts also write variant figures that the paper does not use (the log-scale and five-system trends, the per-size breakdowns, the SODA comparison at k = 2^16, Fig. 5 with the exact k-slot histogram); they are not kept in this folder.

## Data
* **End-to-end jobs (Figs. 5-7):** one CSV per system from the cluster runs of `Experiment_Clusters/4Arms_All_Together_Clusters`. Enron and Pokec come from `Rya-Sampling-k=n.csv` and `Weave-Sampling.csv` (`SAMPLING=true`, `BETA=0.01`, the setting for an unknown number of keys; the HistCt cell of Enron is the `histogram-k=n` job); NY Taxi comes from `Rya.csv` and `Weave.csv`. A bar is the median of the three measured runs (the warm-up run is excluded), and its error bar spans the fastest and the slowest run. `run_overrides.csv` lists the baseline cells (never Rya) whose three runs span more than 10% of the median; there the warm-up run replaces the outlier, in memory only. Fig. 7 plots the median run.
* **Micro-benchmarks (Fig. 4):** single-machine runs of `Experiment/Microbenchmark_OHIST` and `Experiment/Microbenchmark_OALLOC`, one point per configuration from its `Median` row. SODA is the authors' released Sort-Count-Distribute, ported to the harness of `Experiment/Sort+Align_vs_SODA` and run on one node without Spark.
* **Execution time (Fig. 8):** `Experiment/Timing_Side_Channels`, four workers, per-key median, 2^27 records and 2^20 keys, one warm-up and five measured runs per input. A bar is the median of the five runs; its error bar spans the middle three.

## Numbers Quoted in the Text
| Text | Source |
|---|---|
| Sec. 6.1: OHIST takes less than 200 s up to 2^28 pairs and outperforms SODA up to 2^20 keys | the data of Fig. 4 |
| Sec. 6.1: OALLOC takes about 4 s for a million pairs | `Microbenchmark/benchmark_OALLOC.csv` (2^20 pairs, `Median`: 4.1 s) |
| Footnote 2: the doubly-oblivious index (EnigMap) takes 31 s to initialize for 1 million keys and 7500 s for 16 million updates, OHIST 12 s | `Microbenchmark/benchmark_EnigMap_HIST.csv` (SGX, `Median` rows: `EnigMapInitialize` 31.4-31.7 s for 2^20 keys, `RecordUpdates` 7555.7 s for 2^24 records) and `Microbenchmark/benchmark_OHIST.csv` (2^24 records, 2^20 keys, `Median`: 12.4 s) |
| Sec. 6.2: the ratios between the systems (shuffle, jobs, I/O) | the data of Figs. 5-7 |
| Sec. 6.2, "Execution time": the per-step and per-reducer times | the data of Fig. 8 |
