# Experiment Results of the Paper

This folder lets you redraw the evaluation figures of the paper (Figs. 4-8) from the measured data, and shows where each number quoted in the paper's text comes from. Every CSV file is the unmodified output of the experiments in `Experiment/` and `Experiment_Clusters/`.

## How to Redraw a Figure

You need Python 3 with `numpy` and `matplotlib` (the paper's figures were made with Python 3.13, numpy 2.3.5 and matplotlib 3.11.2). Go to the folder of the figure and run its script there, for example:

```bash
cd Microbenchmark
python3 paper_plot_Microbenchmark_Combined_SCD_AfterOLF.py
```

The script writes the figure into the same folder, as a `.pdf` (the version in the paper) and a `.png`. The sections below give, for each figure, the folder, the script and the output file, the data it reads, and what a bar or point shows.

## The Figures

### Fig. 4: CPU time of OHIST and OALLOC (micro-benchmarks)
* **Folder and script:** `Microbenchmark/`, `paper_plot_Microbenchmark_Combined_SCD_AfterOLF.py`
* **Output:** `Microbenchmark_Combined_SCD_AfterOLF_SODA_k20_k14.pdf`
* **Data:** `benchmark_OHIST.csv` (panels a and b), `benchmark_OALLOC.csv` (panel c) and `benchmark_SODA_Final.csv` (SODA at k = 2^20 and k = 2^14). The script also reads `benchmark_SODA.csv`.
* **Source:** single-machine runs of `Experiment/Microbenchmark_OHIST` and `Experiment/Microbenchmark_OALLOC`. SODA is the authors' released Sort-Count-Distribute, ported to the harness of `Experiment/Sort+Align_vs_SODA` and run on one node without Spark.
* **A point** is the `Median` row of one configuration.

### Figs. 5 and 6: end-to-end MapReduce jobs (Fig. 5) and shuffle time vs. number of workers (Fig. 6)
* **Folder and script:** `E2E_RealDatasets_Clusters/E2E_MapReduce_Jobs/`, `paper_plot_Figures_Sampling_k=n_HistCt_Versions.py` (one run draws both figures)
* **Output:** Fig. 5 is `Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT_Sampling_k=n_HistCt=histogram-k=n.pdf` and Fig. 6 is `Figure1_NoReducerJob_Enron_vs_NYTaxi_OnlyOpaqueOSORT_Sampling_k=n.pdf` (the file names do not follow the paper's figure numbers).
* **Data:** one CSV per system from the cluster runs of `Experiment_Clusters/4Arms_All_Together_Clusters`: `NativeSpark.csv`, `Weave.csv`, `Rya.csv` and `Opaque-OsortWhole.csv` (`Opaque-IntraSort.csv` is read but not drawn).
  * NY Taxi uses `Rya.csv` and `Weave.csv`.
  * Enron and Pokec use `Rya-Sampling-k=n.csv` and `Weave-Sampling.csv`, which were run with `SAMPLING=true` and `BETA=0.01`, the setting for an unknown number of distinct keys. The HistCt cell of Enron is the `histogram-k=n` job.
* **A bar** is the median of the three measured runs (the warm-up run is not counted). Its error bar goes from the fastest to the slowest run.
* **Outliers:** `run_overrides.csv` lists the baseline cells (never Rya) whose fastest and slowest runs differ by more than 10% of the median. In these cells the warm-up run replaces the outlier, only in memory while plotting; the CSV files are not changed.

### Fig. 7: shuffle time vs. number of key-value pairs
* **Folder and script:** `E2E_RealDatasets_Clusters/E2E_MapReduce_Shuffle_Trend/`, `paper_plot_All_Together_Trend_Sampling_k=n.py`
* **Output:** `Trend_E2E_NoOpaqueQuicksort_Workers=32_LinearY_Sampling_k=n.pdf`
* **Data:** the five per-system CSVs of the folder, plus `Rya-Sampling-k=n.csv` and `Weave-Sampling.csv`, from the same cluster runs as Figs. 5 and 6.
* **A point** is the median run.

### Fig. 8: per-worker CPU time vs. maximum key popularity
* **Folder and script:** `Timing_Side_Channels/`, `paper_plot_Timing_Combined_Paper.py`
* **Output:** `Timing_Combined_Paper.pdf`
* **Data:** `Weave_per_worker.csv` and `Rya_per_worker.csv`, from `Experiment/Timing_Side_Channels`: four workers run the per-key median job on 2^27 records with 2^20 distinct keys, with one warm-up and five measured runs per input.
* **A bar** is the median of the five runs. Its error bar covers the middle three.

## Notes on the Scripts
* Some scripts run other scripts of the same folder, so keep each folder complete. The outer script only replaces data in memory; the scripts it runs stay unchanged.
  * Figs. 5 and 6: `paper_plot_Figures_Sampling_k=n_HistCt_Versions.py` -> `paper_plot_Figures_Sampling_k=n.py` -> `paper_plot_Figure2_2x2_NYTaxi_11_5yr.py` -> `paper_plot_All_Together.py`
  * Fig. 7: `paper_plot_All_Together_Trend_Sampling_k=n.py` -> `paper_plot_All_Together_Trend.py`
  * Fig. 8: `paper_plot_Timing_Combined_Paper.py` imports `paper_plot_Timing.py`
* The scripts also write figures that the paper does not use: the log-scale and five-system trends, the per-size breakdowns, the SODA comparison at k = 2^16, and Fig. 5 with the exact k-slot histogram. They are not kept in this folder.

## Numbers Quoted in the Paper's Text
| Where | What the paper says | Source |
|---|---|---|
| Sec. 6.1 | OHIST takes less than 200 s up to 2^28 pairs and is faster than SODA up to 2^20 keys | the data of Fig. 4 |
| Sec. 6.1 | OALLOC takes about 4 s for a million pairs | `Microbenchmark/benchmark_OALLOC.csv`: 2^20 pairs, `Median` row, 4.1 s |
| Footnote 2 | The doubly-oblivious index EnigMap takes 31 s to initialize for 1 million keys and 7500 s for 16 million updates; OHIST takes 12 s | `Microbenchmark/benchmark_EnigMap_HIST.csv` (SGX, `Median` rows): `EnigMapInitialize` 31.4-31.7 s for 2^20 keys and `RecordUpdates` 7555.7 s for 2^24 records. `Microbenchmark/benchmark_OHIST.csv`: 2^24 records and 2^20 keys, `Median` row, 12.4 s |
| Sec. 6.2 | the ratios between the systems (shuffle, jobs, I/O) | the data of Figs. 5-7 |
| Sec. 6.2, "Execution time" | the per-step and per-reducer times | the data of Fig. 8 |
