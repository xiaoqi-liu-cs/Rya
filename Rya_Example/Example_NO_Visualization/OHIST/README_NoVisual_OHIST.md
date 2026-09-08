# Oblivious Histogram Creation (OHIST)
*(Part of `Rya_Example_NO_Visualization`)*

**Note: This is the high-performance, Big Data production version.** All visualizations and step-by-step console printouts have been stripped out to ensure maximum execution speed during large-scale benchmarks. You can try `/Rya/Example_with_Visualization/OHIST` project to understand how the OALLOC works with detailed visulization.

## ⚠️ Important: Input Data Format constraint
This module parses structured CSV files but extracts and computes STRICTLY on **`Int` keys (from 0 to numUniqueKeys)** specified by configuration. If the raw dataset contains  **String Keys** or **Integer Keys that don't fulfill the requirement of (from 0 to numUniqueKeys)**, you MUST first run `Step0_Client_Data_Process` to map the strings keys to integer keys. 

### Algorithms Inside
* **OHIST, OLABEL, OBINSUM, OCNT**: Implemented following the formal Rya paper specifications.
* **OALIGN**: Safely aligns distributed, sparse counts into a unified global histogram.
* **OSORT**: Provides 3 options: **Bitonic Sort** (default) and **Oblivious Bucket Sort**, **Strict Oblivious Bucket Sort**.

## Output Files
If your `INPUT_FILE=Weaver_0.csv`, the system generates:
- `Weaver_0_hist.csv` (The finalized integer histogram for this weaver's queue)

## Quick Start
Modify the parameters in `build.sbt`:
```scala
// Configure OSORT Algorithm: 
//     1. "bitonic" for standard Bitonic Sort (O(nlog^2n))
//     2. "bucket" for Bucket Oblivious Sort where the final step Butterfly Network are assumed to be done locally (O(6nlogn))
//     3. "bucket_strict" for Strict Bucket Oblivious Sort where the final step of Butterfly Network
//        ultilizing Oblivious Compaction and Oblivious Shuffle to avoid "local computation" (O(6nlogn + nlog^2n))
//
// Configure OCOMPACT Algorithm: 
//     1. "orcompact" for ORCompact from Sasy's https://eprint.iacr.org/2022/1333.pdf
//     2. "tight" for Tight Order-Preserving Compaction form Goodrich's https://arxiv.org/pdf/1103.5102
//
// Configure Batch Size (k): e.g., 4, 8, 16... (Should be the # of unique intermediate keys (defined in Rya paper by (k)))
//     Default set to "numUniqueKeys", thus it will be calculated by the program automatically. 
//     You can also set it manually, or "numUniqueKeys/10", "numUniqueKeys/100"
//     but notice that:
//     1. Bin-and-Sum requires >= 2 items to form a bucket pair. (BATCH_SIZE must >= 2)
//     2. If BATCH_SIZE >= input size ($N). Only 1 partial batch will be processed, and the algorithm will be very slow.
//     3. If BATCH_SIZE < number of unique keys ($numUniqueKeys). Keys will be split across multiple batches (valid but less efficient).

javaOptions ++= Seq(
  "-DSORT_ALGO=bitonic",       // Choose from "bitonic", "bucket", and "bucket_strict".
  "-DOCOMPACT_ALGO=orcompact", // Choose from "orcompact" and "tight", "orcompact" is tested to be faster.
  "-DBATCH_SIZE=numUniqueKeys",
    
  "-DINPUT_FILE=Weaver_0.csv", // You can also try Enron_Email from /Datasets & /Step0 or simulation data from /Python_Generate_Data
  "-DKEY_COLUMN_NAME=From" // Selected key column for Input
)
```
Then run the program by **sbt run**
