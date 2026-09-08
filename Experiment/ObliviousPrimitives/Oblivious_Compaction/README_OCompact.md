# Oblivious Compaction Benchmark

An experimental evaluation and high-performance implementation analyzing data-oblivious data compaction primitives.

### Algorithms
* **ORCompact** originates from the paper *"Fast Fully Oblivious Compaction and Shuffling"* by Sajin Sasy, Aaron Johnson, and Ian Goldberg
* **TightCompact** originates from the paper *"Data-Oblivious External-Memory Algorithms for the Compaction, Selection, and Sorting of Outsourced Data"* by Michael T. Goodrich

### ORCompact (Recursive Compaction)
`ORCompact` breaks the input matrix down by segregating it into a right side (the largest possible suffix whose dimension is a power of two) and a left remainder side. It recursively handles the remaining items, computes the metadata population bounds, and executes a systematic sequence of oblivious parallel swaps.
* **Algorithmic Time Complexity:** $O(n \log n)$
* **Oblivious Swap Bounds:** Approximately $\approx \frac{n}{2} \log_2 n$ operations.
* **Input Constraints:** **Natively supports arbitrary array dimensions ($N$)**. It does not require padding to a power-of-two grid, allowing it to bypass unneeded data allocations.

### TightCompact (Butterfly Network Routing)
`TightCompact` sets up a matrix topology resembling a butterfly network with $\log_2 N$ evaluation layers. Each node tests destination targets derived via data-oblivious scans and switches elements across dynamically updating routes.
* **Algorithmic Time Complexity:** $O(n \log n)$
* **Oblivious Swap Bounds:** Requires $\ge (\log_2 n - 2)n$ operations. This theoretical floor means it performs roughly **2× more oblivious swaps** compared to `ORCompact`.
* **Input Constraints:** Historically **strictly constrained to power-of-two array dimensions ($N = 2^k$)**. Non-power-of-two metrics break the cross-layer index routing maps, causing system faults or unaligned boundaries.

### Benchmark Parameters (`build.sbt`)
* **`-Xmx12G` / `-Xms6G`**: Sets the maximum (12GB) and initial (6GB) JVM heap memory. This is crucial for preventing `OutOfMemoryError` when allocating massive arrays (e.g., $2^{24}$ elements).
* **`-DMIN_POWER=18` / `-DMAX_POWER=24`**: Defines the exponent boundaries for the standard power-of-two benchmark loop (testing sizes from $2^{18}$ up to $2^{24}$).
* **`-DVALID_RATIO=0.33`**: Controls the data density. A value of 0.33 means approximately 33% of the array will contain valid keys, while the rest will be initialized as dummies.
* **`-DREPETITIONS=2`**: Specifies that each experiment size should be run 2 times. The final reported timing is the average of these runs, which helps smooth out JIT compilation noise or system interruptions.
* **`-DEXTRA_TEST=100000,1000000,10000000`**: Injects arbitrary, non-power-of-two problem sizes into the benchmark pipeline to explicitly test the dynamic padding overhead of `TightCompact` against `ORCompact`.

Run the benchmark by **sbt run**


