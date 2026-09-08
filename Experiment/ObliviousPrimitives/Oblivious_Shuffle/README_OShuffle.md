# Rya: Fast Fully Oblivious Compaction and Shuffling

This repository aims to test the Scala implementation of the algorithms presented in the paper **"Fast Fully Oblivious Compaction and Shuffling"** (CCS '22). 

## 🚀 Features
* **`OCOMPACT` (Oblivious Compaction):** An $O(N \log N)$ algorithm that obliviously moves all "marked" elements to the front of an array while strictly preserving their relative order.
* **`OSHUFFLE` (Oblivious Recursive Shuffling):** A fully oblivious shuffling algorithm with $O(N \log^2 N)$ complexity. It avoids the heavy random tag allocation overhead of traditional sorting networks, making it exceptionally fast on large datasets.
* **`BitonicShuffle` (Baseline):** Classic Bitonic Sort-based shuffle. It uses 64-bit random tags and symmetric memory read/writes (simulating x86 `CMOV` instructions) to prevent branch-shadowing attacks on the JVM.


## ⚙️ Configuration
Benchmark parameters can be easily adjusted in the `build.sbt` file via `javaOptions`:

```sbt
javaOptions ++= Seq(
  "-DWARMUP_SIZE=131072",  // Warmup with 2^17
  "-DWARMUP_LOOPS=5",      // Repetition for warmups

  "-DMIN_POWER=19",        // Start testing from N = 2^19
  "-DMAX_POWER=24",        // End testing at N = 2^24
  "-DITERATIONS=3",        // Number of test runs per N for averaging
  
  // Test specific custom dataset sizes.
  "-DEXTRA_TESTS=1000000,10000000,100000000"
)
```
