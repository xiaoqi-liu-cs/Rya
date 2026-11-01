# Rya-Spark Integration

This repository integrates of the **Rya** protocol with Apache Spark. It provides a highly scalable, oblivious data processing pipeline designed to securely shuffle and distribute data from Mappers to Reducers within a distributed environment and Trusted Execution Environments (like Gramine SGX).

## Stages
* **Step 1: Uniformly Distribution (Mappers to Weavers):**
  Mappers randomly distribute their input records to independent "Weaver" partitions: every pair goes to the weaver an independent w-sided die picks (paper Sec. 5, Phase 1; one `SecureRandom` seed per run, `OALLOC.dice`), so a weaver holds n_w ~ Binomial(n, 1/w) pairs. We utilize Spark's `mapPartitions` to localize data processing. Each partition acts as an independent "Weaver."
* **Step 2: Rya OHIST (Oblivious Histogram Creation):**
  Executed locally on each Weaver. Each Weaver computes a local histogram of key frequencies using `OHIST`. Then, using Spark's `treeAggregate` and `broadcast` to efficiently securely share the local histograms and build a global histogram across the cluster.
* **Step 3: Rya OALLOC (Oblivious Balanced Allocation):**
  Executed locally on each Weaver (`OALLOC.scala`, paper Alg. 5). Based on the global histogram, each Weaver runs Next-Fit to assign the keys to Reducers (`LastKey`, and its own real pairs per reducer `RealCnt`, from its local histogram), pads every weaver-reducer pair with `C(lambda) - RealCnt[z]` dummy pairs keyed by `LastKey[z]`, OSORTs the reals and the dummies by key, and partitions the sorted list by key range (`LastKey[z-1] < key <= LastKey[z]`), so that every partition holds exactly `C(lambda)` pairs. After that, each Weaver use Spark's `partitionBy(new HashPartitioner(config.numReducers))` to physically send the data obtained from OALLOC from Weavers directly to the Reducers. Every weaver returns its `RealCnt` (from its Next-Fit); the master needs their sums (`real_counts`) only for Global Median, and then runs OALLOC's map stage first (`org.apache.spark.RyaMapStage`, i.e. `SparkContext.submitMapStage`; the reducer job reuses its shuffle output). The master never runs Next-Fit itself.
* **Step 4: Reducer-side Jobs:**
  Reducers receive the record batches from Weavers, decrypt them, and discard the fake records (DUMMY). Then each reducer will execute the Reducer Jobs and saving the results locally. Our implemented options: `histogram`, `globalsort`, `median`, `invertedindex`, and `pagerank`. Notice that since our main contribution is not Reducer-side Jobs, we are not 100% sure that all the codes are optimized. It's just give you a sense of how Rya + Spark works.

## Sampled Histogram for an Unknown Number of Keys
Only for inputs whose number of keys k is not known, i.e. runs with `NUM_UNIQUE_KEYS="=n"` (Enron, Pokec). With a small known k (NY Taxi: 265 keys) keep `SAMPLING="false"`.
* `SAMPLING="true"` (`RyaProtocolSampling.scala`, `SampledHistogram.scala`, `OALLOCSampling.scala`): each weaver keeps each of its pairs with probability `BETA` (paper Sec. 5.4, Phase 2 (1); its sample size `|L~_y|` ~ Binomial(n_w, BETA) does not depend on the keys) and builds a local histogram of the sample with one entry per sampled pair by `SAMPLING_METHOD` (below; `OHIST_METHOD` applies only with `SAMPLING="false"`). The weavers exchange the small histograms; every weaver concatenates them, OSORTs and counts them into one global sampled histogram (no compaction: the real entries stay in key order with dummies between them, which Next-Fit skips), runs Next-Fit on it with the counts scaled by `1/BETA` (a key between two sampled keys stays on the current reducer, so the key order holds for `globalsort` and `globalmedian`), counts its own real keys per reducer (`RealCnt`) in one linear scan of its unsorted keys (paper Sec. 5.4, Phase 3 (3): per key a fixed-step branchless binary search over `LastKey` and one counter update; `RealCnt` has r entries and lives in trusted memory), and allocates with `OALLOCSampling.scala` (the dummies, the OSORT and the partitioning of OALLOC). With `OALLOC_SECURITY="lambda"` the next-fit capacity becomes `n_r + eps`, so that each reducer receives at most `n_r~ = n_r + 2 eps` real pairs, and every pair carries `C~(lambda)`, computed from `n_r~` (Thm. 5.6; see OALLOC_SECURITY and LAMBDA below); with `"off"` each reducer receives exactly `n_r` pairs (no DELTA: Next-Fit packs up to a capacity that reserves room for the shuffle deviation and the sampling error, `SampledHistogram.sampledCapacity`). `real_counts` (Global Median, and the check with `CHECK_CORRECTNESS="true"`) are the weavers' exact counts. The `histogram` job always runs with `BETA = 1`.
* `HIST_PADDING="true"`: each local sampled histogram is sent with one entry per sampled pair (`|L~_y|` entries, paper Sec. 5.4 Phase 2 (2)); `"false"`: only its real entries are sent.
* `SAMPLING_METHOD` (only with `SAMPLING="true"`) selects how a weaver builds its local sampled histogram: `"ohist_without_oalign"` (default; `OHISTWithoutOALIGN.scala`: OHIST's steps 1-8, OLABEL + OBINSUM, without OALIGN, as in the paper's Sec. 5.4) or `"sort+count"` (OSORT the sample, one scan counts every run of equal keys). Both sort the sample with the recursive bitonic sort and emit the same `P` entries, so the global histogram and everything after it are the same. `OHIST_METHOD` is used only by the exact k-slot histogram (`SAMPLING="false"`, and the `histogram` job); either method may be `""` when no job of the run uses it, but not both (the run script rejects both empty; `RyaJobs` checks per job that the method it uses is set). The CSV records the method the run used and leaves the other column empty.
* `REDUCER_JOBS="histogram-k=n"` (first named `samplinghistogram`, still accepted): the exact histogram for an unknown k. The map emits `(key, 1)`, the run is always sampled (the sample only places the reducer boundaries), and every reducer counts the keys it owns (`JobsFunctions.runHistogramKn`: OSORT + scan, `n_r` (key, count) pairs out in slot order, the same work per slot; no OCompact, since `n_r` pairs leave either way; checked by `JobsCheckCorrectness.checkHistogramKn`, saved by `SaveResult.saveHistogramKn`).
* `BITONIC_VERSION="recursive"` (default, `RecursiveBitonicSort.scala`): bitonic sort on arbitrary sizes without padding to a power of two. `"padded"` is the previous sort, which pads every sort to the next power of two. With `SAMPLING="true"` the two sorts of the sampled histogram (sizes not powers of two) always use the recursive sort; `BITONIC_VERSION` sets every other sort. With `OALLOC_SECURITY="lambda"` OALLOC sorts `r * C(lambda)` pairs, not a power of two.

## OALLOC_SECURITY and LAMBDA
Set in the `[Configure Rya]` part of the run scripts and read by `OALLOC.scala` on the driver and in every weaver.
* `OALLOC_SECURITY="lambda"` (default): the paper's padding (Thm. 5.4, Alg. 5 L2). Next-Fit fills every reducer up to `n_r = ceil(ALPHA * n / r)`, and every weaver sends `C(lambda) = ceil(n_r/w + sqrt(4 * lambda * n_r/w) + 2 * lambda)` pairs to every reducer, real or dummy (`C(lambda) - RealCnt[z]` dummies), so the traffic matrix depends only on public sizes. A weaver that holds more reals for a reducer than `C(lambda)` aborts (Alg. 5 L12-13; probability at most 2^-lambda).
* With `SAMPLING="true"` (Thm. 5.6, paper Sec. 5.4 Phase 3 (2)): **i) the next-fit capacity becomes `n_r + eps`, so that each reducer receives at most `n_r~ = n_r + 2 eps` real pairs**, and `C~(lambda) = ceil(n_r~/w + sqrt(4 * lambda * n_r~/w) + 2 * lambda)` (`OALLOC.sampledNextFitCapacity`, `OALLOC.sampledNrTilde`). `eps` comes from a Chernoff bound with a union bound over all key ranges (`OALLOC.samplingEpsilon`; `eps` in `O(sqrt(n (lambda + log n) / beta))`): with probability at least `1 - 2^-lambda` every key range's estimate (the scaled sample count Next-Fit packs) is within `eps` of its true count. Then
  1. every key fits into one reducer: a key has at most `alpha * n / r = n_r` pairs, so its estimate is below `n_r + eps`, the capacity;
  2. every reducer receives at most `n_r~` real pairs: Next-Fit fills it up to an estimated `n_r + eps`, so its true load is below `n_r + 2 eps = n_r~`, the load `C~(lambda)` is computed for (Thm. 5.4 with `n_r~` in place of `n_r`).

  One `eps` of `n_r~` is thus for the estimate of the largest key and the other for the estimation error of a full reducer. A capacity of `n_r~` itself would let a reducer's true load reach `n_r~ + eps`, which `C~(lambda)` does not cover (about 5% aborts per run at w = 8, BETA = 0.01, LAMBDA = 20); a capacity of `n_r` would reject a key whose estimate exceeds `n_r` although Thm. 5.6 admits it. The capacity costs no communication: every weaver sends `C~(lambda)` pairs to every reducer either way. The run log prints `eps`, the capacity, `n_r~` and `C~(lambda)`, and warns when `LAMBDA < 2` or `BETA < (r+1)(LAMBDA + ln n)/n` (the assumptions of Thm. 5.6).
* `OALLOC_SECURITY="off"`: the previous padding: the per-pair quotas split `n_r` exactly (`OALLOC.pairQuota`), and Next-Fit keeps a 6-sigma reserve inside `n_r` (`OALLOC.nextFitCapacity`, `SampledHistogram.sampledCapacity`).
* `LAMBDA` (default 20): the statistical security parameter. At n = 2^30, r = w = 32, ALPHA = 2 every reducer receives 0.62% more pairs than `n_r` with LAMBDA = 20 (0.88% with 40).
* `result.csv` records both in the columns `OALLOC_SECURITY` and `LAMBDA` (empty with `"off"`), after `BITONIC_VERSION`; archive an older `result.csv` first.
* Randomized test of `OALLOC` and `OALLOCSampling` (with the 3.4a count) against a direct reference (empty middle reducers, skewed keys, both security modes, both bitonic versions, the aborts): `java -cp target/scala-2.12/RyaJobs.jar Rya.TestOALLOC [numCases]`.

## How to Run the Protocol
You can easily execute the protocol in different environments using our provided bash scripts. 
1. **Execution Modes (`EXEC_MODE`)**
   Open `run_Rya_Jobs.sh` and set the `EXEC_MODE` variable (`"native"` for pure Java, `"direct"` for Gramine-direct, or `"sgx"` for Gramine-SGX) to seamlessly switch between environments.
2. **Critical Memory Configuration**
   Running a JVM inside SGX requires careful memory tuning to avoid aggressive paging:
   * **JVM Heap (`XMX_MEM`, `XMS_MEM`)**: Configured in the bash script. This is the memory given to the Scala algorithm.
   * **SGX Enclave Size (`sgx.enclave_size`)**: Configured in `java.manifest.template`. This is the physical boundary of the SGX enclave (EPC + Swap).
   * **⚠️ CRITICAL RULE:** `sgx.enclave_size` MUST be larger than `XMX_MEM` (usually by at least 2GB-4GB) to prevent immediate OOM kills by the OS.
3. Other configurations with **Input, Algorithms(OSORT, OCompact), Spark Partitions (NUM_REDUCERS/NUM_WEAVERS), Rya Parameters (OHIST-k, OALLOC-alpha), JVM, ...** can be easily edited in `run_RyaProtocol.sh`.

```bash
sudo chmod 666 /dev/sgx_enclave
chmod +x run_Rya_Jobs.sh
./run_Rya_Jobs.sh
```

## Environment
To ensure the Rya protocol runs smoothly and avoids reflective access issues or serialization errors, please ensure your environment matches the following verified versions:
* **Java:** OpenJDK 17 (Required for JPMS `--add-opens` compatibility)
* **Scala:** 2.12
* **SBT:** 1.12.5
* **Apache Spark:** 3.2.2
* **TEE:** Gramine SGX (Tested with direct and sgx modes)

## Notice
If you encounter errors like `"Unrecognized option: --add-opens=java.base/java.nio=ALL-UNNAMED"`, it means your Java version is too old. Please make sure you are using OpenJDK 17. You can fix the environment variables by doing the following:
```bash
nano ~/.bashrc

# Add these 2 lines at the end of .bashrc
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export PATH=$JAVA_HOME/bin:$PATH

source ~/.bashrc
```
