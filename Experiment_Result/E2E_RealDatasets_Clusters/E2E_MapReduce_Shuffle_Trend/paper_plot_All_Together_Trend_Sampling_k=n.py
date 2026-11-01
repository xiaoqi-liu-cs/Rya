"""The shuffle trend of paper_plot_All_Together_Trend.py (NumWorkers = 32), with Rya's and Weave's Enron points
taken from Rya-Sampling-k=n.csv and Weave-Sampling.csv instead of Rya.csv and Weave.csv.

Rya-Sampling-k=n.csv / Weave-Sampling.csv: SAMPLING="true" (BETA = 0.01, HIST_PADDING="true") and, for Rya,
NUM_UNIQUE_KEYS = "=n" and SAMPLING_METHOD = ohist_without_oalign: the setting for Enron, whose number of keys
is not public. NY Taxi (public k, SAMPLING=false) stays from Rya.csv and Weave.csv; NativeSpark and the two
Opaque arms are unchanged. Same idea as E2E_MapReduce_Jobs/paper_plot_Figures_Sampling_k=n.py.

New figures, new file: paper_plot_All_Together_Trend.py and its figures are not changed. The script is
executed as it is, with three changes made in memory:
  * right after it has loaded the five CSVs, Rya's and Weave's Enron series are replaced (its own loader,
    load_arm, reads the new CSVs, so medians and spreads are read exactly as for the original CSVs);
  * every output name gets the suffix _Sampling_k=n;
  * only the Enron breakdowns are drawn (the NY Taxi ones would be identical to the existing files).
An Enron size that a new CSV does not have is missing from that arm's line and listed at the end; it is
never filled from Rya.csv or Weave.csv, so a line never mixes two settings.

Output (this folder):
    Trend_E2E_Workers=32_Sampling_k=n(_LinearY).png / .pdf
    Trend_E2E_NoOpaqueQuicksort_Workers=32_Sampling_k=n(_LinearY).png / .pdf
    Breakdown_Trend_Enron_Workers=32_Sampling_k=n(_Normalized).png / .pdf
"""
import csv
import io
import os

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, 'paper_plot_All_Together_Trend.py')
NEW_CSV = {'rya': 'Rya-Sampling-k=n.csv', 'weave': 'Weave-Sampling.csv'}
FAMILY = 'enron'
TAG = '_Sampling_k=n'
SWAPPED_FAMILIES = {FAMILY}
MISSING = []     # (arm, size) present in the original CSV but not in the new one


def print_settings(csv_name):
    """The run settings of the new CSV's rows, so a mixed-up file shows on the console."""
    with open(os.path.join(HERE, csv_name), encoding='utf-8-sig', newline='') as f:
        text = f.read().replace('\r\n', '\n').replace('\r', '\n')
    cols = ['SAMPLING', 'HIST_PADDING', 'BETA', 'NUM_UNIQUE_KEYS', 'OHIST_METHOD', 'SAMPLING_METHOD',
            'BITONIC_VERSION']
    seen = {}
    for row in csv.DictReader(io.StringIO(text)):
        if not (row.get('InputFile') or '').strip():
            continue
        key = (row['InputFile'], row.get('ReducerJob') or '(shuffle-only)', row['NumWorkers'])
        seen.setdefault(key, set()).add(' '.join('%s=%s' % (c, row[c]) for c in cols if c in row))
    print('  %s run settings:' % csv_name)
    for (inp, job, w), s in sorted(seen.items()):
        for t in sorted(s):
            print('    %-36s %-14s W=%-3s %s' % (inp, job, w, t))


def hook(data, load_arm):
    for arm_key, csv_name in NEW_CSV.items():
        new = load_arm(os.path.join(HERE, csv_name))
        ignored = [fam for fam, sizes in new.items() if fam != FAMILY and sizes]
        if ignored:
            print('  [!] %s rows for %s are ignored (only %s is replaced)' % (csv_name, ignored, FAMILY))
        old_sizes = {sz for sz, v in data[arm_key][FAMILY].items() if v['median'] is not None}
        data[arm_key][FAMILY] = new[FAMILY]
        new_sizes = {sz for sz, v in new[FAMILY].items() if v['median'] is not None}
        MISSING.extend((arm_key, sz) for sz in sorted(old_sizes - new_sizes))
        print('  %s, Enron: sizes 2^%s from %s' % (arm_key, ', 2^'.join(str(s) for s in sorted(new_sizes)),
                                                   csv_name))
        print_settings(csv_name)


src = open(SRC, encoding='utf-8').read()
for old, new, count in [
        ("DATA = {a['key']: load_arm(os.path.join(HERE, a['file'])) for a in ARMS}\n",
         "DATA = {a['key']: load_arm(os.path.join(HERE, a['file'])) for a in ARMS}\n_HOOK(DATA, load_arm)\n", 1),
        ("    fig.savefig(os.path.join(HERE, fname + '.png'), dpi=300)\n",
         "    fname = fname + _TAG\n    fig.savefig(os.path.join(HERE, fname + '.png'), dpi=300)\n", 2),
        ("    for ds in DATASETS:\n        render_breakdown(ds, normalized=False)\n",
         "    for ds in [d for d in DATASETS if d['key'] in _SWAPPED_FAMILIES]:\n"
         "        render_breakdown(ds, normalized=False)\n", 1)]:
    assert src.count(old) == count, 'paper_plot_All_Together_Trend.py changed: %r' % old
    src = src.replace(old, new)
G = {'__name__': '__main__', '__file__': SRC, '_HOOK': hook, '_TAG': TAG, '_SWAPPED_FAMILIES': SWAPPED_FAMILIES}
exec(compile(src, SRC, 'exec'), G)

if MISSING:
    print('\nEnron sizes not in the new CSVs yet (missing from the line, NOT zero):')
    for arm_key, sz in MISSING:
        print('  %-6s 2^%d  (%s)' % (arm_key, sz, NEW_CSV[arm_key]))
