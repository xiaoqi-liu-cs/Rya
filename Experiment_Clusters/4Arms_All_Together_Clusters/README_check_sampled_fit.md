# check_sampled_fit.py - Pre-flight Check of Rya's Next-Fit

`check_sampled_fit.py` reads a real input on the master and estimates, for every number of workers, the probability that a Rya run aborts with `ALPHA = ... is too small`. Run it before a group with `SAMPLING="true"` (Enron, Pokec) is started in sgx mode.

## Why the Check Exists
Rya pads every reducer to the same public number of pairs, `n_r = ceil(ALPHA * n / r)`. Before the allocation, Next-Fit walks the histogram in key order and fills each reducer with real pairs up to a **capacity** below `n_r`; the rest of `n_r` is dummies. If the real pairs do not fit, Rya stops before any pair is sent, instead of sending a reducer more than `n_r` pairs (which would make the traffic depend on the data). A run aborts when

| | Condition | Where |
|---|---|---|
| (A) | the largest key exceeds the capacity (a key is never split across reducers) | `SampledHistogram.requireFits`, `OALLOC.requireAlphaFits` |
| (B) | Next-Fit needs more than `r` reducers | same |
| (C) | a weaver holds more real pairs for one reducer than its pair quota `n_r / w` | `OALLOC.requireQuotaFits` |

On the cluster an abort shows up only after the driver enclave (~7 min) and the executor enclaves (~2.5 min per SparkContext) were built. In `run_4Arms_All_Together_Clusters_Loops.sh` it also ends the driver of the whole group: every file and every arm of that group is rolled back (`rollback_results`) and the group is retried up to `MAX_RETRIES` times. The check finds this on the master in a few minutes, without any enclave.

Weave in this harness does not abort in this situation: its Next-Fit raises `kv_tot` when `ALPHA` is too small (`WeaveProtocol.computeWeaveNextFitStrategy`). The check concerns Rya only.

## How to Use
On the master, from this folder, one call per key column (the inputs are under `/opt/rya/data/`):

```bash
python3 check_sampled_fit.py --key Word --workers 32 /opt/rya/data/Enron_Exploded_Rya_Input_2^20.csv /opt/rya/data/Enron_Exploded_Rya_Input_2^21.csv
python3 check_sampled_fit.py --key Word --workers 8,16,32 /opt/rya/data/Enron_Exploded_Rya_Input_2^27.csv
python3 check_sampled_fit.py --key source_node --workers 8,16,32 /opt/rya/data/pokec-relations_Rya_Input.csv
```

| Option | Default | Meaning |
|---|---|---|
| `--key` | (required) | the key column, as in `KEY_COLUMN_NAMES` |
| `--workers` | `8,16,32` | the `NUM_WORKERS` values (`w = r`) |
| `--alpha`, `--beta` | `2`, `0.01` | `ALPHA` and `BETA` of the run |
| `--reps`, `--retries` | `4`, `3` | `REPETITIONS` and `MAX_RETRIES` of the run script |
| `--trials`, `--seed` | `1000` (50 without numpy), `1` | Monte Carlo runs for (B) |

The script reads each file once (a few minutes for 2^27 rows). numpy is used when installed; without it a slower pure-Python sampler runs fewer trials.

Output for every worker count:

```
  w=32  SAMPLING=false  capacity      56960 (5.43% of n)  reducers 20/32   P(abort) per run 1.0e-06   OK
  w=32  SAMPLING=true   capacity      48000 (4.58% of n)  reducers 24/32 (simulated max 25)   largest key estimate sd 2052
                         P(abort) per run 0.40% = largest key 0.40% + Next-Fit 0 (0 of 1000) + pair quota 1.0e-06;  in 4 repetitions 1.59%   LOW RISK (...)
```

* `capacity`: the Next-Fit capacity of that mode, and its share of `n`. The largest key must stay below it.
* `reducers u/r`: the reducers Next-Fit uses with the exact counts; `simulated max`: the most any simulated sampled run used.
* `P(abort) per run`: (A) + (B) + (C) for one run, and for `--reps` runs. Without sampling (A) and (B) are decided by the data (0 or 100%).
* The last lines treat all files and worker counts of the call as one group: the chance that an attempt aborts, and that all `--retries` attempts abort.

| Verdict | P(abort) per run | What to do |
|---|---|---|
| `OK` | < 0.01% | nothing |
| `LOW RISK` | < 1% | nothing: an abort is rare, and the retry draws a new sample |
| `RISK` | < 10% | expect retries; consider the options below |
| `LIKELY ABORT` | >= 10% | change the configuration (options below) |
| `ABORT` (SAMPLING=false) | 100% | the exact histogram does not fit: raise `ALPHA` or use fewer workers |

How the probabilities are computed:
* (A) exactly, from the binomial tail of every key: the sampled count `S ~ Binomial(c, BETA_eff)`, its estimate `round(S / BETA)`. `BETA_eff = sum_w ceil(BETA * n_w) / n` is the rate the weavers really sample at.
* (B) by Monte Carlo: Next-Fit over `--trials` simulated estimates.
* (C) as an upper bound: `w * r` pairs, each beyond its 6-sigma reserve with probability `P(Z > 6) = 1e-9`.

The binomial model ignores that every weaver samples exactly `s_w` of its pairs, which only lowers the variance, so the numbers are slightly pessimistic (Enron-like input, 2^20 rows, `w = 32`: 0.40% from the model, 0.33% simulating the per-weaver sampling).

## Why ALPHA = 2 Can Still Abort
`ALPHA = 2` gives every reducer room for twice its fair share, `r * n_r = 2n`. It can still fail, rarely, for four reasons.

**1. ALPHA bounds the total, but one key must fit into one reducer.** A key is never split, so its pairs share one reducer of `n_r = ALPHA * n / r` pairs. At `r = 32`, `n_r = n / 16 = 6.25%` of `n`, and Enron's most frequent word is about 4% of `n` (42,472 of 2^20; 5,659,269 of 133,449,562).

**2. Next-Fit fills less than `n_r`.** The capacity keeps a reserve for the shuffle deviation: a weaver's share of a reducer's reals varies around `1/w` of it. With `SAMPLING="true"` the reserve also covers the sampling error (`SampledHistogram.sampledCapacity`):

```
capacity = n_r - w * ceil(6 * sqrt(sigma_s^2 + sigma_e^2)),
sigma_s^2 = n_r / w * (1 - 1/w),   sigma_e = sqrt(n_r * (1 - BETA) / BETA) / w     (sigma_e = 0 without sampling)
```

The reserve grows like `sqrt(n_r)`, `n_r` like `n`, so the reserve takes a large share for small inputs at many workers (`ALPHA = 2`, `w = r = 32`):

| n | 2^20 | 2^21 | 2^22 | 2^23 | 2^24 | 2^25 | 2^26 | 2^27 |
|---|---|---|---|---|---|---|---|---|
| capacity / n, SAMPLING=false | 5.43% | 5.67% | 5.84% | 5.96% | 6.05% | 6.11% | 6.15% | 6.18% |
| capacity / n, SAMPLING=true | 4.58% | 5.07% | 5.41% | 5.66% | 5.83% | 5.95% | 6.04% | 6.10% |

**3. With SAMPLING=true, Next-Fit sees estimates, not counts.** A key with `c` pairs is estimated as `(sampled count) / BETA`, with standard deviation about `sqrt(c * (1 - BETA) / BETA)`: 2,050 for Enron's top word at 2^20, about 5% of its count. The estimate exceeds the capacity of 48,000 only when it is 2.7 standard deviations too high, in about 0.3-0.4% of runs. The next run draws a new sample: the sampling picks pairs by position, and on the cluster the order of a weaver's pairs after Step 1 depends on the order in which Spark's shuffle blocks arrive from the other nodes, so the same `GLOBAL_SEED` selects different pairs. Larger inputs are safe: the relative error shrinks like `1/sqrt(c)` and the reserve's share shrinks too (Enron 2^21: 4.13% against 5.07%).

**4. Next-Fit leaves gaps.** A reducer is closed as soon as the next key does not fit, so each reducer can stay up to one key short of the capacity. With a few heavy keys the `r` reducers can run out although `r * capacity > n`. `ALPHA = 2` leaves ample room for this in practice (Enron 2^20 at `w = 32`: 20 of 32 reducers without sampling, 24 with).

Condition (C) is kept negligible by the 6-sigma reserve: about `1e-9` per weaver-reducer pair, `1e-6` for all 1,024 pairs at `w = 32`.

## When the Check Reports a Risk
* `LOW RISK`: nothing to do. `MAX_RETRIES` reruns the group with a new sample. Put such a file first in its group, so an abort happens before much work is lost.
* `RISK` / `LIKELY ABORT`, in order of how little they change the experiment:
  1. Use fewer workers for that input. `n_r` and the capacity grow as `n / r`.
  2. Raise `BETA`. The estimates get more accurate and the reserve smaller, but the sampled histogram gets larger (`P = ceil(BETA * n / w)` entries per weaver).
  3. Run that input with `SAMPLING="false"` (exact histogram with `NUM_UNIQUE_KEYS="=n"`).
  4. Raise `ALPHA`. Every reducer then receives more dummies. In the 4Arms script `ALPHA` is shared by every group and by both arms, so this changes the whole comparison.
