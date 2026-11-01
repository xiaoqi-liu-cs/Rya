# Oblivious Balanced Allocation (OALLOC)
*(Part of `Rya_Example_NO_Visualization`)*

**Note: This is the high-performance, Big Data production version.** All visualizations and step-by-step console printouts have been stripped out to ensure maximum execution speed during large-scale benchmarks. You can try `/Rya/Example_with_Visualization/OALLOC` project to understand how the OALLOC works with detailed visulization.

## ⚠️ Important: Input Data Format constraint
This module parses structured CSV files but extracts and computes STRICTLY on **`Int` keys (from 0 to numUniqueKeys)** specified by configuration. If the raw dataset contains  **String Keys** or **Integer Keys that don't fulfill the requirement of (from 0 to numUniqueKeys)**, you MUST first run `Step0_Client_Data_Process` to map the strings keys to integer keys.

## Histogram Generation & Simulation
In this specific testing module, the **Global Histogram** is simulated. The system dynamically reads the `INPUT_FILE` to compute the **Local Histogram**, and then simulates the global histogram by multiplying the local frequencies by `NUM_WEAVERS`. 

**In the actual Rya protocol implementation:** The Local and Global Histograms are formally securely computed utilizing the **OHIST** (Oblivious Histogram), where all Weavers broadcast and securely aggregate their Local Histogram.

## Algorithms Evaluated
1. **Baseline Method (EnigMap Router)**: 
   Puts ALL `<key, reducer>` assignments into a massive EnigMap. Every record performs a full ORAM search. The system then pads with Dummies, tags the array, and utilizes an Oblivious Sort (OSORT) on the massive Records payload based on the Tag to route data correctly.
   **⚠️ Performance Note for Big Data:** When handling large-scale datasets, the EnigMap baseline is severely bottlenecked by the ORAM Search phase (Root-to-Leaf traversal for every single record). It is exponentially slower than OALLOC. We have provided a `SKIP_ENIGMAP` flag in `build.sbt` to bypass this baseline during massive scalability tests.

2. **OALLOC Method (Metadata Aligned Router)**: 
   A revolutionized approach that relies on Next-Fit and OSORT by key.

## Security Parameter (`OALLOC_SECURITY`, `LAMBDA`)
* `OALLOC_SECURITY="lambda"` (default, paper Alg. 5 L2 and Thm. 5.4): with `n_r = ceil(ALPHA * n / r)`,
  `s(lambda) = sqrt(4 * lambda * n_r / w) + 2 * lambda` and `C(lambda) = ceil(n_r / w + s(lambda))`, every weaver sends exactly
  `C(lambda)` pairs to every reducer: its `RealCnt[z]` real pairs plus `D_Arr[z] = C(lambda) - RealCnt[z]` dummies keyed by
  `LastKey[z]` (Alg. 5 L15-18). A weaver with `RealCnt[z] > C(lambda)` aborts (Alg. 5 L12-13); by Thm. 5.4 this happens with
  probability at most `2^-lambda` (for `ALPHA >= 2` and `LAMBDA >= ln(w * r)`). Every partition then has exactly `C(lambda)` pairs,
  whatever the keys.
* `OALLOC_SECURITY="off"`: the previous padding, `n_r - C_z` coin flips per reducer `z`, each adding a dummy with probability `1/w`
  (as the EnigMap baseline).
* `LAMBDA` (default 20, as in the experiments). On a toy input such as `Weaver_0.csv`, `n_r / w` is a few pairs, so `C(lambda)` is
  mostly `2 * lambda` and every partition is mostly dummies; `-DLAMBDA=3` (at least `ln(w * r)`) gives small partitions.

## Correctness Verification
The benchmark includes an automatic verification module (`CHECK_CORRECTNESS`) that ensures:
1. **Conservation**: Total real records routed == total original input records.
2. **Atomicity (No Split)**: All records sharing the same key are strictly routed to the **same** Reducer.
3. **Shape** (OALLOC, `OALLOC_SECURITY="lambda"`): every partition holds exactly `C(lambda)` pairs (Check 5).

## Quick Start
Modify the parameters in `build.sbt`:
```scala
// --- OALLOC Configurations ---
// Configure OSORT Algorithm: 
//     1. "bitonic" for standard Bitonic Sort (O(nlog^2n))
//     2. "bucket" for Bucket Oblivious Sort where the final step Butterfly Network are assumed to be done locally (O(6nlogn))
//     3. "bucket_strict" for Strict Bucket Oblivious Sort where the final step of Butterfly Network
//        ultilizing Oblivious Compaction and Oblivious Shuffle to avoid "local computation" (O(6nlogn + nlog^2n))
//
// Configure OSHUFFLE Algorithm: (Used only when set OSORT=bucket_strict) 
//     1. "bitonic" for standard Bitonic Shuffle
//     2. "orshuffle" for ORShuffle from Sasy's https://eprint.iacr.org/2022/1333.pdf
//
// Configure OCOMPACT Algorithm: 
//     1. "orcompact" for ORCompact from Sasy's https://eprint.iacr.org/2022/1333.pdf
//     2. "tight" for Tight Order-Preserving Compaction form Goodrich's https://arxiv.org/pdf/1103.5102
// 
// NUM_REDUCERS: Number of reducers (r) for the Allocation phase
// ALPHA: Load balancing factor from paper
// INPUT_FILE: The CSV assigned to the specific Weaver
// KEY_COLUMN_NAME: Ensure this matches the key column header in your CSV

javaOptions ++= Seq(
  "-Xmx8G",  // Xmx: Increase the memory limit of JVM
  
  // Configuration for Oblivious Primitives
  "-DSORT_ALGO=bitonic",        // Choose from "bitonic", "bucket", and "bucket_strict".
  "-DSHUFFLE_ALGO=orshuffle",   // Used only when SORT_ALGO=bucket_strict
  "-DOCOMPACT_ALGO=orcompact",  // Choose from "orcompact" and "tight", "orcompact" is tested to be faster.
  
  // Configuration for EnigMap
  "-DPAGE_SIZES=8192",
  
  "-DALPHA=1.5",  // For the current Weaver, each Reducer will receive: n_r = alpha * n_w/r
  // OALLOC security parameter (paper Alg. 5, Thm. 5.4), OALLOC only:
  //   "lambda" (default) every weaver sends C(lambda) = ceil(n_r/w + sqrt(4*lambda*n_r/w) + 2*lambda) pairs to every
  //            reducer, C(lambda) - RealCnt of them dummies; "off" keeps the previous coin-flip padding.
  "-DOALLOC_SECURITY=lambda",
  "-DLAMBDA=20",  // statistical security parameter; on a toy input C(lambda) is mostly 2*lambda (try 3 to see small partitions)
  "-DNUM_REDUCERS=3",
  "-DNUM_WEAVERS=3",
  
  "-DINPUT_FILE=random_2^20Rows_2^18Keys_2Cols.csv",
  "-DKEY_COLUMN_NAME=column0",
  
  //"-DINPUT_FILE=Weaver_0.csv",  // You can also try Enron_Email from /Datasets & /Step0 or simulation data from /Python_Generate_Data
  //"-DKEY_COLUMN_NAME=column0",  // Selected key column for Input
  
  "-DCHECK_CORRECTNESS=true", // CheckCorrectness?
  "-DSKIP_ENIGMAP=false"      // Set to true to skip the Baseline (EnigMap) method.
)
```
Run by
```bash
sbt run
```
