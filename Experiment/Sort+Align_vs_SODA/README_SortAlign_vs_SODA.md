# Sort+Align vs SODA - the histogram step

The histogram step alone, measured in one harness:
* Rya's **Sort+Align** (Rya_Jobs with `OHIST_METHOD="Sort+Align"`).
* SODA's oblivious aggregate (COUNT) [Li et al., "SODA: A Set of Fast Oblivious Algorithms in Distributed Secure Data Analytics", PVLDB 16(7), 2023], in two versions, **SODA-Paper** and **SODA-Code**.

One runner (`SortAlignVsSODAJobs`) runs every method with the same SparkContext, input partitions, timer boundaries, OSort, serializer and reporting. Only the histogram algorithm differs.

## Code and jars
Four source directories under `src/main/scala`, four projects in `build.sbt`, four jars (directory = package = jar name):

| Directory (package) | What | Jar | Scripts |
|---|---|---|---|
| `SortAlignVsSODASpark` (`SortAlignVsSODASpark`) | the Spark harness; the reference code | `target/scala-2.12/SortAlignVsSODASpark.jar` (`sbt clean assembly`) | `run_SortAlign_vs_SODA_Spark.sh` |
| `SortAlignVsSODAComputeOnly` (`SortAlignVsSODAComputeOnly`) | computation only, no Spark | `build/ComputeOnly/target/scala-2.12/SortAlignVsSODAComputeOnly.jar` | `run_SortAlign_vs_SODA_ComputeOnly.sh` |
| `SODAVisualization` (`SODAVisualization`) | SODA-Paper (N nodes) and Sort+Align vs SODA (one node), step by step, no Spark | `build/SODAVisualization/target/scala-2.12/SODAVisualization.jar` | `run_SODA_Visualization.sh` |
| `SortAlignVsSODASparkClusters` (`SortAlignVsSODASparkClusters`) | the Spark harness on a single-node Spark standalone cluster: one executor JVM (enclave) per node | `build/SparkClusters/target/scala-2.12/SortAlignVsSODASparkClusters.jar` (Spark `provided`) | `run_SortAlign_vs_SODA_Spark_Clusters.sh` |

The files of the other jars are **verbatim copies** of the harness's files, in the same relative paths; only the package line differs. In the two jars without Spark, `Methods.scala` and `SODAProtocol/SODAVersion.scala` hold only the objects `Methods` / `SODAVersion`, because the rest of those harness files needs Spark. The visualization copies also have print lines that end in `// [VIS]`. The Spark_Clusters jar copies every harness file and adds `ClusterSetup.scala` and five lines that end in `// [CLUSTER]` (see "Spark Clusters").

Before it builds, every one of these scripts checks its copies against `SortAlignVsSODASpark` with `diff`, and stops if a copy differs. **After changing an algorithm file in `SortAlignVsSODASpark`, copy it again** into the other directories, change only the package line, and put back the `[VIS]` / `[CLUSTER]` lines.

The Makefile takes the jar the enclave runs as `JAR` (default: the harness's jar). The SGX manifest trusts only that jar.

## What one run measures
1. **Step 0 (not timed).** Load the CSV as Rya_Jobs does. Lay the keys out over the W nodes (`InputLayout`): every node gets the records that Rya's Step 1 gives its weaver (round-robin on the global index). There is **no random distribution and no encoding**, so every method on every node starts from the same partition P (n/W keys).
2. **Timer.** The histogram, up to `HIST_END`:

| | `HIST_END="local"` | `HIST_END="global"` |
|---|---|---|
| Sort+Align | every node holds its dense local histogram (k counts) | + Rya's treeAggregate of the W local histograms → H on the driver |
| SODA | every node has run Alg. 3 + BuildBuckets (up to ODistribute): its local aggregate in N buckets | + exchange + stage 2 (OMerge, scan, OLocalFilter): R_j on node j (SODA's own end, `NATIVE_TOTAL`) + the driver gathers the R_j and OMerges them → H on the driver |

`HIST_END="global"` ends with the dense global histogram H on the trusted driver for every method. This is what Rya's OALLOC needs (after a broadcast, which neither method does here).

## Options
| Option | Values |
|---|---|
| `METHODS` | `Sort+Align,SODA-Paper,SODA-Code` |
| `HIST_END` | `local`, `global` |
| `OSORT_IMPL` | `padded`: Rya's bitonic sort, padded to the next power of two (as Rya_Jobs). `recursive`: bitonic sort on arbitrary sizes, recursive (SODA paper Sec. 4.1, flare `SortHelper`). One setting for every OSort of every method; on a power-of-two size the two are the same network. |
| `BITONIC_BLOCK_KB` | 256, as Rya_Jobs (padded) |
| `OCOMPACT_ALGO` | `orcompact` (Sort+Align's OCompact / ReverseOCompact, as Rya_Jobs) |


## Correctness checks (`CHECK_CORRECTNESS`)
`CHECK_CORRECTNESS="true"` checks every run on the client side, after the timer has stopped, against the input keys. It prints `[CheckCorrectness] PASSED` or `FAILED` for every run. A failed run stops: it writes no CSV row, and the batch scripts log it as a crash. The `run_*` scripts have it off; set it to `"true"` for a local test run (step 5 of "How to Run").

| | Sort+Align | SODA-Paper, SODA-Code |
|---|---|---|
| ComputeOnly (one node) | H = the histogram of the input keys | stage-1 bucket: every key once as a valid record, with its count (`checkStage1`, `checkStage1PerSender`); SODA's output R: every key once, with its count (`checkSODAOutput`); H = the histogram of the input keys (`checkGlobal`) |
| Spark / Spark_Clusters, `HIST_END=local` | every node's local histogram has k counts and equals the histogram of **its own** partition (`checkLocal`, `checkLocalPerNode`) | every sender has N buckets of one length; every valid record is in the bucket of its home node, each key once per sender; every sender's valid counts are the histogram of **its own** partition (`checkStage1`, `checkStage1PerSender`) |
| Spark / Spark_Clusters, `HIST_END=global` | H on the driver = the histogram of the input keys (`checkGlobal`) | R_j holds exactly the home keys of node j, each once, with its global count (`checkSODAOutput`); H on the driver = the histogram of the input keys (`checkGlobal`) |

A node's partition comes from `InputLayout`: the key at global index i (the order of the input file) is on node i mod W. The per-node checks (`checkLocalPerNode`, `checkStage1PerSender`) reject results that are wrong on a node but still add up to the input histogram, for example counts moved between nodes.

## Output
For every run, the console shows the following blocks, and `result_plot/result_spark.csv` has one row with the same columns for every method.
* **[1] Rows.** Mean per node (shuffle-in / CPU / build-out / TOTAL), grouped by stage. The subtotal row is **`CPU-TOTAL`**.
  * Stage 1: local, on every node.
  * Stage 2: SODA's stage 2, on every node after the exchange.
  * Stage 3: the global combine, its tasks plus the driver. The driver's time is counted once per node, as Rya_Jobs does for its driver-side job.
* **[2] Times.**
  * E2E (`TOTAL_TIME`).
  * `CPU-TOTAL` split into local / stage 2 / global.
  * **`E2E - CPU-TOTAL` = communication + Spark**.
  * The CPU of the slowest node per stage, plus the driver.
  * SODA's own end.
* **[3] Communication volume.** Shuffle read/write, plus the **task results sent to the driver** (treeAggregate's and the gather's last step). Spark's shuffle counters do not see those.
* **[6] Row meanings.** What every row is; for SODA-Code, also the released function in that role.

| Method | Stage 1 rows | Stage 2 rows | Stage 3 row |
|---|---|---|---|
| Sort+Align | `OSORT-KEY` (OSORT of the keys), `COUNT-SCAN`, `OCOMPACT` (OALIGN 1-2), `OALIGN` (OALIGN 3-4, ReverseOCompact into k slots) | — | `TREE-AGG` |
| SODA | `OSORT-KEY` (Alg. 3 L1), `AGG-SCAN` (L2-8), `OSORT-BUCKET` (Alg. 1 L3), `ODISTRIBUTE` (Alg. 1 L4-12) | `OMERGE`, `AGG-SCAN-2`, `OLOCALFILTER` (Alg. 2) | `DRIVER-OMERGE` |

Attribution: a stage's shuffle-in and glue go to its first row, its build-out to its last row, so the rows of a stage add up to the stage.

## Spark Clusters (single-node cluster)
`run_SortAlign_vs_SODA_Spark_Clusters.sh` runs the same harness and the same runs as `run_SortAlign_vs_SODA_Spark.sh`, but on a Spark standalone cluster on one machine, as `Experiment/Timing_Side_Channels` does for Rya and Weave.
* **Every node is its own process.** `Clusters_Setup/single_node_cluster.sh` starts a Master and max(`NUM_WORKERS`) one-core Workers. A run with W nodes asks for W one-core executors (`spark.cores.max = W`), each a separate JVM. With `EXEC_MODE="sgx"` each executor is a separate enclave: `Clusters_Setup/executor-java` starts it under Gramine with its Worker's signed manifest (`build_executor_manifest.sh`, `executor.manifest.template`).
* **What changes against local mode.** In local mode the W nodes are W task threads of one JVM, and no shuffle block or task result leaves that process. Here SODA's exchange, Sort+Align's tree aggregation and the gather to the driver go through Spark's authenticated, AES-encrypted network (loopback TCP) between processes, as between the machines of a cluster.
* **The driver** is started by SparkSubmit (client mode). It, the Master and the Workers are native. The driver's part of the global step (the last fold of treeAggregate, SODA's OMerge of the R_j) therefore runs outside an enclave; [2] reports it separately (`driver`).
* **Executors.** Every SparkContext (repetition) starts W new executor JVMs. Before Step 0, outside the timer, a barrier stage checks that there are W distinct executors in the expected mode, with the driver's algorithm properties. The same stage starts their memory probes and runs the JIT warm-up of the current method on each of them. The executors get `OSORT_IMPL`, `BITONIC_BLOCK_KB`, `OCOMPACT_ALGO`, `DEBUG_TASK_STEPS` and `MEMORY_MONITOR` through `spark.executor.extraJavaOptions`, with the JVM flags of the local-mode JVM and `-XX:ActiveProcessorCount=2` (as Timing_Side_Channels).
* **Code.** `src/main/scala/SortAlignVsSODASparkClusters` is the harness's files verbatim (package line changed), plus `ClusterSetup.scala`, plus five lines that end in `// [CLUSTER]`: four calls of `ClusterSetup` in `SortAlignVsSODAJobs.scala` (point the SparkConf at the Master; prepare the executors; remember / restore SparkSubmit's class loader) and the CSV name in `IO/SaveResult.scala`. The scripts check this before they build. Spark is `provided`, so every executor of every repetition fetches a small jar (this package and the Scala library).
* **Memory.** `DRIVER_MEM`; per executor `EXECUTOR_MEM` (heap) and `EXECUTOR_DIRECT_MEM`; in sgx `CLUSTER_ENCLAVE_SIZE`, a power of two above heap + direct + about 1.25 GB (metaspace, code cache, compressed classes) + Gramine.
* **Batch.** As `run_SortAlign_vs_SODA_Spark.sh`: one driver JVM per (HIST_END, series), `SKIP_DONE`, retries. After a crash the cluster is restarted, and the executors' stdout / stderr of the crashed JVM are kept in `result_plot/Spark_Clusters_crash_executor_logs/`.
* **Output.** `result_plot/result_spark_clusters.csv` (the columns of `result_spark.csv`), `Spark_Clusters_log.txt`, `Spark_Clusters_crashes.txt`.
* **Setup.** `Clusters_Setup/` is copied from `Timing_Side_Channels/Clusters_Setup` (each file lists its changes): any number of Workers, its own runtime directory and ports (Master 17177, UI 18180; Workers 17190+i, UI 18180+i), so a Timing cluster on the same machine is not touched. `SPARK_HOME` (default `/opt/spark`) must be Spark 3.2.2; the cluster also needs `curl`, `openssl` and `python3`.

## Computation only (no Spark)
`run_SortAlign_vs_SODA_ComputeOnly.sh` (server, SGX) builds and runs `SortAlignVsSODAComputeOnly.jar` (`src/main/scala/SortAlignVsSODAComputeOnly`). Its structure follows `Experiment/Microbenchmark_OHIST`:
* One JVM, one thread, no Spark.
* All the keys of the input file are the key list of **one node**. Every method gets its own fresh copy of the same keys, made before the timer. The timer covers the method only (no file I/O).
* The methods run the harness's code (step 0.5 of the script checks the copies):
  * Sort+Align: `SortAlign.runSortAlign`.
  * SODA: `SODAStage1` / `SODAStage2` with **N = 1**. The node's single bucket is its received input, so there is no exchange. `SODAGlobalHistogram.assemble` then reads the dense H (row `DENSE-H`).
* Every method ends with the dense histogram H[0..k).
* `OSORT_IMPLS` lists the OSort settings to run (`padded`, `recursive`); each applies to every method of the JVM. The scripts put the methods with the same OSort into one JVM (`OSORT_IMPLS_SORTALIGN`, `OSORT_IMPLS_SODA`; both `recursive`, so one JVM runs all three).
* Repetitions: with `REPETITIONS` ≥ 2, the first repetition is a warm-up and the median run by TOTAL is taken over the rest. Within a repetition, the methods run one after the other, so drift of the machine does not favour the one that runs first.
* Output: `result_plot/result_compute_only.csv`, one row per run plus a `Median` row. Columns: `TOTAL(s)`, then one column per row of the [1] table (Sort+Align: `OSORT-KEY`, `COUNT-SCAN`, `OCOMPACT`, `OALIGN`; SODA: `OSORT-KEY` … `OLOCALFILTER`, `DENSE-H`).

Not measured here: the layout of the keys over W nodes, the exchange and treeAggregate. Those are the communication, which the Spark harness measures.

## Visualization (step by step)
`run_SODA_Visualization.sh` builds and runs `SODAVisualization.jar` (`src/main/scala/SODAVisualization`). It prints every intermediate array on the keys written in the script (`INPUT_KEYS`; default 20 keys, k = 5). It runs locally, without Spark or SGX. Two parts, separated by a banner:
* **PART A: N nodes (`NUM_WORKERS`, default 2).** This is SODA-Paper as in the Spark experiment:
  * key i goes to node i mod N (InputLayout);
  * stage 1 runs on every node (Alg. 3 + Alg. 1), and ODistribute is shown round by round;
  * the exchange follows (bucket j goes to node j);
  * stage 2 runs on every node (OMerge, scan, Alg. 2 chunk by chunk);
  * the HIST_END=global step ends the part (the driver OMerges the R_j into H).
* **PART B: one node.** This is the ComputeOnly setting. Every method gets all the keys on one node and ends with the dense H:
  * Sort+Align: OSORT, scan, OCompact, ReverseOCompact, extract;
  * SODA-Paper with N = 1.

  A short comparison of the work of the two methods closes the part.
* **Explanations.** The printout is in English. Every step shows its array, then:
  * `|` lines say what the step does and why;
  * `*` lines say what to notice in this input.

  The long explanations of ODistribute and of OLocalFilter are printed at their first use only.
* **The code shown is the harness's code.** The files of `src/main/scala/SODAVisualization` are copies of the harness's files: the SODA files, `ODistribute`, `OSort` and the three bitonic sorts, `SortAlign` with the compaction primitives, and the objects `SODAVersion` / `Methods`. The only additions are print lines that end in `// [VIS]`, in these functions:
  * `paperStage1`;
  * `ODistribute.run`;
  * `paperStage2`;
  * `annotate` / `loadChunk` / `chunked`;
  * `runSortAlign`.

  Each print line only calls the printer `Vis`, which only reads the arrays.
* **Step 0 of the script.** It stops unless both of these hold:
  * every file, without its `[VIS]` lines, equals the harness's file (package line aside);
  * every `[VIS]` line is a single `Vis.…(…)` call.
* **Padding.** K_PAD is the paper's 20, as in the experiments, so most bucket slots of a small input are padding. Runs of equal slots are printed as one line.
* **Output.** The run writes `result_plot/SODA_visualization_output.txt` (the printout) and `result_plot/SODA_visualization_hist.csv` (PART A: key, count, home node).

## Sort+Align here vs Rya_Jobs
* **`SortAlignProtocol/SortAlign.scala`** is a copy of Rya_Jobs' `SortAlign` with two marked changes:
  * the OSORT call goes through `OSort.sort`, which with `OSORT_IMPL="padded"` is exactly Rya's `OSORT.runOSORT` with `OSORT_ALGO=bitonic`. The batch scripts run it with `recursive`: Sort+Align sorts a power of two keys (n or n/W), where both are the same bitonic network, and `recursive` visits the comparators in a cache-friendlier order (Sort+Align, k = n, one node: TOTAL 3.91 s vs 4.19 s at n = 2^24, 18.58 s vs 19.76 s at n = 2^26, median of 3);
  * step timing was added.
* **Primitives.** `BitonicSort*`, `OCompact`, `ORCOMPACT`, `TightCompact` and the `ReverseOCompact` family are verbatim copies; only the package line differs.
* **treeAggregate.** It is spelled out as Spark 3.2's `RDD.treeAggregate` (depth 2: aggregatePartition, foldByKey levels while `numPartitions > scale + ceil(numPartitions/scale)`, fold on the driver), with RyaProtocol's seqOp / combOp. The only difference is that the level's shuffle uses the Java serializer. Spark's `foldByKey` of `(Int, Array[Int])` would pick Kryo by itself, and Kryo's varints make the shuffle length depend on the counts (Rya_Jobs at W ≥ 6). SODA's shuffles are Java too.
* **Not run here:** Rya's Step 0.5 encoding and Step 1 (random distribution); the broadcast of H and `computeNextFit` (OALLOC's); the persist of `localHistRDD`, which Rya keeps for OALLOC. Every method persists its outputs only for `CHECK_CORRECTNESS`.

## SODA-Paper and SODA-Code
The paper and the authors' released code (flare, branch `oblivious_soda`) differ, so both are implemented, each statement by statement:

| | SODA-Paper | SODA-Code |
|---|---|---|
| stage 1, buckets | Alg. 1 BuildBuckets: l = \|P\|/N + 20·√(\|P\|/N); OSort by (bucket, valid, key); locations; padding; ODistribute | `obliv_agg_stage1`: `padding_len = calc(n_out, n)`; `cnts[b] += 1`; fillers with the last key, buckets by the reverse loop; one sort by (is_dummy, partid, key, is_valid); no ODistribute |
| bucket of an invalid record | Hash(key‖nonce) mod N | `hash(rng.gen()) % n_out` |
| stage 2 order | (valid, key) | (is_dummy, key, is_valid) |
| local filter | Alg. 2: always ⌈\|D\|/cnt⌉ chunks of cnt, one OSort per chunk. When cnt > \|D\|/2 (k close to n) that is two OSorts of cnt ≈ \|D\| | `obliv_local_filter`: chunks only if 0 < len ≤ \|D\|/2, otherwise one sort of all D by validity |

**Primitives** (Sec. 4.1):
* `OSort`: see `OSORT_IMPL`.
* `OMerge`: element-level port of `SortHelper::new_with`, the same in both settings; Rya has no merge.
* `ODistribute`: Krastnikov et al.'s, ported from flare's `obliv_place`.

### Fidelity (SODA-Paper)
| Paper | Statement | Code |
|---|---|---|
| Alg. 3 L1 | OSort(P, key) | `osortKeys` → `OSort.sort` |
| Alg. 3 L2 | aggregate with a sequential scan; result in the last record, others invalid | `countScan` |
| Alg. 3 L3-8 | b = Hash(key); cmov(¬valid, b, Hash(key‖nonce)); bucket = b mod N; nonce++ | `bucketOf(rec, i, N)` |
| Alg. 1 L2 | l = \|P\|/N + k·√(\|P\|/N), k = 20 | `l` (ceil) |
| Alg. 1 L3 | OSort(P, (bucket, valid, key)) | `OSort.sort(data)` on `Packer.bik` |
| Alg. 1 L4-9 | location in the bucket with cmov | location loop |
| Alg. 1 L10 | pad P to l·N | `PAD_REC` slots |
| Alg. 1 L11 | ODistribute(P, pos) | `ODistribute.run` |
| Alg. 1 L12 | chunk into N buckets of l | `copyOfRange` |
| Sec. 4.2 | node i sends bucket j to node j | `ShuffledRDD` (Java serializer) |
| Sec. 4.4 stage 2 | merge the received buckets, aggregate with a single scan | `OSort.merge` + `mergeScan` (one pass) |
| Alg. 2 L2-6 | count and annotate the valid records | `annotate` |
| Alg. 2 L7-17 | R of \|R\| = cnt; chunks of cnt; locations of invalid records | `chunked`, `loadChunk` |
| Alg. 2 L18 | OSort(chunk, pos) | `ChunkSorter` → `OSort` |
| Alg. 2 L19-21 | (R[j] = ⊥) ∧ (chunk[j].pos ≠ ⊥): cmov into R | cmov loop |

### Logged deviations
* **D1.** The released code relies on its oblivious-memory assumption ("assume the existence of OM"). It sorts cache-sized blocks with a non-oblivious `sort_unstable_by` / `sort_by`, moves whole blocks in `SortHelper`, and uses plain `if` in `obliv_place` and in the local filter. Here every sort is an oblivious network over single elements and every conditional is a masked swap / cmov, as the paper requires (Sec. 5: "all branches are converted into cmov").
* **D2.** Stage 2 of the paper says the received records "can be further aggregated through a single scan". Records of one key come from different senders, so the N received buckets are first combined with OMerge. Each bucket is one sorted run. OMerge is the paper's primitive for merging sorted sequences, and the released stage 2 does the same (`SortHelper::new_with`).
* **D3.** Alg. 2 line 8 runs ⌈|D|/cnt⌉ chunks, as the code does. When cnt does not divide |D|, line 9's slice D[i·cnt : (i+1)·cnt] of the last chunk is shorter than cnt. That chunk is padded with bottom slots to cnt, as the released code resizes `data` to a multiple of `len`. The padding is needed for correctness: lines 10-16 give the invalid records of a chunk the positions 0 … start−1 in front of its valid records, so a chunk needs last + 1 slots, and the last chunk holds positions up to cnt − 1.
* **D4.** `Hash()` is the splitmix64 finalizer. Hash(key‖nonce) is computed as Hash(key ⊕ nonce·φ). The released code's `partitioner` and `hash()` are Rust's.
* **D5.** A bucket overflow (probability about 2·10⁻⁵⁷ for N = 16) throws an exception. The paper says to re-run.
* **D6.** With `OSORT_IMPL="padded"`, OSort pads to the next power of two, so that both methods use Rya's OSort. The paper's bitonic sort runs on arbitrary sizes (`OSORT_IMPL="recursive"`).
  * SODA sorts sizes that are not powers of two: the padded buckets (l·N, or `padding_len`·N in SODA-Code) and the chunk size cnt of the local filter (the number of keys whose home is the node).
  * For those, padding costs up to about 2× (4,276,224 Longs: 1.50 s padded vs 0.62 s recursive).
  * The batch scripts use `recursive` for both methods, so D6 does not apply to their results.

## How to Run
1. **Execution mode (`EXEC_MODE`)**: `"native"`, `"direct"` or `"sgx"` in each `run_*` script. Both batch scripts below are set to `"sgx"`.
2. **Memory**: `sgx.enclave_size` in `java.manifest.template` MUST be larger than `XMX_MEM` (by at least 2GB-4GB).
3. **Data**: generate the inputs with `Python_Generate_Data/generate_data_benchmark_all.sh` (`DISTRIBUTION="random"`) into `/home/cc/Rya/Python_Generate_Data/data_benchmark/`, named `random_2^<log n>Rows_2^<log k>Keys.csv`. Keys must be the integers [0, k), k = the number of distinct keys (checked before the timer).
4. **The planned batch** runs every input file of three series, in this order: k = n, then k = 2^20, then k = n/4. A file that is in two series runs once. **One JVM per series** (per HIST_END and series for Spark), so Gramine / SGX starts once per series. The JVM runs the series' files in order and, for every file, Sort+Align, SODA-Paper, SODA-Code (ComputeOnly: one after the other within every repetition; Spark: every W of a method, then the next method). Methods with different OSorts would get a JVM each.

   | | `run_SortAlign_vs_SODA_ComputeOnly.sh` | `run_SortAlign_vs_SODA_Spark.sh` |
   |---|---|---|
   | Setting | one node, no Spark | Spark local mode, `NUM_WORKERS="2,4"`; `HIST_ENDS="local global"`: the whole batch with local, then the whole batch with global |
   | n | 2^20 … 2^28 | 2^20 … 2^27 |
   | OSort | `recursive` for both methods (`OSORT_IMPLS_SORTALIGN`, `OSORT_IMPLS_SODA`) | `recursive` for both methods (`OSORT_IMPL_SORTALIGN`, `OSORT_IMPL_SODA`) |
   | Results | `result_plot/result_compute_only.csv` | `result_plot/result_spark.csv` |
   | Log / crashes | `ComputeOnly_log.txt`, `ComputeOnly_crashes.txt` | `Spark_log.txt`, `Spark_crashes.txt` |

   * `REPETITIONS="4"`: 1 warm-up and 3 measured runs; the median of the 3 measured runs is saved.
   * **OSort.** Each method's JVM gets the OSort of its variable; both are `recursive`, so the two methods differ only in the algorithm. `recursive` is SODA's own arbitrary-size sort (SODA's sizes l·N and cnt are not powers of two). For Sort+Align, whose input (n or n/W keys) is a power of two, it is the same bitonic network as Rya's `padded` sort and was faster in every run (6-8% at n = 2^24 and 2^26, see "Sort+Align here vs Rya_Jobs"). The `OSORT_IMPL` column of every CSV row says which OSort was used.
   * After a crash, the series is started again from the file it crashed on (the JVM saves a file's Median rows when the file is done). A file that crashes `MAX_RETRIES` times is given up, and the series goes on without it.
   * With `SKIP_DONE="true"`, a run whose Median row is already in the CSV is skipped, so an interrupted batch continues where it stopped. The run is (file, method, OSORT_IMPL) for ComputeOnly and (method, OSORT_IMPL, HIST_END, file, W) for Spark. The files with no Median row run together in the series' JVM; a partly done file (from an interrupted run) runs its missing methods (W) in their own JVMs, so no Median row is written twice.
   * `RUN_SPARK_CLUSTERS_AFTER="true"` in the ComputeOnly script starts `run_SortAlign_vs_SODA_Spark_Clusters.sh` when it is done. `run_SortAlign_vs_SODA_Spark.sh` (local mode) is started by hand.
   * `run_SortAlign_vs_SODA_Spark_Clusters.sh` runs the Spark batch (same series, `NUM_WORKERS`, `HIST_ENDS`, OSort) on the single-node cluster and writes `result_plot/result_spark_clusters.csv` ("Spark Clusters").
   * Each script `cd`s to its own directory, rebuilds its own jar and signs the enclave for that jar.
5. **Local runs**: the `run_*` scripts also run locally (WSL) with `EXEC_MODE="native"` and the same method settings (`HIST_ENDS` for Spark, the OSort of each method). Set `INPUT_DIRECTORY`, put small inputs (e.g. n = 2^20 … 2^24) into `SERIES1_FILES` … `SERIES3_FILES` (an empty series is skipped), and set `REPETITIONS="1"`, `CHECK_CORRECTNESS="true"` and `SKIP_DONE="false"`. Lower the memory to fit the machine (`XMX_MEM` / `XMS_MEM`; `DRIVER_MEM` / `EXECUTOR_MEM` for Spark_Clusters), and set `RUN_SPARK_CLUSTERS_AFTER="false"` in the ComputeOnly script.

```bash
sudo chmod 666 /dev/sgx_enclave
chmod +x run_SortAlign_vs_SODA_ComputeOnly.sh run_SortAlign_vs_SODA_Spark.sh run_SortAlign_vs_SODA_Spark_Clusters.sh
nohup ./run_SortAlign_vs_SODA_ComputeOnly.sh > batch_out.txt 2>&1 &
```

## Environment
* **Java:** OpenJDK 17 (Required for JPMS `--add-opens` compatibility)
* **Scala:** 2.12
* **SBT:** 1.12.5
* **Apache Spark:** 3.2.2
* **TEE:** Gramine SGX (the manifest is Baseline_Weave_Jobs'; this harness has so far been run natively only)
