# Opaque Oblivious Shuffle — Column Sort (with visualization)

**Note: this is the detailed visualization version**, meant to be read, not benchmarked. Use `Experiment/Baseline_Opaque_Jobs` for the real distributed Spark implementation.

Implements **Opaque** (Zheng et al., *Opaque: An Oblivious and Encrypted Distributed Analytics Platform*, NSDI '17), §5.1.1, §5.1.2 and §5.2.2.

## What this program is

Opaque's shuffle is **one primitive**: a distributed oblivious sort, realized as Leighton's **column sort**. In the real system the `s` columns live in `s` Spark partitions (# workers) and every even step is a network shuffle. Here they are `s` arrays in one JVM and every even step is a loop, so the whole `s × r` matrix can be printed after each of the 8 steps — exactly the way Opaque's Figure 4 draws it.

| step | what it does | index map (`p = col·r + row`, column-major) |
| --- | --- | --- |
| 0 | padding / layout | `g -> (col = g/r, row = g%r)`, tail padded with `+inf` |
| 1 | sort each column | §5.1.1 intra-machine sort |
| 2 | transpose | `q = (p % s)·r + p/s` |
| 3 | sort each column | |
| 4 | untranspose | `q = (p % r)·s + p/r` |
| 5 | sort each column | |
| 6 | shift down by r/2 (cyclic) | `q = (p + r/2) mod s·r`; the bottom r/2 rows of column s-1 wrap to the top of column 0, no filler |
| 7 | sort each column | over the same `s` columns |
| 8 | shift up by r/2 (cyclic) | column 0 first swaps its two halves back, then `q = (p' - r/2) mod s·r`; nothing is dropped and no sort follows |

## The three intra-machine sort options (§5.1.1)

Set `-DOPAQUE_LOCAL_SORT` in `build.sbt`.

Opaque splits §5.1.1 in two because of **where the access pattern is visible**. Inside the oblivious
memory (OM) it is hidden by the platform, so any algorithm is safe there and Opaque uses the fastest
comparison sort. Outside the OM it is visible, so what must be data-independent is the **sequence of
block loads and stores** — and a sorting network gives exactly that, since which two blocks meet at
each step is fixed by the topology, never by the data.

| option | paper | what it does |
| --- | --- | --- |
| `QuickSortWhole` | §5.1.1 first branch — *"load everything into the OM, sort using quicksort"* | the whole column fits in the OM, so **one quicksort**. Cheapest; the most favourable reading of the paper. **Default.** |
| `IntraSort` | §5.1.1 second branch — *"partition the data into blocks... run a sorting network called bitonic sort over the blocks"* | cut the column into OM-sized blocks, quicksort each **inside the OM**, then a bitonic network over the blocks. Each comparator loads two blocks, merges them in one scan, splits them back. |
| `OsortWhole` | **NOT Opaque** | Assume the memory access patterns can be observed inside the OM, fit the whole column into the OM/EPC, run OSORT(bitonic sort). |

Cost of `IntraSort` with `k` blocks: `n · log₂k · (log₂k+1) / 2`, versus `n · log₂²n` for an element-level oblivious sort. So the OM buys a factor of `(log n / log k)²`. With `k = 1` it degenerates **exactly** to `QuickSortWhole` — which is why `OM_SIZE_MB=0` makes `IntraSort` print*"degenerates to a single quicksort"*.

### The OM knobs

| variable | meaning |
| --- | --- |
| `OM_SIZE_RECORDS` | size of the oblivious memory (§3.2), **in records — the only knob**. `0` = the OM holds a whole column. A comparator holds **two** blocks (§5.1.1), so one block is `OM_SIZE_RECORDS / 2`. |

**The requested block size is an upper bound, not the final one.** A bitonic network needs a power-of-two block count, so the code rounds `k = ceil(n / block)` up to a power of two and then *re-derives* `block = ceil(n / k)`, which keeps the padding minimal. With `n = 20` and a requested block of 4 you get `k = 8` and an effective block of 3 (24 padded slots instead of 32). The program prints this whenever it happens.

Note: `BITONIC_BLOCK_KB` is a *different* property that already exists in this codebase as the *cache-blocking stride* of Rya's `BitonicSort_Record`.


## Why a group can be split — and what it costs

The example is built so both boundary cases appear. With `s=3, r=12` the sorted output is

```
col0 = 0 0 0 1 1 1 1 1 2 2 2 2        group 2 ENDS exactly on the col0/col1 boundary
col1 = 3 3 3 3 3 3 4 4 4 4 4 5        group 5 STARTS here and STRADDLES into col2
col2 = 5 5 5 5 5 5 +inf x6            group 5 is finished here, using the GPA
```

§5.1.2: *"balanced partitioning is incompatible with co-locating all records of a given group. Instead, records with identical grouping attributes may be split across partitions."*

That is why any operator consuming column sort's output needs **boundary processing**, which is §5.2.2 stages 2–4, also visualized here:

* **Stage 2** — each partition emits ONE fixed-size statistics record (first row, last row, partial aggregate of its trailing group).
* **Stage 3** — one worker turns those into one **GPA** per partition; partition `i+1` is told how many records of the open group already lie to its left.
* **Stage 4** — one output row per input row; a group's total is emitted at its last row, and only if this partition owns that last row.
* **Stage 5** — sort the dummies to the tail. The **filter is not applied**, which is Opaque's own oblivious pad mode (§5.3: *"never reduce the output size of a relational operator until the end of the query"*).

Because the GPA is **fixed size**, this works for count/sum/min/max but *cannot* express a per-key non-associative reduce — that is precisely the sense in which Opaque "does not support non-associative jobs". A **global** median or a globally sorted inverted index is a different thing and Opaque handles both, because column sort already gives a global order.

## Quick start

```bash
sbt run
```

Everything is configured in `build.sbt`:

```scala
javaOptions ++= Seq(
  "-DINPUT_FILE=Weaver_0.csv",
  "-DKEY_COLUMN_NAME=column0",
  "-DNUM_WORKERS=3",                // s. With N=30 this gives r=12, a 3 x 12 matrix.
  "-DOPAQUE_LOCAL_SORT=IntraSort",  // QuickSortWhole | IntraSort | OsortWhole
  "-DOM_SIZE_RECORDS=8",            // the OM holds 8 records -> one block is 4
  "-DVERBOSE_SORT=true",            // unroll the intra-machine sort of column 0
  "-DRUN_AGGREGATION=true"          // also run §5.2.2 on the sorted output
)
```

Things worth trying:

* `NUM_WORKERS=2` or `4` — watch `r` change and the traffic matrices stay uniform.
* `OM_SIZE_RECORDS=6` vs `12` vs `0` — watch the bitonic network grow, then collapse to one quicksort.
* `OPAQUE_LOCAL_SORT=QuickSortWhole` vs `IntraSort` vs `OsortWhole` — the matrix after every step is **identical**; only the work done inside a column differs.
* Edit `Example.csv` to make the data extremely skewed — the traffic matrices do not move at all.
