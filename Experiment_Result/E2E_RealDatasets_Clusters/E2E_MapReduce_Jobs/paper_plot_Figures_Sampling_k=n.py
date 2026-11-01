"""Figure 1 (shuffle only) and the 2 x 2 Figure 2 with NY Taxi 11.5 year, OnlyOpaqueOSORT variant, with
Rya's Enron and Pokec cells taken from Rya-Sampling-k=n.csv instead of Rya.csv.

Rya-Sampling-k=n.csv: Rya with SAMPLING="true" (BETA = 0.01, HIST_PADDING="true") and NUM_UNIQUE_KEYS = "=n",
the setting for Enron and Pokec, whose number of keys is not public. The job "histogram" ignores SAMPLING and
runs the exact histogram over k = n slots (Sort+Align); "histogram-k=n" (first named "samplinghistogram") is the exact histogram computed
by the reducers from (key, 1) pairs routed by the sampled histogram. HIST_JOB selects which of the two fills
Rya's HistCt cell of Enron. NY Taxi (OHIST with its public k) stays from Rya.csv; NativeSpark and Opaque are
unchanged.

Weave: WEAVE_SAMPLING_CSV = 'Weave-Sampling.csv' (default since 2026-10-26) takes Weave's Enron and Pokec cells
from Weave's runs with the same SAMPLING / HIST_PADDING / BETA as Rya's, so the two arms differ only in the
algorithm; HIST_JOB applies to Weave's HistCt cell as well. None keeps Weave.csv (SAMPLING=false, unpadded
exact histogram), and the output name then gets _RyaOnly.

Copy of paper_plot_Figures_SortAlign_k=n.py with the CSV, the tag and the two switches changed. New figures,
new files: paper_plot_All_Together.py, paper_plot_Figure2_2x2_NYTaxi_11_5yr.py and their figures are not
changed. The 2 x 2 script is executed as it is, with two changes made in memory: its output NAME gets the
suffix, and right after it has loaded the data (and before it reads Figure 2's layout and draws) the Enron
and Pokec cells are replaced. At that point Figure 1 is drawn as well, by render_figure1 of
paper_plot_All_Together.py.

A cell that the new CSV does not have yet is drawn empty and listed at the end; it is never filled from
Rya.csv (or Weave.csv), so a figure never mixes two settings for one arm and dataset.

Output (this folder):
    Figure1_NoReducerJob_Enron_vs_NYTaxi_OnlyOpaqueOSORT_Sampling_k=n.png / .pdf
    Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT_Sampling_k=n.png / .pdf
"""
import csv
import io
import os

HERE = os.path.dirname(os.path.abspath(__file__))
NEW_RYA_CSV = 'Rya-Sampling-k=n.csv'
HIST_JOB = 'histogram-k=n'           # or 'histogram' (the exact k = n histogram, as in the SortAlign figure)
HIST_JOB_OLD_NAMES = {'histogram-k=n': 'samplinghistogram'}   # the job's first name, in CSVs written before the rename
WEAVE_SAMPLING_CSV = 'Weave-Sampling.csv'    # or None: Weave's Enron and Pokec from Weave.csv
TAG = '_Sampling_k=n' + ('' if WEAVE_SAMPLING_CSV else '_RyaOnly')
SRC_2X2 = os.path.join(HERE, 'paper_plot_Figure2_2x2_NYTaxi_11_5yr.py')

SWAPPED = {}   # arm key -> CSV its Enron and Pokec cells come from


def print_settings(csv_name):
    """The run settings each job of the CSV was measured with, so a mixed-up file shows on the console."""
    with open(os.path.join(HERE, csv_name), encoding='utf-8-sig', newline='') as f:
        text = f.read().replace('\r\n', '\n').replace('\r', '\n')
    cols = ['SAMPLING', 'HIST_PADDING', 'BETA', 'NUM_UNIQUE_KEYS', 'OHIST_METHOD', 'BITONIC_VERSION']
    seen = {}
    for row in csv.DictReader(io.StringIO(text)):
        if not (row.get('InputFile') or '').strip():
            continue
        key = (row['InputFile'].split('_Rya')[0], row.get('ReducerJob') or '(shuffle-only)')
        seen.setdefault(key, set()).add(tuple('%s=%s' % (c, row[c]) for c in cols if c in row))
    print('  %s run settings:' % csv_name)
    for (inp, job), s in sorted(seen.items()):
        for t in sorted(s):
            print('    %-16s %-17s %s' % (inp, job, ' '.join(t)))


def swap_data(E, arm_key, csv_name):
    """The arm's Enron and Pokec cells, all of them, from csv_name (the script's own loader, so the Median
    rows, error bars and bands are read exactly as for the original CSVs). The HistCt cell of Enron comes
    from HIST_JOB."""
    arm = E['ARM_BY_KEY'][arm_key]
    new = E['load_data'](csv_name, arm['proto_io'])
    for f in (E['file_enron'], E['file_pokec']):
        arm['data'][f] = dict(new.get(f, {}))
    enron = arm['data'][E['file_enron']]
    new_enron = new.get(E['file_enron'], {})
    enron['histogram'] = new_enron.get(HIST_JOB) or new_enron.get(HIST_JOB_OLD_NAMES.get(HIST_JOB, ''), {})
    ignored = sorted(set(new) - {E['file_enron'], E['file_pokec']})
    if ignored:
        print('  [!] %s rows for %s are ignored (only Enron and Pokec are replaced)' % (csv_name, ignored))
    n_pts = sum(len(w) for f in (E['file_enron'], E['file_pokec']) for j, w in arm['data'][f].items()
                if j not in ('samplinghistogram', 'histogram-k=n'))
    print('  %s, Enron + Pokec: %d (job, worker) points from %s; Enron HistCt = %s'
          % (arm_key, n_pts, csv_name, HIST_JOB))
    print_settings(csv_name)
    SWAPPED[arm_key] = csv_name


def hook(E, arms, suffix):
    swap_data(E, 'rya', NEW_RYA_CSV)
    if WEAVE_SAMPLING_CSV:
        swap_data(E, 'weave', WEAVE_SAMPLING_CSV)
    E['_pending'].clear()
    E['render_figure1'](arms, suffix + TAG)


src = open(SRC_2X2, encoding='utf-8').read()
for old, new in [("ARMS = [E['ARM_BY_KEY'][k] for k in ARM_KEYS]\n",
                  "ARMS = [E['ARM_BY_KEY'][k] for k in ARM_KEYS]\n_HOOK(E, ARMS, SUFFIX)\n"),
                 ("NAME = 'Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT'\n",
                  "NAME = 'Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT%s'\n" % TAG)]:
    assert src.count(old) == 1, 'the 2 x 2 script changed: %r' % old
    src = src.replace(old, new)
G = {'__name__': '__main__', '__file__': SRC_2X2, '_HOOK': hook}
exec(compile(src, SRC_2X2, 'exec'), G)

# Cells of the replaced arms drawn empty because their new CSV does not have them yet.
E = G['E']
for arm_key, csv_name in SWAPPED.items():
    missing = sorted({(inp.split('_Rya')[0], j, w) for a, inp, j, w in E['_pending']
                      if a == arm_key and inp in (E['file_enron'], E['file_pokec'])})
    if missing:
        print('\n%s cells not in %s yet (drawn empty, NOT zero; HistCt = %s):' % (arm_key, csv_name, HIST_JOB))
        by = {}
        for inp, j, w in missing:
            by.setdefault((inp, j), []).append(w)
        for (inp, j), ws in sorted(by.items()):
            print('  %-26s %-15s W=%s' % (inp, j, ','.join(str(x) for x in sorted(ws))))
