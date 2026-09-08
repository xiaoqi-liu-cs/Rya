# Baseline Opaque — Oblivious MapReduce Shuffle + Reducer Jobs

Implementation of the **Opaque** baseline (Zheng et al., *Opaque: An Oblivious and Encrypted
Distributed Analytics Platform*, NSDI '17) for the Rya evaluation.

## Disclaimer regarding existing Opaque implementations

The Weave repository (https://github.com/yale-nova/weave) ships a file
`weave-serial/src/main/scala/org/apache/spark/shuffle/baseline/columnSort.scala` that is described as
an Opaque baseline. **We did not reuse it.** Replaying its index arithmetic step by step shows that
it does not implement Leighton's column sort correctly:

* Step 6 (shift down) computes the destination column as `counter / numWorkers` instead of
  `counter / numRows`, so the tag it routes on takes `r` distinct values rather than `s + 1`, and
  step 7 then sorts within `r` pseudo-columns of size `s`. The subsequent
  `sortBy(id.toString + key)` also orders the tag lexicographically, so `"10" < "2"`.
* There is no `(s+1)`-th column. Leighton's shift-down must place the overflowing half-column into an
  extra column padded with ±∞; the code instead wraps it back into column 0 with `% numWorkers`, and
  the `if (index == 0) ... * (numWorkers - 1)` special case in step 8 patches over that wrap.
* Padding records are produced by `realDF.limit(1)`, i.e. by duplicating a **real** record instead of
  using a `+∞` sentinel. The dummies therefore sort into the middle of the data, and the final
  `filter("realRecord = true")` leaves the partitions unbalanced — destroying exactly the property
  Opaque relies on.
* The restriction `r ≥ 2(s-1)²` is never checked, and the deterministic permutations are realized
  with `repartitionByRange`, whose boundaries are chosen by **sampling**.

Replaying the file faithfully (including `repartitionByRange` semantics) against a reference
implementation of Leighton's algorithm gives, for example at `s = 10, r = 200`:

```
Weave's columnSort.scala : globally_sorted = False   partition_sizes = [320,220,220,220,220,220,0,200,200,180]
Leighton column sort     : globally_sorted = True    partition_sizes = [200 x 10]
```

This baseline is therefore written from the Opaque paper directly. See
[`ALGORITHM_MAP.md`](ALGORITHM_MAP.md) for the line-by-line paper↔code correspondence and the full
deviation log.

## How Opaque differs from Weave and Rya

|                          | Weave / Rya                                              | Opaque                                                                    |
| ------------------------ | -------------------------------------------------------- | ------------------------------------------------------------------------- |
| How traffic is equalized | histogram → next-fit allocation → data-dependent dummies | column sort's **partition balance**: every partition always holds `r` items |
| Tunable protocol params  | `ALPHA`, `BETA`, `DELTA`                                 | **none** (only the §5.1.1 OM knobs below)                                  |
| Padding                  | pad each reducer to `α·N/R`                              | pad `N` up to `s·r`, where `r` is a public function of `N` and `s`         |
| Same key → same reducer  | guaranteed by next-fit                                   | **not** guaranteed (Opaque §5.1.2); handled by boundary processing         |
| Network rounds           | 2 shuffles                                               | 5 shuffles (1 padding + 4 column sort rounds)                              |

Because Opaque has no `α`, the run scripts export **no** `ALPHA`, `BETA` or `DELTA`. The
Opaque-specific knobs are all about §5.1.1's intra-machine sort:

| variable | meaning |
| --- | --- |
| `OPAQUE_LOCAL_SORT` | `quicksort` (§5.1.1 first branch, default) / `bitonic` (§5.1.1 second branch) / `rya-osort` (**not Opaque**, ablation only) |
| `OM_SIZE_MB` | size of the oblivious memory (§3.2). The one physically meaningful size. A comparator holds two blocks, so one block is `OM_SIZE_MB / 2`. |
| `OM_RECORD_BYTES` | **not a second size** — the accounting rate that converts MB into a record count: `records/block = OM_SIZE_MB · 1MB / (2 · OM_RECORD_BYTES)` |
| `SORT_BLOCK_KB` | optional direct override of the derived block size, the quantity Opaque's Fig. 10b sweeps. `0` = derive from `OM_SIZE_MB`. |

`SORT_BLOCK_KB` is deliberately **not** named `BITONIC_BLOCK_KB`: that property already exists in this
project as the cache-blocking stride of Rya's `BitonicSort_Record`, which PageRank's join uses.

## Pipeline

* **Step 0 — Padding (§5.1.2).**
  The `N` intermediate key-value pairs are laid out into `s` columns of exactly `r` slots by global
  record index, padding with dummies (`key = Int.MaxValue`). `r` is the smallest multiple of
  `lcm(s, 2)` that is at least `ceil(N/s)` and at least `2(s-1)²`.

* **Steps 1–8 — Column sort (§5.1.2, Fig. 4).**
  Four per-column sorts (steps 1, 3, 5, 7) alternating with four deterministic shuffles: transpose,
  untranspose, shift down by `r/2` into an extra column padded with ±∞, and shift up by `r/2`.
  Every shuffle routes an item by its **current slot index**, never by its key, so the traffic matrix
  depends only on the public `(s, r)`.

* **Reducer jobs.**
  Rya's doubly oblivious reducer jobs are reused so that a Rya-vs-Opaque comparison varies only the
  shuffle. `histogram` is the exception: Opaque never builds a histogram, so it is computed here by
  Opaque's own distributed oblivious aggregation (§5.2.2, stages 2–5). Available jobs:
  `histogram`, `globalsort`, `median`, `invertedindex`, `pagerank`.

### Intra-machine sorting (§5.1.1)

Both branches of §5.1.1 are implemented in `INTRASORT.scala`.

Inside the OM, access patterns are hidden by the platform, so Opaque simply uses the fastest
comparison sort — quicksort — with no obliviousness tax. Outside the OM they are visible, so what has
to be data-independent is the **sequence of block loads and stores**, and a sorting network gives
exactly that: which two blocks meet at each step is fixed by the topology, never by the data. Each
comparator then merges its two blocks in one linear scan; the comparisons inside that merge *are*
data-dependent, but they happen inside the OM where they cannot be observed.

Cost is `n · log₂k · (log₂k + 1) / 2` versus `n · log₂²n` for an element-level oblivious sort, so the
OM buys a factor of `(log n / log k)²`. With `k = 1` the general path degenerates exactly to the fast
path. At the scale of these experiments the intra-machine sort is **not** the bottleneck: even a
36-pass block network adds only ~0.4 s, because the five network rounds of the column sort dominate.

## How to run

1. **Choose the execution mode.**
   Open `run_baseline_Opaque_Jobs.sh` and set `EXEC_MODE` (`"native"` for pure Java, `"direct"` for
   Gramine-direct, `"sgx"` for Gramine-SGX).

2. **Set the workload.**
   `INPUT_FILES`, `KEY_COLUMN_NAMES`, `REDUCER_JOBS`, `NUM_WORKERS`, `REPETITIONS`, and the global
   random seed are all edited in `run_baseline_Opaque_Jobs.sh`.
   `NUM_WORKERS` is `s`, the number of column sort partitions, which is also the number of reducers.

3. **Run.**

```bash
chmod +x run_baseline_Opaque_Jobs.sh
./run_baseline_Opaque_Jobs.sh
```

## Output

* `./Reducer_Results/` — per-reducer job output, dummies included so the on-disk volume stays
  data-independent.
* `./result_plot/result.csv` — timing and hardware counters. The schema keeps the same 20-column
  shape as the Weave baseline, but the two parameter columns carry Opaque's own public layout
  instead of `ALPHA`/`BETA`:

  | column       | meaning                                                                   |
  | ------------ | ------------------------------------------------------------------------- |
  | `PadRatio`   | `s·r / N`, the structural padding factor (Opaque's analogue of Weave's α) |
  | `ColumnRows` | `r`, the number of rows per column sort partition                          |
  | `SORT_CPU`   | the four per-column sorts, steps 1, 3, 5, 7                               |
  | `SHUFFLE_CPU`| local scatter/gather CPU of steps 0, 2, 4, 6, 8                           |
  | `OPAQUE_CPU` | `SORT_CPU + SHUFFLE_CPU`                                                  |

## Correctness checks

`OpaqueCheckCorrectness.checkColumnSort` deliberately does **not** reuse Weave's or Rya's
`checkALLOC`, which asserts key atomicity — an invariant of next-fit that Opaque does not have and
must not be judged by. It checks instead: content conservation, global sortedness across partitions
in index order, partition balance (`s` partitions of exactly `r` slots), and that every partition's
real record count matches the public layout.
