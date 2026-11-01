"""Scaling trend for the MapReduce shuffle, five arms, NumWorkers = 32.

Reads the five per-arm CSVs in this folder and renders:

  1. Trend_E2E_Workers=32                  end-to-end time vs input size, all five arms
  2. Trend_E2E_NoOpaqueQuicksort_Workers=32   the same without Opaque-Quicksort
  3. Breakdown_Trend_Enron_Workers=32      per-input-size phase breakdown, five arms
  4. Breakdown_Trend_NYTaxi_Workers=32     the same for NY Taxi
  5. *_Normalized                          the breakdowns as a share of the total

Left column is always Enron, right column is always NY Taxi.

Columns used, and why
---------------------
  PROTOCOL_CPU(s)   already the sum of the arm's phase CPU columns (OHIST+OALLOC for Rya,
                    HIST+ALLOC for Weave, COLSORT for Opaque, DISTRIB for NativeSpark);
                    verified equal to that sum on every row of every file.
  <PHASE>_IN(s)     time spent PULLING records out of a shuffle reader
  <PHASE>_OUT(s)    time spent MATERIALISING the tuples the next shuffle writer consumes
                    -> Protocol I/O is the sum of every IN and every OUT column, which is what
                       "shuffle-in + build-out" means. REDUCER_IN is included: with no reducer
                       job it is the final arrival being drained, the same kind of work.
  JVM_GC_TIME(s), SHUFFLE_READ_WAIT(s), SHUFFLE_WRITE_DISK(s)
                    cluster-wide SUMS over all tasks, so they are divided by NumWorkers to sit in
                    the same per-worker units as the CPU and I/O columns above.
  TOTAL_TIME(s)     end-to-end wall clock. Network Comm = TOTAL - everything above.

REDUCER_CPU is 0 on every row of every file (this experiment runs no reducer job), so the stack
has no reducer band. The loader asserts this and prints a warning if it ever stops holding.
"""
import csv
import math
import os
import re

import numpy as np
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import matplotlib.patches as mpatches
from matplotlib.lines import Line2D

plt.rcParams.update({'font.size': 14})
plt.rcParams['pdf.fonttype'] = 42
plt.rcParams['ps.fonttype'] = 42

HERE = os.path.dirname(os.path.abspath(__file__))

# ==============================================================================================
# Switches
# ==============================================================================================
TARGET_WORKERS = 32        # the only configuration in this result set
PLOT_DEVIATION = False     # error bars from the non-median repetitions

# The end-to-end trend spans 2^20 .. 2^30, i.e. three orders of magnitude in time, so BOTH axes are
# rendered: log separates the arms at every input size, linear shows the true cost at the large end
# (and squashes everything below 2^27, which is exactly what the linear view is for).
#
#   (log_y, filename suffix).  The log files keep the unsuffixed names the earlier run produced, so
#   anything already pointing at them still resolves.
E2E_Y_SCALES = [(True, ''), (False, '_LinearY')]

# NY Taxi 2^30 does NOT come from the 11.5-year file: that file tops out at 2^29, so the 2^30 point
# is taken from yellow_tripdata_20112026 (the longer extract). Set to False to end NY Taxi at 2^29
# and keep the whole series on one source file.
INCLUDE_NYTAXI_2POW30 = True

# ==============================================================================================
# End-to-end trend style: the micro-benchmark style (Microbenchmark/paper_plot_OHIST.py and
# Microbenchmark/paper_plot_OALLOC.py), at the micro-benchmark print scale.
#
# The paper shrinks every figure to its slot, so a font prints at (size x slot width / PDF width).
# The micro-benchmark panels (8 x 6.5 in canvas) print at 0.244 of their PDF width. This figure
# fills \columnwidth (3.33 in), and it prints at that same ratio when its PDF is 3.33 / 0.244 =
# 13.7 in wide - so at that width the micro-benchmark sizes below print exactly as large as there.
# It used to be 16 in wide, which printed every font and line 15% smaller than the micro-benchmarks.
# ==============================================================================================
COLUMN_FIG_WIDTH_IN = 13.7
# Height: each panel has the aspect ratio (width / height, about 1.10) of the OHIST panels of the
# micro-benchmark figure. The panels here are narrower, since each needs its own y tick labels.
TREND_FIG_SIZE = (COLUMN_FIG_WIDTH_IN, 6.62)

FS_TITLE = 16            # the panel titles (the micro-benchmarks have none; same as the job figures)
FS_LABEL = 15            # axis labels
FS_TICK = 14             # tick labels
FS_LEGEND = 15
LINE_LW = 2.5
MARKER_SZ = 8
LEGEND_LW = 3.0          # legend handles are drawn bolder than the lines, as in OHIST / OALLOC
LEGEND_MARKER_SZ = 10
SPINE_COLOR = '#222222'
SPINE_WIDTH = 1.2
LEGEND_BOX = dict(frameon=True, facecolor='#f8f9fa', edgecolor='#cccccc', framealpha=0.95)
# A thin white rim around every marker: at the small end of the linear axis all arms sit on top of
# each other near 0, and the rim keeps the overlapping markers apart.
MARKER_EDGE = dict(markeredgecolor='white', markeredgewidth=0.8)

# Print-size text, shared by every paper figure. The figure prints PRINTED_WIDTH_IN wide (\columnwidth,
# measured in the PDF), so s pt on this canvas prints at s / PT pt; the sizes below are PRINTED points.
PRINTED_WIDTH_IN = 3.34
PT = TREND_FIG_SIZE[0] / PRINTED_WIDTH_IN      # canvas points per printed point
FS_TITLE = 5.5 * PT
FS_LABEL = 5.5 * PT
FS_TICK = 5.0 * PT
FS_XPOW = 6.0 * PT        # 2^x tick labels: larger, because mathtext sets the exponent smaller
FS_LEGEND = 5.0 * PT
LINE_LW = 3.0             # lines and markers at the same scale as the text
MARKER_SZ = 10
LEGEND_LW = 3.5
LEGEND_MARKER_SZ = 12
# 11 labels (2^20 .. 2^30) do not fit side by side: every size keeps its tick, but only even
# exponents and the largest size are labelled.
X_LABEL_EVERY = 2
# Legend names: True the short names (NativeSpark, Weave, Rya, Opaque), as in the job figures;
# False the full names ('Rya (Doubly Oblivious)', ...).
LEGEND_SHORT_NAMES = False
# The full names are longer, so they are set FS_LEGEND_FULL; NativeSpark is shown without '(Baseline)'.
FS_LEGEND_FULL = 4.8 * PT
# ============== 👇👇👇 Modify START 👇👇👇 ==============
# Reason: the baselines' reference numbers in the paper (Weave [56], OPAQUE [71]) in the legend, with the
# threat models abbreviated (Comm. Obliv., Doubly Obliv.) so the legend stays clear of the last points | Approved: 2026-10-24
# Update the numbers if the paper's bibliography is renumbered.
# OPAQUE [69] -> [70] (paper version 26 adds a reference before it) | Approved: 2026-10-27
# OPAQUE [70] -> [71] (paper version 46 adds Apache Spark [69] before it) | Approved: 2026-10-31
# NativeSpark -> native Spark (the name in the paper's text) | Approved: 2026-10-31
LEGEND_FULL_OVERRIDE = {'native': 'native Spark',
                        'weave': 'Weave [56] (Comm. Obliv.)',
                        'rya': 'Rya (Doubly Obliv.)',
                        'opq_intra': 'Opaque-Quicksort [71] (Requires OM)',
                        'opq_osort': 'Opaque [71] (Doubly Obliv.)'}
LEGEND_SHORT = {'native': 'native Spark', 'weave': 'Weave [56]', 'rya': 'Rya',
                'opq_intra': 'Opaque-Quicksort [71]', 'opq_osort': 'Opaque [71]'}
# ============== 👆👆👆  Modify END  👆👆👆 ==============

# ==============================================================================================
# Arms
#
# Labels and hatches match the job figures (E2E_MapReduce_Jobs/paper_plot_All_Together.py). The
# legend lists the arms in the job figures' order (TREND_LEGEND_ORDER); Rya is drawn on top of
# the other lines and its legend name is bold, the trend's counterpart of the frame that marks
# Rya's bars there.
# ==============================================================================================
ARMS = [
    dict(key='rya', file='Rya.csv', short='Rya',
         label='Rya (Doubly Oblivious)',
         color='#ff7f0e', marker='^', hatch='.'),
    dict(key='weave', file='Weave.csv', short='Weave',
         label='Weave (Comm Oblivious)',
         color='#1f77b4', marker='s', hatch='//'),
    dict(key='opq_intra', file='Opaque-IntraSort.csv', short='Opq-QS',
         label='Opaque-Quicksort (Requires OM)',
         color='#9467bd', marker='D', hatch='xx'),
    dict(key='opq_osort', file='Opaque-OsortWhole.csv', short='Opq-OS',
         label='Opaque (Doubly Oblivious)',
         color='#d62728', marker='v', hatch='+'),
    dict(key='native', file='NativeSpark.csv', short='Native',
         label='NativeSpark (Baseline)',
         color='#2ca02c', marker='o', hatch=''),
]
ARM_BY_KEY = {a['key']: a for a in ARMS}
TREND_LEGEND_ORDER = ['native', 'weave', 'rya', 'opq_intra', 'opq_osort']
HIGHLIGHT_ARM = 'rya'

# ==============================================================================================
# Datasets. A family may span more than one source file: NY Taxi 2^20..2^29 comes from the
# 11.5-year extract and 2^30 from the longer one, so both prefixes map to the same family.
# ==============================================================================================
DATASETS = [
    dict(key='enron', title='Enron Email', out='Enron',
         prefixes=['Enron_Exploded_Rya_Input']),
    dict(key='nytaxi', title='NY Taxi - 11.5 year', out='NYTaxi',
         prefixes=['yellow_tripdata_20152026_Rya_Input', 'yellow_tripdata_20112026_Rya_Input']),
]

# ==============================================================================================
# The stacked breakdown
# ==============================================================================================
STACK = [
    ('PROTOCOL_CPU', 'Protocol CPU',                        '#1f77b4'),
    ('PROTOCOL_IO',  'Protocol I/O (Shuffle-in + Build-out)', '#aec7e8'),
    ('GC',           'GC Time (Avg/Worker)',                 '#d62728'),
    ('SHUFFLE_IO',   'Shuffle I/O (Avg/Worker)',             '#7f7f7f'),
    ('OTHER',        'Network Comm',         '#c7c7c7'),
]

bar_edge_color = '#333333'
bar_line_width = 0.8


# ==============================================================================================
# STEP 1: loader
# ==============================================================================================
def _num(row, key):
    """A column an arm does not have, or leaves blank, contributes nothing."""
    v = row.get(key)
    if v is None:
        return 0.0
    v = v.strip()
    if not v or v == '-':
        return 0.0
    try:
        return float(v)
    except ValueError:
        return 0.0


def family_of(input_file):
    """(family key, size exponent) for an InputFile cell, or (None, None)."""
    m = re.search(r'(.*)_2\^(\d+)\.csv$', input_file)
    if not m:
        return None, None
    base, size = m.group(1), int(m.group(2))
    for ds in DATASETS:
        if base in ds['prefixes']:
            return ds['key'], size
    return None, None


def load_arm(path):
    """{family: {size: metrics}}; metrics carry the median plus the raw totals for the spread."""
    out = {ds['key']: {} for ds in DATASETS}
    if not os.path.exists(path):
        print('  [!] %s not found - that arm will be missing from the figures.' % path)
        return out

    # CSVs written on different machines disagree on line endings and csv.reader only splits on
    # LF, so a CR-only file would arrive as a single row. Normalise first, then parse.
    with open(path, 'r', encoding='utf-8-sig', newline='') as f:
        text = f.read().replace('\r\n', '\n').replace('\r', '\n')

    reducer_cpu_seen = 0.0
    import io as _io
    for row in csv.DictReader(_io.StringIO(text)):
        if (row.get('ReducerJob') or '').strip() != '':
            continue                      # this figure is the shuffle-only trend
        try:
            if int(row['NumWorkers']) != TARGET_WORKERS:
                continue
        except (KeyError, TypeError, ValueError):
            continue

        fam, size = family_of(row.get('InputFile', ''))
        if fam is None:
            continue
        if fam == 'nytaxi' and size == 30 and not INCLUDE_NYTAXI_2POW30:
            continue

        w = float(row['NumWorkers'])
        rep = (row.get('Repetition') or '').strip().lower()

        total = _num(row, 'TOTAL_TIME(s)')
        slot = out[fam].setdefault(size, {'median': None, 'raw_totals': []})

        if rep not in ('median', 'average'):
            # The warm-up repetition is reported but excluded from the median upstream; keep it out
            # of the spread as well, or the error bar would describe a run nobody reports.
            if not rep.startswith('1(warmup'):
                slot['raw_totals'].append(total)
            continue

        # Protocol I/O: every shuffle-in and every build-out column this arm has.
        io_cols = [c for c in row if re.match(r'^\w+_(IN|OUT)\(s\)$', c or '')]
        protocol_io = sum(_num(row, c) for c in io_cols)

        protocol_cpu = _num(row, 'PROTOCOL_CPU(s)')
        reducer_cpu_seen = max(reducer_cpu_seen, _num(row, 'REDUCER_CPU(s)'))
        gc = _num(row, 'JVM_GC_TIME(s)') / w
        shuffle_io = (_num(row, 'SHUFFLE_READ_WAIT(s)') + _num(row, 'SHUFFLE_WRITE_DISK(s)')) / w
        other = max(0.0, total - protocol_cpu - protocol_io - gc - shuffle_io)

        slot['median'] = {
            'PROTOCOL_CPU': protocol_cpu,
            'PROTOCOL_IO': protocol_io,
            'GC': gc,
            'SHUFFLE_IO': shuffle_io,
            'OTHER': other,
            'TOTAL_TIME': total,
            'SHUFFLE_READ_MB': _num(row, 'SHUFFLE_READ(MB)'),
        }

    if reducer_cpu_seen > 1e-9:
        print('  [!] %s has REDUCER_CPU up to %.4f s, but this figure has no reducer band. '
              'Add one before trusting the stack.' % (os.path.basename(path), reducer_cpu_seen))
    return out


print('Loading the five arms (NumWorkers = %d, shuffle-only) ...' % TARGET_WORKERS)
DATA = {a['key']: load_arm(os.path.join(HERE, a['file'])) for a in ARMS}
for a in ARMS:
    counts = ', '.join('%s: %d sizes' % (ds['title'], len(DATA[a['key']][ds['key']])) for ds in DATASETS)
    print('  %-18s %s' % (a['short'], counts))


def sizes_of(fam_key, arm_keys):
    """Every input size any of `arm_keys` has a median for, sorted."""
    s = set()
    for k in arm_keys:
        s.update(sz for sz, v in DATA[k][fam_key].items() if v['median'] is not None)
    return sorted(s)


# ==============================================================================================
# STEP 2: end-to-end trend
# ==============================================================================================
def draw_trend(ax, fam, arm_keys, log_y, y_label=''):
    sizes = sizes_of(fam['key'], arm_keys)
    if not sizes:
        ax.text(0.5, 0.5, 'No Data', ha='center', va='center', fontsize=15)
        return

    for k in arm_keys:
        arm = ARM_BY_KEY[k]
        xs, ys, errs = [], [], []
        for sz in sizes:
            slot = DATA[k][fam['key']].get(sz)
            if not slot or slot['median'] is None:
                continue
            xs.append(sz)
            ys.append(slot['median']['TOTAL_TIME'])
            raw = slot['raw_totals']
            errs.append(np.std(raw) if len(raw) > 1 else 0.0)
        if not xs:
            continue
        kws = dict(linewidth=LINE_LW, markersize=MARKER_SZ, color=arm['color'],
                   marker=arm['marker'], label=arm['label'],
                   zorder=4 if k == HIGHLIGHT_ARM else 3, **MARKER_EDGE)
        if PLOT_DEVIATION:
            ax.errorbar(xs, ys, yerr=errs, capsize=4, capthick=1.5, **kws)
        else:
            ax.plot(xs, ys, linestyle='-', **kws)

    ax.set_title(fam['title'], fontsize=FS_TITLE, pad=10)
    ax.set_xlabel('# key-value pairs ($n$)', fontsize=FS_LABEL)
    if y_label:
        ax.set_ylabel(y_label, fontsize=FS_LABEL)
    if log_y:
        ax.set_yscale('log')
    # The linear axis keeps matplotlib's 5% margin below 0, as the micro-benchmarks do. Pinning it
    # at 0 cut the markers of every small input size in half on the x axis.

    dense = list(range(min(sizes), max(sizes) + 1))
    ax.set_xticks(dense)
    shown = [x for x in dense if x in sizes and ((x - min(sizes)) % X_LABEL_EVERY == 0 or x == max(sizes))]
    ax.set_xticklabels([r'$2^{%d}$' % x if x in shown else '' for x in dense], fontsize=FS_XPOW)
    ax.tick_params(axis='y', labelsize=FS_TICK)
    ax.grid(True, which='major', linestyle='--', alpha=0.5, zorder=0)
    if log_y:
        ax.grid(True, which='minor', axis='y', linestyle='--', alpha=0.3, zorder=0)
    for sp in ax.spines.values():
        sp.set_linewidth(SPINE_WIDTH)
        sp.set_edgecolor(SPINE_COLOR)


def render_trend(arm_keys, fname, log_y, suptitle=None):
    fig, axes = plt.subplots(1, 2, figsize=TREND_FIG_SIZE)
    y = 'Time (s)' + (', log scale' if log_y else '')
    draw_trend(axes[0], DATASETS[0], arm_keys, log_y, y_label=y)
    draw_trend(axes[1], DATASETS[1], arm_keys, log_y, y_label='')

    # The same legend in the upper-left corner of both panels, whose curves stay low on the left, in the
    # micro-benchmarks' box.
    order = [k for k in TREND_LEGEND_ORDER if k in arm_keys]
    def legend_name(k):
        if LEGEND_SHORT_NAMES:
            return LEGEND_SHORT[k]
        return LEGEND_FULL_OVERRIDE.get(k, ARM_BY_KEY[k]['label'])

    for ax in axes:
        handles = [Line2D([0], [0], color=ARM_BY_KEY[k]['color'], marker=ARM_BY_KEY[k]['marker'],
                          linestyle='-', linewidth=LEGEND_LW, markersize=LEGEND_MARKER_SZ,
                          label=legend_name(k), **MARKER_EDGE)
                   for k in order]
        leg = ax.legend(handles=handles, loc='upper left', ncol=1,
                        fontsize=FS_LEGEND if LEGEND_SHORT_NAMES else FS_LEGEND_FULL,
                        handlelength=1.8, handletextpad=0.5, borderpad=0.4, labelspacing=0.35,
                        **LEGEND_BOX)
        for t in leg.get_texts():
            if t.get_text() == legend_name(HIGHLIGHT_ARM):
                t.set_fontweight('bold')
    if suptitle:
        fig.suptitle(suptitle, fontsize=FS_TITLE, y=0.995)
    plt.tight_layout(pad=0.4, w_pad=0.8)
    fig.savefig(os.path.join(HERE, fname + '.png'), dpi=300)
    fig.savefig(os.path.join(HERE, fname + '.pdf'), format='pdf', bbox_inches='tight')
    plt.close(fig)
    print('  [OK] %s.png / .pdf' % fname)


# ==============================================================================================
# STEP 3: per-input-size breakdown
# ==============================================================================================
def draw_breakdown_cell(ax, fam_key, size, normalized):
    """One input size: five stacked bars, one per arm."""
    xs = np.arange(len(ARMS))
    for i, arm in enumerate(ARMS):
        slot = DATA[arm['key']][fam_key].get(size)
        if not slot or slot['median'] is None:
            ax.text(i, 0.02, 'n/a', ha='center', va='bottom', fontsize=9, color='#888888')
            continue
        m = slot['median']
        denom = m['TOTAL_TIME'] if (normalized and m['TOTAL_TIME'] > 0) else 1.0
        bottom = 0.0
        for comp, _lbl, colour in STACK:
            h = m[comp] / denom
            ax.bar(i, h, bottom=bottom, width=0.72, color=colour,
                   edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=arm['hatch'])
            bottom += h
        if not normalized:
            ax.text(i, bottom, '%.0f' % m['TOTAL_TIME'] if m['TOTAL_TIME'] >= 10 else '%.1f' % m['TOTAL_TIME'],
                    ha='center', va='bottom', fontsize=9, color='#222222')

    ax.set_xticks(xs)
    ax.set_xticklabels([a['short'] for a in ARMS], fontsize=10, rotation=30, ha='right')
    ax.set_title(r'$2^{%d}$' % size, fontsize=14, pad=6)
    ax.grid(True, axis='y', linestyle='--', alpha=0.45)
    ax.set_axisbelow(True)
    if normalized:
        ax.set_ylim(0, 1.0)
        ax.set_yticks([0, 0.25, 0.5, 0.75, 1.0])
        ax.set_yticklabels(['0', '25%', '50%', '75%', '100%'], fontsize=10)
    else:
        ax.tick_params(axis='y', labelsize=10)
    for sp in ax.spines.values():
        sp.set_linewidth(1.0)
        sp.set_edgecolor('#222222')


def render_breakdown(fam, normalized=False):
    sizes = sizes_of(fam['key'], [a['key'] for a in ARMS])
    if not sizes:
        print('  [!] no data for %s' % fam['title'])
        return

    ncol = 4
    nrow = int(math.ceil(len(sizes) / float(ncol)))
    fig, axes = plt.subplots(nrow, ncol, figsize=(4.4 * ncol, 4.3 * nrow + 1.5), squeeze=False)

    for idx, size in enumerate(sizes):
        ax = axes[idx // ncol][idx % ncol]
        draw_breakdown_cell(ax, fam['key'], size, normalized)
        if idx % ncol == 0:
            ax.set_ylabel('Share of end-to-end time' if normalized else 'Time (s)', fontsize=13)
    # Blank out the unused cells of the last row.
    for idx in range(len(sizes), nrow * ncol):
        axes[idx // ncol][idx % ncol].axis('off')

    comps = [mpatches.Patch(facecolor=c, edgecolor=bar_edge_color, linewidth=bar_line_width, label=l)
             for _k, l, c in STACK]
    arms = [mpatches.Patch(facecolor='#f0f0f0', edgecolor=bar_edge_color,
                           linewidth=bar_line_width, hatch=a['hatch'], label=a['label'])
            for a in ARMS]
    fig.legend(handles=comps + arms, loc='lower center', bbox_to_anchor=(0.5, 0.005),
               ncol=3, fontsize=12, frameon=False, handlelength=2.4, handleheight=1.3)

    kind = 'share of end-to-end time' if normalized else 'seconds'
    fig.suptitle('%s  -  phase breakdown vs input size  (%s, # Workers = %d)'
                 % (fam['title'], kind, TARGET_WORKERS), fontsize=16, y=0.995)

    legend_in = 1.35
    fig_h = fig.get_size_inches()[1]
    plt.tight_layout(rect=(0, legend_in / fig_h, 1, 1 - 0.35 / fig_h))
    fig.subplots_adjust(hspace=0.42, wspace=0.26)

    fname = 'Breakdown_Trend_%s_Workers=%d%s' % (fam['out'], TARGET_WORKERS,
                                                 '_Normalized' if normalized else '')
    fig.savefig(os.path.join(HERE, fname + '.png'), dpi=300)
    fig.savefig(os.path.join(HERE, fname + '.pdf'), format='pdf', bbox_inches='tight')
    plt.close(fig)
    print('  [OK] %s.png / .pdf' % fname)


# ==============================================================================================
# Render
# ==============================================================================================
if __name__ == '__main__':
    all_keys = [a['key'] for a in ARMS]
    no_quicksort = [k for k in all_keys if k != 'opq_intra']

    print('\nRendering the end-to-end trends (log and linear y) ...')
    for log_y, sfx in E2E_Y_SCALES:
        render_trend(all_keys, 'Trend_E2E_Workers=%d%s' % (TARGET_WORKERS, sfx), log_y)
        render_trend(no_quicksort,
                     'Trend_E2E_NoOpaqueQuicksort_Workers=%d%s' % (TARGET_WORKERS, sfx), log_y)

    print('\nRendering the per-input-size breakdowns ...')
    for ds in DATASETS:
        render_breakdown(ds, normalized=False)
        render_breakdown(ds, normalized=True)

    print('\nDone.')
