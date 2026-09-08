# Bucket Oblivious Sort

This repository contains the Scala implementation of the highly efficient privacy-preserving algorithms presented in the paper **"Bucket Oblivious Sort: An Extremely Simple Oblivious Sort"** By leveraging Butterfly Routing Networks and Dummy Element padding, this implementation bridges the gap between hardware-level secure enclave (e.g., Intel SGX) constraints and high-level JVM performance.

## 🚀 Features
* **`BucketOSort` (Local Bucket Oblivious Sort):** A highly scalable $O(N \log N)$ oblivious sorting algorithm. It routes elements into buckets through a $\log B$-layer butterfly network using Oblivious Random Bin Assignment. Our Scala implementation features a completely **1D flattened array structure** and custom **`oSwap` primitives** to guarantee strictly sequential memory access, completely eliminating branch-shadowing and memory-trace side-channel leaks on the JVM during the routing phase.
* **`StrictBucketOSort` (Strict Fully Oblivious Version):** An enhanced, end-to-end fully oblivious variant that integrates **`ORCOMPACT`** and **`ORSHUFFLE`** (based on the paper *"Fast Fully Oblivious Compaction and Shuffling"*). While the standard BucketOSort assumes unobservable "local memory" for extracting dummy elements and shuffling within buckets, this strict version guarantees absolute obliviousness.
* **`BitonicSort`:** The classic $O(N \log^2 N)$ oblivious sorting network used as a robust baseline. It utilizes symmetric memory read/writes (simulating hardware `CMOV` instructions) to enforce data-independent execution.

## ⚙️ Configuration
Benchmark parameters can be easily adjusted in the `build.sbt` file via `javaOptions`. The framework is designed to test massive datasets (e.g., $N = 2^{24}$ and beyond) to demonstrate the asymptotic superiority of BucketOSort over BitonicSort, as well as the concrete overhead of strict obliviousness.

```sbt
javaOptions ++= Seq(
  "-DWARMUP_SIZE=131072",  // Warmup with 2^17 elements
  "-DWARMUP_LOOPS=5",      // Repetitions for JVM JIT compiler warmup

  "-DMIN_POWER=19",        // Start testing from N = 2^19
  "-DMAX_POWER=24",        // End testing at N = 2^24
  "-DITERATIONS=3",        // Number of test runs per N for averaging
  "-DCHECK_CORRECTNESS=true", // Verify ascending order correctness before benchmarking
  
  // Test specific custom dataset sizes
  "-DEXTRA_TESTS=1000000"
)
```
Run by "sbt run".

## Result
We observe that: In the range of $2^{24}$ to $2^{27}$, although Bucket Oblivious Sort has a time complexity of $O(N \log N)$—compared to Bitonic Sort's $O(N \log^2 N)$—Bitonic Sort still outperforms Bucket Sort. This is because, within the JVM (Java Virtual Machine) architecture, the constant-factor penalty associated with memory access (specifically, being *Memory Bandwidth Bound*) outweighs the theoretical algorithmic complexity. 
* **Extreme Cache Locality**: Bitonic Sort's "Block-Stride" scanning pattern is highly optimized for modern CPUs. Its two pointers always move in the same direction, sliding forward sequentially; consequently, its L1/L2 cache hit rate approaches 100%. In contrast, although Bucket Sort involves fewer comparisons (approximately 800 million, versus Bitonic Sort's 10.9 billion), its "butterfly network" structure requires reading data from a large primary array, writing it to temporary local arrays (localA or localB), and then writing it back to the *next* array using `System.arraycopy`. The pointers constantly jump back and forth between distinct memory blocks; this directly leads to a skyrocketing cache miss rate and results in the memory bus becoming saturated with frequent copy operations. 
* **Random Number Generation Overhead**: During Bucket Sort's ORP phase, a cryptographically secure random tag (`rand.nextInt(bCount)`) must be generated for every single element. With datasets containing tens of millions of elements, the process of generating these tens of millions of high-quality random numbers is, in itself, an extremely time-consuming operation. 
* **Underlying Scala/JVM Limitations**: In languages ​​like C or C++, Bucket Sort can be executed with exceptional speed through the use of direct pointer manipulation. However, within the Scala environment, the extensive allocation and copying of local arrays impose a significantly heavier burden of underlying system management overhead on Bucket Sort than they do on Bitonic Sort.
Thus we will use **Bitonic Sort** in our Rya protocol. We also provide the **BucketOSort** amd **BucketOSort (Strict Fully Oblivious Version)** option in our run srcipt.
