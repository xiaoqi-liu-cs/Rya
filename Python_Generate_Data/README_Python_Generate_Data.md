# Data Generation Pipeline 

## Purpose
This directory contains a suite of Python scripts designed to generate structured `.csv` input files with configurable column sizes and drastically different data distributions. 

**Data Benchmark**: Generates files based on a strict **number of rows**, useful for standardized performance benchmarking (/experiments/benchmark). Refer to the Experiment-Benchmark section in our paper. 
**Timing Check**: Generates benchmark files with precise percentage-based identical distributions. The current 2^26-row timing campaign uses 5% through 45%, plus 49%, so both Rya and Weave can use alpha 2.0. See [the timing experiment README](../Experiment/Timing_Side_Channels/README_Timing_Side_Channels.md).

## Data Format
All data is now strictly generated in CSV format. You can control the number of columns via `NUM_COLUMNS`.
```csv
column0,column1
1542,88392
881,10222
...
```

## Data Generated Datasets (Also for Obliviousness Check)
The `generate_data_benchmark.py` generator creates files of exactly the same data size:
1. `identical`: Highly skewed. Filled with a fixed integer, except for initial seeding to ensure the domain $[0, numUniqueKeys-1]$ is completely covered.
2. `identical+random`: Split distribution. The first half is a repeated integer, while the second half contains uniformly random integers.
3. `random`: Uniform distribution. Completely random integers across the domain.
4. `identicalX%` (e.g., `identical20%`, `identical50%`): **(Used in Timing Check)** Generates exactly *X%* of rows with a fixed identical integer. The remaining rows are purely random integers that strictly exclude the fixed integer, guaranteeing mathematically exact percentages.
Note: To achieve EXACT byte matching without breaking the CSV integrity (e.g., cutting 1000 into 10), the oblivious script pads the final row with blank spaces. These spaces are ignored by standard CSV parsers.
* **Strict Key Coverage Guarantee**: The scripts employ a shuffled pre-seeding injection. Regardless of the distribution, the exact NUM_UNIQUE_KEYS will ALWAYS be present perfectly within the generated file, without sacrificing statistical randomness.


## Usage
Run the specific Bash wrapper depending on your testing goals:
* To generate a SINGLE row-based file for Benchmarks: `./generate_data_benchmark.sh`
* To generate an **ENTIRE SUITE of row-based files (Scaling Tests)**: `./generate_data_benchmark_all.sh`
 - (⚠️ EXTREME WARNING: This batch script loops through massive configurations up to 500 million rows. It will generate dozens of files and consume MASSIVE storage space. Ensure your environment has sufficient disk space before executing.)
* To generate exactly matched files for Obliviousness tests: `./generate_data_obliviousness_check.sh`
* To generate a SINGLE timing check file with precise percentages and correctness validation: `./generate_data_timing_check.sh`
* To generate the selected 2^26-row, 2^20-key timing suite (`random`, 5%-45% in steps of 5%, and 49%): for a fixed Row/Key pair: `./generate_data_timing_check_all.sh`

## Configuration
You can easily adjust the parameters inside the Bash scripts:
 - For `NUM_ROWS`: Supports both standard (100000) and power of 2 ("2^20").
* `NUM_COLUMNS`: Adjust the width of the CSV file.
* `NUM_UNIQUE_KEYS`: The domain of integers to pick from.
 -  For `NUM_UNIQUE_KEYS`: Supports both standard (100000) and power of 2 ("2^20").
* `DISTRIBUTION`: Can be `identical`, `identical+random`, or `random`. **Supports specific percentages like `identical20%` for timing.**
* `FIXED_INT`: The specific integer to repeat for the highly skewed test cases. It is set to `"default"` automatically to match `num_unique_keys/10`. This prevents huge row-count disparities between the identical and random datasets of the same byte size, as it matches the average digit length of the randomly generated numbers. You can also explicitly assign an integer value.
* `CHECK_CORRECTNESS`: (Specific to Timing scripts) A boolean toggle (`true`/`false`). When enabled, the script uses `awk` to automatically scan the newly generated CSV file and verify if the exact expected number of identical rows was generated.

## Directory Structure
Output files are saved to `/data_benchmark/`.

## Generated Datasets Naming Convention
The scripts automatically encode the distribution, size/rows, and unique keys domain directly into the filename.
* Benchmark: `{DISTRIBUTION}_{NUM_ROWS}Rows_{NUM_UNIQUE_KEYS}Keys.csv`.csv` (e.g., `identical_10mRows_10kKeys.csv` or `identical_2^20Rows_2^10Keys_2Cols.csv`)
