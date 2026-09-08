# Oblivious Balanced Allocation (OALLOC)
*(Part of `Rya_Example_with_Visualization`)*

**Note: This is the detailed visulization version.** to help researchers better understand how the OALLOC works. You can try `/Rya/Example_NO_Visualization/OALLOC` project for big-data process.

## ⚠️ Important: Input Data Format constraint
This module parses structured CSV files but extracts and computes STRICTLY on **`Int` keys (from 0 to numUniqueKeys)** specified by configuration. If the raw dataset contains  **String Keys** or **Integer Keys that don't fulfill the requirement of (from 0 to numUniqueKeys)**, you MUST first run `Step0_Client_Data_Process` to map the strings keys to integer keys. 

## Algorithms Evaluated
1. **Baseline Method (EnigMap Router)**: 
   Puts ALL `<key, reducer>` assignments into a massive EnigMap. Every record performs a full ORAM search. The system then pads with Dummies, tags the array, and utilizes an Oblivious Sort (OSORT) on the massive Records payload based on the Tag to route data correctly.

2. **OALLOC Method**: 
   A revolutionized approach that relies on Next-Fit and OSORT by key.

## Correctness Verification
The benchmark includes an automatic verification module (`CHECK_CORRECTNESS`) that ensures:
1. **Conservation**: Total real records routed == total original input records.
2. **Atomicity (No Split)**: All records sharing the same key are strictly routed to the **same** Reducer.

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
  "-DSHUFFLE_ALGO=orshuffle",   // Used when SORT_ALGO=bucket_strict
  "-DOCOMPACT_ALGO=orcompact",  // Choose from "orcompact" and "tight", "orcompact" is tested to be faster.
  
  // Configuration for EnigMap
  "-DPAGE_SIZES=8192",
  
  "-DALPHA=1.5",  // For the current Weaver, each Reducer will receive: n_r = alpha * n_w/r
  "-DNUM_REDUCERS=3",
  "-DNUM_WEAVERS=3",
  
  "-DINPUT_FILE=Weaver_0.csv",
  "-DKEY_COLUMN_NAME=column0",
  "-DHIST_FILE=Weaver_0_hist.csv",
  
  "-DCHECK_CORRECTNESS=true" // CheckCorrectness?
)
```
Run by
```bash
sbt run
```
