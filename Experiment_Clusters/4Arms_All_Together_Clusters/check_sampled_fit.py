#!/usr/bin/env python3
# =================================================================================================
# Pre-flight check of Rya's Next-Fit on a real input, run on the master before an SGX run is started.
# See README_check_sampled_fit.md for why the check exists and why ALPHA = 2 can still abort.
#
# Rya's Next-Fit packs the keys (in key order) into r reducers up to a capacity below n_r = ceil(ALPHA * n / r):
#   SAMPLING=false  OALLOC.nextFitCapacity            n_r - w * ceil(6 * sigma_shuffle)
#   SAMPLING=true   SampledHistogram.sampledCapacity  n_r - w * ceil(6 * sqrt(sigma_shuffle^2 + sigma_sample^2))
# A run aborts when
#   (A) the largest key (its ESTIMATE with SAMPLING=true) exceeds the capacity      requireFits / requireAlphaFits
#   (B) Next-Fit needs more than r reducers                                         requireFits / requireAlphaFits
#   (C) a weaver holds more real pairs for one reducer than its pair quota          OALLOC.requireQuotaFits
# This script counts every key exactly and estimates, for every worker count, the probability that ONE run
# aborts:
#   (A) exactly: P(round(S_k / BETA) > capacity) for every key k, S_k ~ Binomial(c_k, BETA_eff)
#   (B) Monte Carlo: Next-Fit over simulated estimates (--trials runs); 0 without sampling
#   (C) an upper bound: w * r pairs, each beyond the 6-sigma reserve with probability P(Z > 6)
# BETA_eff = sum_w ceil(BETA * n_w) / n is the rate the weavers really sample at. The binomial model ignores
# that every weaver samples exactly s_w of its pairs, which only lowers the variance, so the estimate is
# slightly pessimistic. Without sampling (A) and (B) are deterministic.
#
# Usage (one line per input, same KEY column):
#   python3 check_sampled_fit.py --key Word --workers 8,16,32 /opt/rya/data/Enron_Exploded_Rya_Input_2^27.csv
#   python3 check_sampled_fit.py --key source_node --workers 8,16,32 /opt/rya/data/pokec-relations_Rya_Input.csv
# Options: --alpha 2 --beta 0.01 --reps 4 (REPETITIONS) --retries 3 (MAX_RETRIES) --trials N --seed 1
# numpy is used for the Monte Carlo when it is installed; without it a slower pure-Python sampler runs fewer trials.
# =================================================================================================
import argparse
import bisect
import itertools
import math
import random
from collections import Counter

try:
    import numpy as np
except ImportError:
    np = None

PAIR_SLACK_SIGMAS = 6.0      # OALLOC.PAIR_SLACK_SIGMAS


# ------------------------------------------------------------------------------------------------
# Capacities, as in OALLOC.scala and SampledHistogram.scala
# ------------------------------------------------------------------------------------------------
def next_fit_capacity(nr, w):
    sigma = math.sqrt(nr / w * (1.0 - 1.0 / w))
    return nr - w * math.ceil(PAIR_SLACK_SIGMAS * sigma)


def sampled_capacity(nr, w, beta):
    s2 = nr / w * (1.0 - 1.0 / w)
    se = math.sqrt(nr * (1.0 - beta) / beta) / w
    return nr - w * math.ceil(PAIR_SLACK_SIGMAS * math.sqrt(s2 + se * se))


def effective_beta(n, w, beta):
    """sum_w s_w / n with s_w = min(n_w, ceil(beta * n_w)) and n_w = ceil((n - w_idx) / w) (Step 1 round-robin)."""
    total = 0
    for i in range(w):
        nw = (n - i + w - 1) // w
        total += min(nw, math.ceil(beta * nw))
    return total / n


def scala_round(x):
    """Scala math.round on a Double: floor(x + 0.5)."""
    return math.floor(x + 0.5)


def estimate_threshold(capacity, beta):
    """Smallest sample count S with round(S / beta) > capacity: the key's estimate exceeds the capacity."""
    t = max(0, math.floor(beta * (capacity + 0.5)) - 1)
    while scala_round(t / beta) <= capacity:
        t += 1
    return t


# ------------------------------------------------------------------------------------------------
# (A) the largest key: exact binomial tails
# ------------------------------------------------------------------------------------------------
def binom_upper_tail(c, p, t):
    """P(S >= t) for S ~ Binomial(c, p), summed from t outwards where the terms decrease."""
    if t <= 0:
        return 1.0
    if t > c:
        return 0.0
    q = 1.0 - p

    def logpmf(s):
        return (math.lgamma(c + 1) - math.lgamma(s + 1) - math.lgamma(c - s + 1)
                + s * math.log(p) + (c - s) * math.log(q))

    if t >= c * p:                      # upper tail: terms decrease from t upwards
        s, term = t, math.exp(logpmf(t))
        total = term
        while s < c and term > total * 1e-17:
            term *= (c - s) / (s + 1) * p / q
            s += 1
            total += term
        return min(1.0, total)
    s, term = t - 1, math.exp(logpmf(t - 1))   # lower tail below t: terms decrease from t - 1 downwards
    total = term
    while s > 0 and term > total * 1e-17:
        term *= s / (c - s + 1) * q / p
        s -= 1
        total += term
    return max(0.0, 1.0 - total)


def p_key_exceeds(counts_desc, beta_eff, t):
    """P(some key's estimate exceeds the capacity), keys taken as independent."""
    p_none = 1.0
    for c in counts_desc:
        mean, sd = c * beta_eff, math.sqrt(c * beta_eff * (1.0 - beta_eff))
        if sd == 0 or (t - 0.5 - mean) / sd > 12.0:
            break                       # this key and every smaller one: below 1e-30
        p_none *= 1.0 - binom_upper_tail(c, beta_eff, t)
    return 1.0 - p_none


# ------------------------------------------------------------------------------------------------
# (B) Next-Fit, as OALLOC.checkFit: every reducer takes the longest run of keys (key order) that fits
# ------------------------------------------------------------------------------------------------
def next_fit_closings(prefix, capacity, limit, find):
    """Closed reducers of Next-Fit over the keys whose prefix sums are `prefix` (prefix[0] = 0); it fits r
    reducers iff the result is < r. Stops at `limit`; a key above the capacity returns `limit`."""
    n_items = len(prefix) - 1
    start, closings = 0, 0
    while closings < limit:
        end = find(prefix, prefix[start] + capacity) - 1
        if end >= n_items:
            return closings
        if end == start:
            return limit
        closings += 1
        start = end
    return closings


def find_np(arr, x):
    return int(np.searchsorted(arr, x, side='right'))


def simulate_next_fit(counts, beta_eff, beta, capacity, r, trials, seed):
    """Monte Carlo of (B): the fraction of runs in which Next-Fit over the estimates needs more than r reducers
    while no key exceeds the capacity (those runs are (A)), and the most reducers any run used."""
    fails, most = 0, 0
    if np is not None:
        rng = np.random.default_rng(seed)
        arr = np.asarray(counts, dtype=np.int64)
        for _ in range(trials):
            est = np.floor(rng.binomial(arr, beta_eff) / beta + 0.5).astype(np.int64)
            if est.max() > capacity:
                continue
            prefix = np.concatenate((np.zeros(1, dtype=np.int64), np.cumsum(est)))
            used = next_fit_closings(prefix, capacity, 4 * r, find_np) + 1
            most = max(most, used)
            fails += used > r
        return fails / trials, most
    rng = random.Random(seed)
    logq = math.log(1.0 - beta_eff)
    for _ in range(trials):
        est = []
        for c in counts:
            m = c * beta_eff
            if m < 30:                  # waiting times between successes
                k, pos = 0, 0
                while True:
                    pos += int(math.log(1.0 - rng.random()) / logq) + 1
                    if pos > c:
                        break
                    k += 1
            else:                       # normal approximation
                k = min(c, max(0, int(round(rng.gauss(m, math.sqrt(m * (1.0 - beta_eff)))))))
            est.append(scala_round(k / beta))
        if max(est) > capacity:
            continue
        prefix = [0] + list(itertools.accumulate(est))
        used = next_fit_closings(prefix, capacity, 4 * r, bisect.bisect_right) + 1
        most = max(most, used)
        fails += used > r
    return fails / trials, most


# ------------------------------------------------------------------------------------------------
# Report
# ------------------------------------------------------------------------------------------------
def fmt(p):
    if p <= 0.0:
        return '0'
    if p < 1e-6:
        return '<1e-6'
    if p < 1e-3:
        return '%.1e' % p
    return '%.2f%%' % (100.0 * p)


def reducers_str(top, capacity, used, r):
    """Reducers Next-Fit uses with the exact counts, or why it cannot place the keys at all."""
    if top > capacity:
        return 'largest key > capacity'
    return '%d/%d' % (used, r) if used <= r else '>%d/%d' % (r, r)


def verdict(p_run):
    if p_run < 1e-4:
        return 'OK'
    if p_run < 0.01:
        return 'LOW RISK (a rare abort; MAX_RETRIES reruns the group with a new sample)'
    if p_run < 0.10:
        return 'RISK (see README_check_sampled_fit.md)'
    return 'LIKELY ABORT (see README_check_sampled_fit.md)'


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('files', nargs='+')
    ap.add_argument('--key', required=True, help='key column name (KEY_COLUMN_NAMES)')
    ap.add_argument('--workers', default='8,16,32')
    ap.add_argument('--alpha', type=float, default=2.0)
    ap.add_argument('--beta', type=float, default=0.01)
    ap.add_argument('--reps', type=int, default=4, help='REPETITIONS of a run')
    ap.add_argument('--retries', type=int, default=3, help='MAX_RETRIES of a group')
    ap.add_argument('--trials', type=int, default=None, help='Monte Carlo runs for (B); 1000 with numpy, 50 without')
    ap.add_argument('--seed', type=int, default=1)
    a = ap.parse_args()
    workers = [int(x) for x in a.workers.split(',')]
    trials = a.trials if a.trials is not None else (1000 if np is not None else 50)
    p_quota_pair = 0.5 * math.erfc(PAIR_SLACK_SIGMAS / math.sqrt(2.0))
    if np is None:
        print('[note] numpy not found: pure-Python Monte Carlo with %d trials per worker count' % trials)

    # P(a run of this file and worker count passes), per mode, for the group summary at the end.
    group_ok = {'false': 1.0, 'true': 1.0}
    for path in a.files:
        with open(path, encoding='utf-8', errors='replace') as f:
            header = f.readline().rstrip('\r\n').split(',')
            if a.key not in header:
                raise SystemExit('key column %r is not in the header of %s: %s' % (a.key, path, ','.join(header)))
            idx = header.index(a.key)
            cnt = Counter(int(line.split(',', idx + 1)[idx]) for line in f)
        n = sum(cnt.values())
        keys = sorted(cnt)
        counts = [cnt[k] for k in keys]                 # key order, as Next-Fit sees them
        counts_desc = sorted(counts, reverse=True)
        top = counts_desc[0]
        exact_prefix = [0] + list(itertools.accumulate(counts))
        print('\n%s\n  n = %d, %d distinct keys, largest key %d (%.2f%% of n)' % (path, n, len(cnt), top, 100.0 * top / n))

        for w in workers:
            r = w
            nr = math.ceil(a.alpha * n / r)
            p_quota = min(1.0, w * r * p_quota_pair)

            # SAMPLING=false: (A) and (B) are decided by the exact counts.
            cap = next_fit_capacity(nr, w)
            used = next_fit_closings(exact_prefix, cap, 4 * r, bisect.bisect_right) + 1
            fits = top <= cap and used <= r
            p_run = p_quota if fits else 1.0
            group_ok['false'] *= (1.0 - p_run) ** a.reps
            print('  w=%-3d SAMPLING=false  capacity %10d (%.2f%% of n)  reducers %s   P(abort) per run %s   %s' % (
                w, cap, 100.0 * cap / n, reducers_str(top, cap, used, r), fmt(p_run),
                'OK' if fits else 'ABORT (ALPHA too small)'))

            # SAMPLING=true: Next-Fit packs the estimates.
            beta_eff = effective_beta(n, w, a.beta)
            cap = sampled_capacity(nr, w, a.beta)
            t = estimate_threshold(cap, a.beta)
            p_key = p_key_exceeds(counts_desc, beta_eff, t)
            p_nf, most = simulate_next_fit(counts, beta_eff, a.beta, cap, r, trials, a.seed)
            used = next_fit_closings(exact_prefix, cap, 4 * r, bisect.bisect_right) + 1
            p_run = 1.0 - (1.0 - p_key) * (1.0 - p_nf) * (1.0 - p_quota)
            p_reps = 1.0 - (1.0 - p_run) ** a.reps
            group_ok['true'] *= (1.0 - p_run) ** a.reps
            sd_top = math.sqrt(top * beta_eff * (1.0 - beta_eff)) / a.beta
            print('  w=%-3d SAMPLING=true   capacity %10d (%.2f%% of n)  reducers %s (simulated max %s)   largest key estimate sd %.0f' % (
                w, cap, 100.0 * cap / n, reducers_str(top, cap, used, r), most if most > 0 else '-', sd_top))
            print('                         P(abort) per run %s = largest key %s + Next-Fit %s%s + pair quota %s;  in %d repetitions %s   %s' % (
                fmt(p_run), fmt(p_key), fmt(p_nf), '' if p_nf > 0 else ' (0 of %d)' % trials, fmt(p_quota),
                a.reps, fmt(p_reps), verdict(p_run)))

    if len(a.files) * len(workers) > 1 or a.retries > 1:
        print('\nAll files and worker counts above as ONE group (REPETITIONS=%d, MAX_RETRIES=%d):' % (a.reps, a.retries))
        for mode in ('false', 'true'):
            p_attempt = 1.0 - group_ok[mode]
            print('  SAMPLING=%-5s an attempt aborts with %s, all %d attempts abort with %s' % (
                mode, fmt(p_attempt), a.retries, fmt(p_attempt ** a.retries)))


if __name__ == '__main__':
    main()
