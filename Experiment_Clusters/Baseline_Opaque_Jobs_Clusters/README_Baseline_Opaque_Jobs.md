# Baseline Opaque — Oblivious MapReduce Shuffle + Reducer Jobs

Implementation of the **Opaque** baseline (Zheng et al., *Opaque: An Oblivious and Encrypted Distributed Analytics Platform*, NSDI '17) for the Rya evaluation.

## How Opaque differs from Weave and Rya

|                          | Weave / Rya                                              | Opaque                                                                    |
| ------------------------ | -------------------------------------------------------- | ------------------------------------------------------------------------- |
| How traffic is equalized | histogram → next-fit allocation → data-dependent dummies | column sort's **partition balance**: every partition always holds `r` items |
| Padding                  | pad each reducer to `α·N/R`                              | pad `N` up to `s·r`, where `r` is a public function of `N` and `s`         |
| Same key → same reducer  | guaranteed by next-fit                                   | **not** guaranteed (Opaque §5.1.2); handled by boundary processing         |
| Network rounds           | 2 shuffles                                               | 5 shuffles (1 padding + 4 column sort rounds)                              |

## Pipeline

* **Step 0 — Padding (§5.1.2).**
  The `N` intermediate key-value pairs are laid out into `s` columns of exactly `r` slots by global record index, padding with dummies (`key = Int.MaxValue`). `r` is the smallest multiple of `lcm(s, 2)` that is at least `ceil(N/s)` and at least `2(s-1)²`.

* **Steps 1–8 — Column sort (§5.1.2, Fig. 4).**
  Four per-column sorts (steps 1, 3, 5, 7) alternating with four deterministic shuffles: transpose, untranspose, shift down by `r/2` into an extra column padded with ±∞, and shift up by `r/2`. Every shuffle routes an item by its **current slot index**, never by its key, so the traffic matrix depends only on the public `(s, r)`.

* **Reducer jobs.**
  Rya's doubly oblivious reducer jobs are reused so that a Rya-vs-Opaque comparison varies only the shuffle. `histogram` is the exception: Opaque never builds a histogram, so it is computed here by Opaque's own distributed oblivious aggregation (§5.2.2, stages 2–5). Available jobs: `histogram`, `globalsort`, `pagerank`.

## How to run

1. **Choose the execution mode.**
   Open `run_baseline_Opaque_Jobs.sh` and set `EXEC_MODE` (`"native"` for pure Java, `"direct"` for ,Gramine-direct, `"sgx"` for Gramine-SGX).

2. **Set the workload.**
   `INPUT_FILES`, `KEY_COLUMN_NAMES`, `REDUCER_JOBS`, `NUM_WORKERS`, `REPETITIONS`, `NUM_WORKERS` is `s`, the number of column sort partitions, which is also the number of reducers.

3. **Run.**

```bash
chmod +x run_baseline_Opaque_Jobs.sh
./run_baseline_Opaque_Jobs.sh
```
