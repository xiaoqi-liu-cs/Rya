"""Timing side channel: per-worker CPU of Weave and Rya as one key becomes more popular.

Reads Weave_per_worker.csv and Rya_per_worker.csv in this folder (written by savePerWorkerCsv in
Experiment/Timing_Side_Channels/*/src/main/scala/*/IO/*SaveResultTiming.scala) and renders three
figures, Weave on top and Rya below:

  Timing_ReducerCPU_PerWorker     Figure 1: the Reducer Job CPU of the four workers, sorted
                                  high -> low (w1..w4)
  Timing_ProtocolCPU_LowerMedian  Figure 2: the Protocol CPU of the lower median worker, stacked by
                                  phase: HIST / OHIST at the bottom, ALLOC / OALLOC on top
  Timing_PhaseCPU_LowerMedian     Figure 3: each protocol phase on its own (HIST, ALLOC / OHIST,
                                  OALLOC), for the lower median worker of that phase

FIG_MEDIAN selects the median worker of Figures 2 and 3; 'upper' writes *_UpperMedian files instead.

Setup (README_Timing_Side_Channels.md): 2^27 rows, 2^20 keys, alpha = 2, four one-core workers,
perkeymedian. "Maximum key popularity" is the share of rows that carry the single popular key
(identicalP%_...); "Uniform" is random_... .

Columns used
  CPU(s)       one worker's compute wall time in one phase, with its shuffle-in and build-out windows
               removed; the README notes it is not a hardware thread-CPU clock. The arm's own result
               CSV (Weave.csv / Rya.csv) reports the mean of the four workers as <PHASE>_CPU(s).
  Worker       0..3. A 'driver' row (a phase that also ran on the driver) is not a worker; skipped.
  Repetition   1, 2, 3, ... are measured runs. 'Median' / 'Average' rows are summaries the arm
               writes, and a label containing 'warmup' is a declared warm-up; both are skipped.

Aggregation, identical for both arms
  Within one repetition the four workers are sorted high -> low first: Figure 1 keeps all four,
  Figures 2 and 3 keep the median worker (the 3rd value for the lower median). Across repetitions the
  bar is the median of those per-repetition values and the error bar is their standard deviation -
  the same median / std pair the end-to-end figures use. Sorting inside each repetition makes w1
  "the busiest worker of that run", whichever worker id that was.

  Figure 2 ranks the workers by their protocol total (both phases summed) and stacks the chosen
  worker's own two phases, so one bar is one worker. Its segments come from the repetition whose
  total is the median, so they add up to the bar exactly; the error bar is the std of the totals.
  A Figure 3 panel ranks the workers by that one phase alone, so its values can differ slightly from
  the matching segment of Figure 2.

Modified 2026-10-19 (see the Modify banners): this script lives in before_filter/ and reads the
unfiltered CSVs next to it (one declared warm-up, skipped, and five measured runs per cell); the
figures are written here too. The bar is still the median, and the error bar spans the 2nd .. 4th
fastest of the five runs (the fastest and the slowest run dropped, in every cell of both arms).
ERRBAR_MODE selects it.
"""
import csv
import io
import os
import re

import numpy as np
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import matplotlib.patches as mpatches
import matplotlib.lines as mlines
from matplotlib.legend_handler import HandlerBase
from matplotlib.ticker import FuncFormatter

plt.rcParams.update({'font.size': 14})
plt.rcParams['pdf.fonttype'] = 42
plt.rcParams['ps.fonttype'] = 42

HERE = os.path.dirname(os.path.abspath(__file__))
# ============== 👇👇👇 Modify START 👇👇👇 ==============
# Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
# The per-worker CSVs: the unfiltered runs, next to this script (before_filter/); the figures are
# written here as well.
DATA_DIR = HERE
# ============== 👆👆👆  Modify END  👆👆👆 ==============

# ==============================================================================================
# Style: the micro-benchmark sizes (Microbenchmark/paper_plot_OHIST.py, paper_plot_OALLOC.py) at the
# micro-benchmark print scale. A figure that fills \columnwidth prints at the same ratio as the
# micro-benchmark panels when it is 13.7 in wide, as in E2E_MapReduce_Shuffle_Trend.
# ==============================================================================================
COLUMN_FIG_WIDTH_IN = 13.7
FIG_SIZE = (COLUMN_FIG_WIDTH_IN, 8.6)

FS_TITLE = 16            # panel titles (the arm names)
FS_LABEL = 15            # axis labels
FS_TICK = 14             # tick labels
FS_LEGEND = 15
SPINE_COLOR = '#222222'
SPINE_WIDTH = 1.2
BAR_EDGE_COLOR = '#333333'
BAR_EDGE_WIDTH = 0.8
GROUP_FILL = 0.8         # the bars of one group share 0.8 of the 1.0 slot
# Figure 2 draws one bar per slot.
#   FIG2_BAR_GAP   False: neighbouring bars touch, each filling its slot.
#                  True:  a gap between them, each bar FIG2_BAR_WIDTH of its slot.
#   FIG2_WIDTH_IN  the figure width. Touching bars fill the plot, so the bar width follows the plot
#                  width and FIG2_BAR_EDGE_PAD. The one-row legend sets the floor: with the Std. Dev.
#                  key it needs 6.5 in, without it (FIG2_LEGEND_SHOW_STD = False) about 4.7 in. At
#                  4.9 in the bars are about 0.6 in wide. 13.7 in is the column-wide print scale of
#                  the other figures; the script prints the \includegraphics width that keeps it.
#   FIG2_LEGEND_SHOW_STD  the error bars are still drawn; without their legend key the caption
#                  has to say what they show.
FIG2_BAR_GAP = False
FIG2_BAR_WIDTH = 0.5
FIG2_WIDTH_IN = 4.9
FIG2_BAR_EDGE_PAD = 0.25  # without gaps, the space left between the outer bars and the spines (slots)
FIG2_LEGEND_SHOW_STD = False

# The two stacked panels of Figures 1 and 2 (Weave above Rya).
#   True   a gap between the panels, with the arm name as a title above each one.
#   False  the panels touch; the arm name moves into the upper-left corner of its panel, and the
#          y range is raised to PANEL_LABEL_HEADROOM x the tallest bar (error bar included) so the
#          name clears the bars.
FIG1_PANEL_GAP = True
FIG2_PANEL_GAP = True
PANEL_LABEL_HEADROOM = 1.25
# Figures 1 and 2 label the x axis of the upper (Weave) panel too, not only the bottom one. Ignored when
# the panels touch, where those labels would sit on the shared edge.
X_TICKLABELS_ON_EVERY_PANEL = True

# The combined figure (Timing_Combined): both results in one column-wide figure, for the paper.
# Rows: Weave, Rya. Columns: (a) the reducer job of all four workers, sorted high -> low (as in
# Figure 1), and (b) the protocol of the median worker, stacked by phase (as in Figure 2). It is one
# \columnwidth float instead of Figures 1 and 2 side by side in a figure* across both columns, and
# at \columnwidth its text prints at the size of the other figures.
COMBINED_FIG_SIZE = (COLUMN_FIG_WIDTH_IN, 7.4)
# (a) : (b). At 2.65 : 1 the touching bars of (b) are about 0.5 in wide (0.64 in at 1.9 : 1).
COMBINED_WIDTH_RATIOS = (2.65, 1.0)
COMBINED_TITLES = ('Reducer job, all four workers', 'Protocol, lower-median worker')
COMBINED_Y_LABEL = 'CPU time (s)'
# The tick label of the uniform dataset in both columns. 'Uniform' (0.77 in at 14 pt) collides with
# its neighbour once (b)'s bars are narrower than about 0.56 in; 'Unif.' (0.43 in) leaves room down
# to about 0.4 in. Both columns use the same label so their x axes read alike.
COMBINED_UNIFORM_TICK = 'Unif.'

# Print-size text, shared by every paper figure. The figure prints PRINTED_WIDTH_IN wide (\columnwidth,
# measured in the PDF), so s pt on this canvas prints at s / PT pt; the sizes below are PRINTED points.
PRINTED_WIDTH_IN = 3.34
PT = COLUMN_FIG_WIDTH_IN / PRINTED_WIDTH_IN    # canvas points per printed point
FS_TITLE = 5.5 * PT
FS_LABEL = 5.5 * PT
FS_TICK = 5.0 * PT
FS_LEGEND = 5.0 * PT
# Combined figure:
#   * no column titles: what each column shows goes into the caption;
#   * in (b) the bars touch, and each is COMBINED_PROTOCOL_BAR_SCALE bars of (a) wide, which sets the
#     width ratio of the two columns;
#   * (b) labels every slot; when the labels do not fit side by side they are set at COMBINED_B_ROTATION
#     degrees;
#   * one x-axis label centred under both columns: (b) is too narrow for its own;
#   * 'U' for the uniform dataset (the caption says what U stands for).
COMBINED_SHOW_TITLES = False
COMBINED_PROTOCOL_BAR_WIDTH = 1.0                   # touching bars (FIG2_BAR_EDGE_PAD at both ends)
COMBINED_PROTOCOL_BAR_SCALE = 1.4
COMBINED_WIDTH_RATIOS = None        # derived in render_combined from COMBINED_PROTOCOL_BAR_SCALE
COMBINED_B_ROTATION = 45
# Each row's two columns share one y range, so (b) needs no y tick labels and sits closer to (a).
COMBINED_SHARE_Y = True
COMBINED_UNIFORM_TICK = 'U'
COMBINED_FIG_SIZE = (COLUMN_FIG_WIDTH_IN, 7.6)


def combined_width_ratios(n_slots):
    """(a) : (b) such that one touching bar of (b) is COMBINED_PROTOCOL_BAR_SCALE bars of (a) wide."""
    bar_a = GROUP_FILL / NUM_WORKERS / n_slots         # one bar of (a), as a fraction of (a)'s width
    bar_b = 1.0 / (n_slots + 2 * FIG2_BAR_EDGE_PAD)     # one bar of (b), as a fraction of (b)'s width
    return (1.0, COMBINED_PROTOCOL_BAR_SCALE * bar_a / bar_b)

# Error bars (std over repetitions): the style of the end-to-end job figures, with the same legend key.
PLOT_DEVIATION = True
ERR_COLOR = '#8b1a73'
ERR_LINEWIDTH = 1.5
ERR_CAPSIZE = 4.0
ERR_HALO_EXTRA = 2.2     # how much wider the white halo is than the coloured line
# ============== 👇👇👇 Modify START 👇👇👇 ==============
# Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
# 'trimmed': from the 2nd fastest to the 2nd slowest run (with five runs: the middle three; with
#            fewer than five runs, the fastest .. slowest run);
# 'minmax' : from the fastest to the slowest run;
# 'std'    : the earlier +-np.std, centred on the bar.
ERRBAR_MODE = 'trimmed'
# The error-bar key in the legends of Figures 1, 3 and the combined figure, as before (Figure 2 keeps
# FIG2_LEGEND_SHOW_STD). 'trimmed' is labelled Min-Max: the bar spans the min and max of the middle
# three runs, which the caption states. False drops the key from every figure.
LEGEND_SHOW_ERRBAR_KEY = True
STD_LABEL = {'trimmed': 'Min–Max', 'minmax': 'Min\u2013Max', 'std': 'Std. Dev.'}[ERRBAR_MODE]
# ============== 👆👆👆  Modify END  👆👆👆 ==============

BAR_STAT = 'median'      # the bar height across repetitions: 'median' or 'mean'

# Margins in inches.
LEGEND_BOTTOM_IN = 0.08  # legend distance from the bottom edge
LEGEND_GAP_IN = 0.10     # between the x-axis label and the legend

# ==============================================================================================
# Experiment
# ==============================================================================================
NUM_WORKERS = 4
REDUCER_JOB = 'perkeymedian'
INPUT_SUFFIX = '_2^27Rows_2^20Keys_2Cols.csv'
UNIFORM = 0              # the popularity slot of random_... (no popular key)

# The six measured points; group 3 (5, 15, 25, 35, 45) is not used.
FIG1_POPULARITY = [UNIFORM, 10, 20, 30, 40, 49]
FIG2_POPULARITY = [UNIFORM, 10, 20, 30, 40, 49]
# A popularity no arm has measured yet is kept as an empty slot, so the x axis already has its final
# shape. Set True to drop such slots instead.
DROP_EMPTY_SLOTS = True

X_LABEL = 'Maximum Key Popularity (%)'

ARMS = [
    dict(key='weave', file='Weave_per_worker.csv', label='Weave (Comm Oblivious)', short='Weave',
         protocol=('HIST', 'ALLOC')),
    dict(key='rya', file='Rya_per_worker.csv', label='Rya (Doubly Oblivious)', short='Rya',
         protocol=('OHIST', 'OALLOC')),
]
REDUCER_PHASE = 'REDUCER'

# Figures 2 and 3 show one worker: the median one. Four workers have no single median; with the
# workers sorted high -> low inside every repetition, the upper median is the 2nd value and the lower
# median the 3rd. The lower median was chosen: its Weave series fall at every step, where the upper
# median's HIST stalls between 10% and 30%.
FIG_MEDIAN = 'lower'     # 'lower' or 'upper'
MEDIAN_RANK = {'upper': NUM_WORKERS // 2 - 1, 'lower': NUM_WORKERS // 2}   # indices 1 and 2
FIG3_POPULARITY = FIG2_POPULARITY

# Colours. Figure 1 draws its four ranks as one ordinal orange ramp (dark = busiest), orange being the
# Reducer Job CPU colour of the end-to-end job figures. Figure 2 stacks the two protocol phases in two
# steps of the Protocol CPU blue of those figures, the first phase darker; Figure 3 has one series per
# panel, in that blue. Both ramps pass the dataviz --ordinal checks (monotone lightness, visible
# steps, light end >= 2:1 on white, single hue).
RANK_COLORS = ['#8c2d04', '#d94801', '#f16913', '#fd8d3c']
RANK_LABELS = [r'$w_1$', r'$w_2$', r'$w_3$', r'$w_4$']   # sorted high -> low; say so in the caption
PHASE_COLOR = '#1f77b4'
PROTOCOL_PHASE_COLORS = ['#1f77b4', '#74a9cf']   # bottom -> top: HIST / OHIST, ALLOC / OALLOC


def median_label(which):
    return '%s median of %d workers' % (which.capitalize(), NUM_WORKERS)


# ==============================================================================================
# STEP 1: loader
# ==============================================================================================
_IDENTICAL = re.compile(r'^identical(\d+)%' + re.escape(INPUT_SUFFIX) + r'$')


def popularity_of(input_file):
    """The popularity slot of an InputFile cell, or None for a file outside this experiment."""
    name = input_file.strip()
    if name == 'random' + INPUT_SUFFIX:
        return UNIFORM
    m = _IDENTICAL.match(name)
    return int(m.group(1)) if m else None


def load_arm(arm):
    """{popularity: {repetition: {phase: {worker: cpu}}}} from one arm's per-worker CSV."""
    # ============== 👇👇👇 Modify START 👇👇👇 ==============
    # Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
    path = os.path.join(DATA_DIR, arm['file'])
    # ============== 👆👆👆  Modify END  👆👆👆 ==============
    out = {}
    if not os.path.exists(path):
        print('  [!] %s not found - %s will be drawn empty.' % (arm['file'], arm['label']))
        return out

    # CSVs written on different machines disagree on line endings and csv.reader only splits on LF,
    # so a CR-only file would arrive as a single row. Normalise first, then parse.
    with open(path, 'r', encoding='utf-8-sig', newline='') as f:
        text = f.read().replace('\r\n', '\n').replace('\r', '\n')

    foreign = set()
    for row in csv.DictReader(io.StringIO(text)):
        if (row.get('ReducerJob') or '').strip() != REDUCER_JOB:
            continue
        try:
            if int(row['NumWorkers']) != NUM_WORKERS:
                continue
        except (KeyError, TypeError, ValueError):
            continue
        pop = popularity_of(row.get('InputFile') or '')
        if pop is None:
            foreign.add((row.get('InputFile') or '').strip())
            continue
        rep = (row.get('Repetition') or '').strip()
        if rep.lower() in ('median', 'average') or 'warmup' in rep.lower():
            continue
        worker = (row.get('Worker') or '').strip()
        if not worker.isdigit():
            continue                      # the 'driver' row
        try:
            cpu = float(row['CPU(s)'])
        except (KeyError, TypeError, ValueError):
            continue
        (out.setdefault(pop, {}).setdefault(rep, {})
            .setdefault((row.get('Phase') or '').strip(), {}))[int(worker)] = cpu

    if foreign:
        print('  [!] %s: rows for other inputs skipped: %s' % (arm['file'], ', '.join(sorted(foreign))))
    return out


def worker_values(rep_data, phases):
    """The four workers' CPU summed over `phases` in one repetition, or None if any is missing."""
    vals = []
    for w in range(NUM_WORKERS):
        s = 0.0
        for ph in phases:
            v = rep_data.get(ph, {}).get(w)
            if v is None:
                return None
            s += v
        vals.append(s)
    return vals


# ============== 👇👇👇 Modify START 👇👇👇 ==============
# Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
def spread(a, centre):
    """(down, up) of the error bar from the bar top `centre`, as ERRBAR_MODE says."""
    a = np.sort(np.asarray(a, dtype=float))
    if len(a) < 2:
        return (0.0, 0.0)
    if ERRBAR_MODE == 'std':
        s = float(np.std(a))
        return (s, s)
    if ERRBAR_MODE == 'trimmed' and len(a) >= 5:
        a = a[1:-1]                      # drop the fastest and the slowest run
    return (max(centre - float(a[0]), 0.0), max(float(a[-1]) - centre, 0.0))


# ============== 👆👆👆  Modify END  👆👆👆 ==============
def summarize(samples):
    """(bar height, error bar) of one quantity's per-repetition values."""
    a = np.asarray(samples, dtype=float)
    centre = float(np.median(a)) if BAR_STAT == 'median' else float(np.mean(a))
    # ============== 👇👇👇 Modify START 👇👇👇 ==============
    # Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
    return centre, spread(a, centre)
    # ============== 👆👆👆  Modify END  👆👆👆 ==============


def per_repetition(arm, pop, phases, reduce_fn):
    """reduce_fn(four worker values) for every complete repetition of `pop`, as rows."""
    rows = []
    for rep, d in sorted(arm['data'].get(pop, {}).items()):
        v = worker_values(d, phases)
        if v is None:
            print('  [!] %s %s rep %s: a worker or phase is missing - repetition skipped.'
                  % (arm['key'], tick_label(pop), rep))
            continue
        rows.append(reduce_fn(v))
    return rows


def reducer_ranks(arm, pop):
    """Figure 1 cell: [(centre, std)] for ranks w1..w4, or None when not measured."""
    rows = per_repetition(arm, pop, (REDUCER_PHASE,), lambda v: sorted(v, reverse=True))
    if not rows:
        return None
    m = np.array(rows)
    return [summarize(m[:, r]) for r in range(NUM_WORKERS)]


def worker_rank(arm, pop, phases, rank):
    """[(centre, std)] of the rank-th highest worker (0 = busiest), its CPU summed over `phases`, or
    None when not measured. Figure 2 passes every protocol phase, Figure 3 a single one, so a
    Figure 3 panel ranks the workers by that phase alone."""
    rows = per_repetition(arm, pop, phases, lambda v: sorted(v, reverse=True)[rank])
    if not rows:
        return None
    return [summarize(rows)]


def protocol_breakdown(arm, pop, rank):
    """Figure 2 cell: (per-phase segment heights, total, total std) of the rank-th highest worker by
    protocol total, or None when not measured.

    In every repetition the workers are ranked by their protocol total and the chosen worker's own
    per-phase CPU is kept, so the segments of one bar belong to one worker. Across repetitions the
    segments are those of the repetition whose total is the median (the mean of the two middle ones
    for an even count), so they add up to the bar; with BAR_STAT = 'mean' they are the per-phase means.
    """
    totals, segments = [], []
    for rep, d in sorted(arm['data'].get(pop, {}).items()):
        per_phase = [worker_values(d, (ph,)) for ph in arm['protocol']]
        if any(v is None for v in per_phase):
            print('  [!] %s %s rep %s: a worker or phase is missing - repetition skipped.'
                  % (arm['key'], tick_label(pop), rep))
            continue
        worker_total = [sum(v[w] for v in per_phase) for w in range(NUM_WORKERS)]
        w = sorted(range(NUM_WORKERS), key=lambda i: worker_total[i], reverse=True)[rank]
        totals.append(worker_total[w])
        segments.append([v[w] for v in per_phase])
    if not totals:
        return None

    tot, seg = np.asarray(totals), np.asarray(segments)
    if BAR_STAT == 'median':
        order = np.argsort(tot, kind='stable')
        n = len(order)
        centre_segments = seg[order[(n - 1) // 2: n // 2 + 1]].mean(axis=0)
    else:
        centre_segments = seg.mean(axis=0)
    # ============== 👇👇👇 Modify START 👇👇👇 ==============
    # Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
    total = float(centre_segments.sum())
    return list(centre_segments), total, spread(tot, total)
    # ============== 👆👆👆  Modify END  👆👆👆 ==============


def tick_label(pop):
    return 'Uniform' if pop == UNIFORM else str(pop)


print('Loading the per-worker timings ...')
for arm in ARMS:
    arm['data'] = load_arm(arm)
    counts = ', '.join('%s: %d' % (tick_label(p), len(r)) for p, r in sorted(arm['data'].items()))
    print('  %-24s repetitions per popularity  %s' % (arm['label'], counts))


# ==============================================================================================
# STEP 2: drawing
# ==============================================================================================
class StdDevKey(object):
    """Legend handle standing for the error bars; HandlerStdDev draws it."""
    def get_label(self):
        return STD_LABEL


class HandlerStdDev(HandlerBase):
    """Draws the error-bar key as an error bar: a vertical line with a cap at each end, in the same
    colour, line width and cap size as the bars in the panels (all in points)."""
    def create_artists(self, legend, orig_handle, xdescent, ydescent, width, height,
                       fontsize, trans):
        cx = 0.5 * width - xdescent
        y0, y1 = -ydescent, height - ydescent
        hc = ERR_CAPSIZE   # errorbar draws a cap 2 * capsize points wide
        kw = dict(color=ERR_COLOR, linewidth=ERR_LINEWIDTH, solid_capstyle='butt', transform=trans)
        return [mlines.Line2D([cx, cx], [y0, y1], **kw),
                mlines.Line2D([cx - hc, cx + hc], [y0, y0], **kw),
                mlines.Line2D([cx - hc, cx + hc], [y1, y1], **kw)]


def draw_error_bars(ax, xs, ys, errs):
    """The std as an error bar over a white halo, only where there is a measured spread."""
    # ============== 👇👇👇 Modify START 👇👇👇 ==============
    # Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
    keep = [i for i in range(len(xs)) if sum(errs[i]) > 0]   # errs[i] = (down, up)
    # ============== 👆👆👆  Modify END  👆👆👆 ==============
    if not (PLOT_DEVIATION and keep):
        return
    # ============== 👇👇👇 Modify START 👇👇👇 ==============
    # Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
    ex, ey, ee = np.asarray(xs)[keep], np.asarray(ys)[keep], np.asarray(errs)[keep].T   # 2 x N
    # ============== 👆👆👆  Modify END  👆👆👆 ==============
    ax.errorbar(ex, ey, yerr=ee, fmt='none', ecolor='white',
                elinewidth=ERR_LINEWIDTH + ERR_HALO_EXTRA,
                capsize=ERR_CAPSIZE + 0.6, capthick=ERR_LINEWIDTH + ERR_HALO_EXTRA, zorder=4)
    ax.errorbar(ex, ey, yerr=ee, fmt='none', ecolor=ERR_COLOR, elinewidth=ERR_LINEWIDTH,
                capsize=ERR_CAPSIZE, capthick=ERR_LINEWIDTH, zorder=5)


def draw_grouped(ax, cells, colors):
    """cells[g] is a list of (centre, std), one per series, or None for a slot not measured yet."""
    n_series = len(colors)
    x = np.arange(len(cells))
    width = GROUP_FILL / n_series
    have = [g for g in range(len(cells)) if cells[g] is not None]
    for s in range(n_series):
        xs = x[have] + (s - (n_series - 1) / 2.0) * width
        ys = [cells[g][s][0] for g in have]
        es = [cells[g][s][1] for g in have]
        ax.bar(xs, ys, width, color=colors[s], edgecolor=BAR_EDGE_COLOR,
               linewidth=BAR_EDGE_WIDTH, zorder=2)
        draw_error_bars(ax, xs, ys, es)


def draw_stacked(ax, cells, colors, width=GROUP_FILL):
    """cells[g] is (segment heights, total, total std), or None for a slot not measured yet. The
    segments stack bottom-up in the order of `colors`; the error bar sits on the total."""
    have = [g for g in range(len(cells)) if cells[g] is not None]
    if not have:
        return
    xs = np.arange(len(cells))[have]
    bottom = np.zeros(len(have))
    for s, colour in enumerate(colors):
        h = np.array([cells[g][0][s] for g in have])
        ax.bar(xs, h, width, bottom=bottom, color=colour, edgecolor=BAR_EDGE_COLOR,
               linewidth=BAR_EDGE_WIDTH, zorder=2)
        bottom += h
    draw_error_bars(ax, xs, [cells[g][1] for g in have], [cells[g][2] for g in have])


def grouped_top(cells):
    """The highest bar top, error bar included, of draw_grouped cells (0 when nothing is drawn)."""
    # ============== 👇👇👇 Modify START 👇👇👇 ==============
    # Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
    return max([m + e[1] for c in cells if c is not None for m, e in c] or [0.0])
    # ============== 👆👆👆  Modify END  👆👆👆 ==============


def stacked_top(cells):
    """The highest bar top, error bar included, of draw_stacked cells (0 when nothing is drawn)."""
    # ============== 👇👇👇 Modify START 👇👇👇 ==============
    # Reason: unfiltered data (before_filter/), error bars = middle 3 of 5 runs | Approved: 2026-10-19
    return max([c[1] + c[2][1] for c in cells if c is not None] or [0.0])
    # ============== 👆👆👆  Modify END  👆👆👆 ==============


def style_axes(ax, n_slots, title, y_label, gap=True, top_value=0.0):
    """Title, labels, limits, grid and spines. Without a gap (see FIG2_PANEL_GAP) the title is
    written inside the upper-left corner and the y range is raised so it clears top_value."""
    if gap or top_value <= 0:
        ax.set_title(title, fontsize=FS_TITLE, pad=8)
        ax.set_ylim(bottom=0)
    else:
        ax.text(0.012, 0.955, title, transform=ax.transAxes, ha='left', va='top',
                fontsize=FS_TITLE, zorder=6)
        ax.set_ylim(0, top_value * PANEL_LABEL_HEADROOM)
    ax.set_ylabel(y_label, fontsize=FS_LABEL)
    ax.set_xlim(-0.5, n_slots - 0.5)
    ax.tick_params(axis='y', labelsize=FS_TICK)
    ax.grid(True, axis='y', linestyle='--', alpha=0.5)
    ax.set_axisbelow(True)
    for sp in ax.spines.values():
        sp.set_linewidth(SPINE_WIDTH)
        sp.set_edgecolor(SPINE_COLOR)


def print_width_hint(fig):
    """The saved PDF's width and the \\includegraphics width that prints it at the micro-benchmark
    scale. The PDF is cropped to its content plus a 0.1 in pad; a figure that fills \\columnwidth
    prints at that scale when the cropped PDF is COLUMN_FIG_WIDTH_IN wide."""
    pdf_width_in = fig.get_tightbbox(fig.canvas.get_renderer()).width + 0.2
    return ('(PDF %.1f in wide: \\includegraphics[width=%.2f\\columnwidth] keeps the '
            'micro-benchmark font size)' % (pdf_width_in, pdf_width_in / COLUMN_FIG_WIDTH_IN))


def label_x_axes(axes, pops, gap=True, uniform_label=None):
    """Tick labels under the bottom panel, and under the panels above it as well when
    X_TICKLABELS_ON_EVERY_PANEL and there is a gap to hold them; the axis label only at the bottom.
    `uniform_label` replaces the uniform dataset's tick label (see COMBINED_UNIFORM_TICK)."""
    labels = [uniform_label if (p == UNIFORM and uniform_label) else tick_label(p) for p in pops]
    axes[-1].set_xticks(np.arange(len(pops)))
    axes[-1].set_xticklabels(labels, fontsize=FS_TICK)
    axes[-1].set_xlabel(X_LABEL, fontsize=FS_LABEL)
    for ax in axes[:-1]:
        ax.tick_params(axis='x', labelbottom=X_TICKLABELS_ON_EVERY_PANEL and gap, labelsize=FS_TICK)


def finish_layout(fig, handles, labels, title=None, joined_axes=None):
    """Legend in one row along the bottom edge, then the panels fitted into the space above it.
    `joined_axes`, a top-to-bottom column of panels, are pushed together with no gap between them."""
    h = fig.get_figheight()
    # columnspacing 1.2 as in the end-to-end job figures.
    leg = fig.legend(handles, labels, loc='lower center', bbox_to_anchor=(0.5, LEGEND_BOTTOM_IN / h),
                     ncol=len(handles), fontsize=FS_LEGEND, frameon=False,
                     handlelength=2.2, handleheight=1.3, columnspacing=1.2, handletextpad=0.6,
                     handler_map={StdDevKey: HandlerStdDev()},
                     title=title, title_fontsize=FS_LEGEND)
    fig.canvas.draw()
    leg_box = leg.get_window_extent()
    if leg_box.width > fig.bbox.width:
        print('  [!] the legend (%.1f in) is wider than the figure (%.1f in) - widen the figure.'
              % (leg_box.width / fig.dpi, fig.get_figwidth()))
    leg_top = leg_box.transformed(fig.transFigure.inverted()).y1
    # pad 0.4 (fontsize units) instead of the default 1.08, which left a wide band above the legend.
    fig.tight_layout(rect=(0, leg_top + LEGEND_GAP_IN / h, 1, 1), pad=0.4, h_pad=1.2)
    if joined_axes is not None:
        join_panels(joined_axes)


def join_panels(axes):
    """Close the gap between a column of panels (tight_layout keeps top / bottom / left / right).

    On the shared edge the upper panel's x tick marks would poke into the panel below, so they are
    removed; and a lower panel's top y tick label that lands on the edge would collide with the '0'
    of the panel above, so that one label is left blank."""
    fig = axes[0].figure
    fig.subplots_adjust(hspace=0)
    for ax in axes[:-1]:
        ax.tick_params(axis='x', which='both', bottom=False)
    fig.canvas.draw()                 # the y ticks depend on the final panel height
    for ax in axes[1:]:
        ymin, ymax = ax.get_ylim()
        ticks = [t for t in ax.get_yticks() if ymin <= t <= ymax]
        if ticks and ymax - max(ticks) < 0.06 * (ymax - ymin):
            top = max(ticks)
            ax.yaxis.set_major_formatter(
                FuncFormatter(lambda v, _pos, top=top: '' if np.isclose(v, top) else '%g' % v))


def render(name, pops, cell_fn, colors, series_labels, y_label, gap=True):
    cells = {arm['key']: [cell_fn(arm, p) for p in pops] for arm in ARMS}
    if DROP_EMPTY_SLOTS:
        keep = [i for i in range(len(pops)) if any(cells[a['key']][i] is not None for a in ARMS)]
        pops = [pops[i] for i in keep]
        cells = {k: [v[i] for i in keep] for k, v in cells.items()}

    fig, axes = plt.subplots(len(ARMS), 1, figsize=FIG_SIZE, sharex=True)
    for ax, arm in zip(axes, ARMS):
        draw_grouped(ax, cells[arm['key']], colors)
        style_axes(ax, len(pops), arm['label'], y_label, gap, grouped_top(cells[arm['key']]))
    label_x_axes(axes, pops, gap)

    handles = [mpatches.Patch(facecolor=c, edgecolor=BAR_EDGE_COLOR, linewidth=BAR_EDGE_WIDTH)
               for c in colors]
    labels = list(series_labels)
    if PLOT_DEVIATION and LEGEND_SHOW_ERRBAR_KEY:   # Modified 2026-10-19: no error-bar key
        handles.append(StdDevKey())
        labels.append(STD_LABEL)
    finish_layout(fig, handles, labels, joined_axes=None if gap else list(axes))

    fig.savefig(os.path.join(HERE, name + '.png'), dpi=300)
    fig.savefig(os.path.join(HERE, name + '.pdf'), format='pdf', bbox_inches='tight')
    print('  [OK] %s.png / .pdf  %s' % (name, print_width_hint(fig)))
    plt.close(fig)

    # The numbers behind the bars, and the slots still waiting for data.
    for arm in ARMS:
        print('    %s' % arm['label'])
        for p, c in zip(pops, cells[arm['key']]):
            if c is None:
                print('      %-8s not measured yet (drawn empty)' % tick_label(p))
            else:
                print('      %-8s ' % tick_label(p) +
                      '  '.join('%7.2f -%4.2f/+%4.2f' % (m, e[0], e[1]) for m, e in c))   # Modified 2026-10-19: (down, up)


def render_protocol_breakdown(which, gap=True):
    """Figure 2: the median worker's Protocol CPU, stacked by phase (first phase at the bottom)."""
    rank = MEDIAN_RANK[which]
    pops = list(FIG2_POPULARITY)
    cells = {arm['key']: [protocol_breakdown(arm, p, rank) for p in pops] for arm in ARMS}
    if DROP_EMPTY_SLOTS:
        keep = [i for i in range(len(pops)) if any(cells[a['key']][i] is not None for a in ARMS)]
        pops = [pops[i] for i in keep]
        cells = {k: [v[i] for i in keep] for k, v in cells.items()}

    fig, axes = plt.subplots(len(ARMS), 1, figsize=(FIG2_WIDTH_IN, FIG_SIZE[1]), sharex=True)
    width = FIG2_BAR_WIDTH if FIG2_BAR_GAP else 1.0
    for ax, arm in zip(axes, ARMS):
        draw_stacked(ax, cells[arm['key']], PROTOCOL_PHASE_COLORS, width=width)
        style_axes(ax, len(pops), arm['label'], 'Protocol CPU (s)', gap,
                   stacked_top(cells[arm['key']]))
        if not FIG2_BAR_GAP:
            # Touching bars would otherwise run into the spines at both ends.
            ax.set_xlim(-0.5 - FIG2_BAR_EDGE_PAD, len(pops) - 0.5 + FIG2_BAR_EDGE_PAD)
    label_x_axes(axes, pops, gap)

    # One legend entry per phase slot, naming both protocols' phase: "HIST / OHIST", "ALLOC / OALLOC".
    handles = [mpatches.Patch(facecolor=c, edgecolor=BAR_EDGE_COLOR, linewidth=BAR_EDGE_WIDTH)
               for c in PROTOCOL_PHASE_COLORS]
    labels = [' / '.join(arm['protocol'][i] for arm in ARMS) for i in range(len(PROTOCOL_PHASE_COLORS))]
    if PLOT_DEVIATION and FIG2_LEGEND_SHOW_STD:
        handles.append(StdDevKey())
        labels.append(STD_LABEL)
    # No legend title: which worker the bars show goes into the caption.
    finish_layout(fig, handles, labels, joined_axes=None if gap else list(axes))

    name = 'Timing_ProtocolCPU_%sMedian' % which.capitalize()
    fig.savefig(os.path.join(HERE, name + '.png'), dpi=300)
    fig.savefig(os.path.join(HERE, name + '.pdf'), format='pdf', bbox_inches='tight')
    print('  [OK] %s.png / .pdf  %s' % (name, print_width_hint(fig)))
    plt.close(fig)

    for arm in ARMS:
        print('    %s' % arm['label'])
        for p, c in zip(pops, cells[arm['key']]):
            if c is None:
                print('      %-8s not measured yet (drawn empty)' % tick_label(p))
            else:
                parts = ' + '.join('%s %.2f' % (ph, v) for ph, v in zip(arm['protocol'], c[0]))
                print('      %-8s %s = %.2f -%.2f/+%.2f' % (tick_label(p), parts, c[1], c[2][0], c[2][1]))   # Modified 2026-10-19: (down, up)


def render_phase_median(which):
    """Figure 3: one panel per protocol phase - Weave's HIST and ALLOC on top, Rya's OHIST and
    OALLOC below, so each column holds the corresponding phase of the two protocols."""
    rank = MEDIAN_RANK[which]
    pops = list(FIG3_POPULARITY)
    panels = [(arm, ph) for arm in ARMS for ph in arm['protocol']]
    cells = {(a['key'], ph): [worker_rank(a, p, (ph,), rank) for p in pops] for a, ph in panels}
    if DROP_EMPTY_SLOTS:
        keep = [i for i in range(len(pops)) if any(v[i] is not None for v in cells.values())]
        pops = [pops[i] for i in keep]
        cells = {k: [v[i] for i in keep] for k, v in cells.items()}

    n_cols = max(len(a['protocol']) for a in ARMS)
    fig, axes = plt.subplots(len(ARMS), n_cols, figsize=FIG_SIZE, sharex=True, squeeze=False)
    for r, arm in enumerate(ARMS):
        for c, ph in enumerate(arm['protocol']):
            ax = axes[r][c]
            draw_grouped(ax, cells[(arm['key'], ph)], [PHASE_COLOR])
            style_axes(ax, len(pops), '%s %s' % (arm['short'], ph), 'CPU (s)' if c == 0 else '')
    for ax in axes[-1]:
        ax.set_xticks(np.arange(len(pops)))
        ax.set_xticklabels([tick_label(p) for p in pops], fontsize=FS_TICK)
        ax.set_xlabel(X_LABEL, fontsize=FS_LABEL)
    for row in axes[:-1]:
        for ax in row:
            ax.tick_params(labelbottom=False)

    handles = [mpatches.Patch(facecolor=PHASE_COLOR, edgecolor=BAR_EDGE_COLOR,
                              linewidth=BAR_EDGE_WIDTH)]
    labels = [median_label(which)]
    if PLOT_DEVIATION and LEGEND_SHOW_ERRBAR_KEY:   # Modified 2026-10-19: no error-bar key
        handles.append(StdDevKey())
        labels.append(STD_LABEL)
    finish_layout(fig, handles, labels)

    name = 'Timing_PhaseCPU_%sMedian' % which.capitalize()
    fig.savefig(os.path.join(HERE, name + '.png'), dpi=300)
    fig.savefig(os.path.join(HERE, name + '.pdf'), format='pdf', bbox_inches='tight')
    plt.close(fig)
    print('  [OK] %s.png / .pdf' % name)

    for arm, ph in panels:
        shown = ['%s %.2f-%.2f/+%.2f' % (tick_label(p), c[0][0], c[0][1][0], c[0][1][1])   # Modified 2026-10-19: (down, up)
                 for p, c in zip(pops, cells[(arm['key'], ph)]) if c is not None]
        print('    %-12s %s' % (arm['short'] + ' ' + ph, '  '.join(shown)))


def finish_combined(fig, groups, x_label, span_axes):
    """Legend lines along the bottom edge (all items in one line if it fits, else one line per
    group), one x-axis label centred under span_axes above them, and the panels fitted above that.
    groups: lists of (handle, label)."""
    h = fig.get_figheight()
    inv = fig.transFigure.inverted()
    fig.canvas.draw()
    renderer = fig.canvas.get_renderer()

    def make(items, y):
        return fig.legend([i[0] for i in items], [i[1] for i in items], loc='lower center',
                          bbox_to_anchor=(0.5, y), ncol=len(items), fontsize=FS_LEGEND, frameon=False,
                          handlelength=1.8, handleheight=1.2, columnspacing=1.0, handletextpad=0.5,
                          borderpad=0.15, borderaxespad=0.0, handler_map={StdDevKey: HandlerStdDev()})

    def fits(items):
        probe = make(items, 0.0)
        ok = probe.get_window_extent(renderer).width <= fig.bbox.width * 0.98
        probe.remove()
        return ok

    flat = [it for g in groups for it in g]
    # One line if possible, without the Std. Dev. key if that is what it takes; otherwise
    # one line per group.
    no_std = [it for it in flat if not isinstance(it[0], StdDevKey)]
    if fits(flat):
        lines = [flat]
    elif fits(no_std):
        lines = [no_std]
        print('  legend: the Std. Dev. key does not fit in one line and is left out')
    else:
        lines = list(groups)
    for line in lines:
        if not fits(line):
            print('  [!] a legend line is wider than the figure - widen the figure.')
    y = LEGEND_BOTTOM_IN / h
    for items in reversed(lines):
        leg = make(items, y)
        y = leg.get_window_extent(renderer).transformed(inv).y1 + 0.02 / h
    label = fig.text(0.5, y + LEGEND_GAP_IN / h, x_label, ha='center', va='bottom', fontsize=FS_LABEL)
    fig.canvas.draw()
    label_top = label.get_window_extent(renderer).transformed(inv).y1
    fig.tight_layout(rect=(0, label_top + 0.04 / h, 1, 1), pad=0.4, h_pad=1.2)
    fig.canvas.draw()
    x0 = min(ax.get_position().x0 for ax in span_axes)
    x1 = max(ax.get_position().x1 for ax in span_axes)
    label.set_x((x0 + x1) / 2.0)
    return (0, label_top + 0.04 / h, 1, 1)


def render_combined(which):
    """Timing_Combined: Figures 1 and 2 as the two columns of one figure (see COMBINED_FIG_SIZE)."""
    rank = MEDIAN_RANK[which]
    pops = list(FIG1_POPULARITY)
    reducer = {a['key']: [reducer_ranks(a, p) for p in pops] for a in ARMS}
    protocol = {a['key']: [protocol_breakdown(a, p, rank) for p in pops] for a in ARMS}

    ratios = COMBINED_WIDTH_RATIOS or combined_width_ratios(len(pops))
    fig, axes = plt.subplots(len(ARMS), 2, figsize=COMBINED_FIG_SIZE, sharex='col', squeeze=False,
                             gridspec_kw={'width_ratios': ratios})
    for r, arm in enumerate(ARMS):
        ax_a, ax_b = axes[r]
        draw_grouped(ax_a, reducer[arm['key']], RANK_COLORS)
        draw_stacked(ax_b, protocol[arm['key']], PROTOCOL_PHASE_COLORS, width=COMBINED_PROTOCOL_BAR_WIDTH)
        # The arm names label the rows, in bold on the left, as the worker counts do in the
        # end-to-end job figure; the column titles go on the top row only.
        show = COMBINED_SHOW_TITLES and r == 0
        style_axes(ax_a, len(pops), COMBINED_TITLES[0] if show else '',
                   r'$\mathbf{%s}$' % arm['short'] + '\n' + COMBINED_Y_LABEL)
        style_axes(ax_b, len(pops), COMBINED_TITLES[1] if show else '', '')
        if COMBINED_PROTOCOL_BAR_WIDTH >= 1.0:
            # Touching bars would otherwise run into the spines at both ends.
            ax_b.set_xlim(-0.5 - FIG2_BAR_EDGE_PAD, len(pops) - 0.5 + FIG2_BAR_EDGE_PAD)
        if COMBINED_SHARE_Y:
            top = max(ax_a.get_ylim()[1], ax_b.get_ylim()[1])
            ax_a.set_ylim(0, top)
            ax_b.set_ylim(0, top)
            ax_b.tick_params(axis='y', labelleft=False)
    for c in range(2):
        label_x_axes([axes[r][c] for r in range(len(ARMS))], pops,
                     uniform_label=COMBINED_UNIFORM_TICK)
        axes[-1][c].set_xlabel('')            # one label for both columns, set in finish_combined
    # (b) labels every slot, horizontally; see the angle check after the layout below.
    labels_b = [COMBINED_UNIFORM_TICK if p == UNIFORM else tick_label(p) for p in pops]
    for r in range(len(ARMS)):
        axes[r][1].set_xticklabels(labels_b, fontsize=FS_TICK)

    # The legend: the four worker ranks of (a), then the two phases of (b) and the error-bar key.
    def patch(col):
        return mpatches.Patch(facecolor=col, edgecolor=BAR_EDGE_COLOR, linewidth=BAR_EDGE_WIDTH)
    ranks = [(patch(c), l) for c, l in zip(RANK_COLORS, RANK_LABELS)]
    phases = [(patch(c), ' / '.join(arm['protocol'][i] for arm in ARMS))
              for i, c in enumerate(PROTOCOL_PHASE_COLORS)]
    if PLOT_DEVIATION and LEGEND_SHOW_ERRBAR_KEY:   # Modified 2026-10-19: no error-bar key
        phases.append((StdDevKey(), STD_LABEL))
    rect = finish_combined(fig, [ranks, phases], X_LABEL, list(axes[-1]))

    # Measured on the final layout: if two labels of (b) are closer than about 1 pt in print, both rows
    # of (b) are set at COMBINED_B_ROTATION degrees and the panels are fitted again.
    fig.canvas.draw()
    boxes = [t.get_window_extent() for t in axes[-1][1].get_xticklabels()]
    gap = 0.2 * FS_TICK * fig.dpi / 72.0
    if any(b1.x1 + gap > b2.x0 for b1, b2 in zip(boxes, boxes[1:])):
        for r in range(len(ARMS)):
            for t in axes[r][1].get_xticklabels():
                t.set_rotation(COMBINED_B_ROTATION)
                t.set_ha('right')
                t.set_rotation_mode('anchor')
        fig.tight_layout(rect=rect, pad=0.4, h_pad=1.2)

    name = 'Timing_Combined'
    fig.savefig(os.path.join(HERE, name + '.png'), dpi=300)
    fig.savefig(os.path.join(HERE, name + '.pdf'), format='pdf', bbox_inches='tight')
    print('  [OK] %s.png / .pdf  %s' % (name, print_width_hint(fig)))
    plt.close(fig)


if __name__ == '__main__':
    print('\nFigure 1: Reducer Job CPU per worker (sorted high -> low)')
    render('Timing_ReducerCPU_PerWorker', FIG1_POPULARITY, reducer_ranks,
           RANK_COLORS, RANK_LABELS, 'Reducer Job CPU (s)', gap=FIG1_PANEL_GAP)
    print('\nFigure 2: Protocol CPU by phase, %s median worker' % FIG_MEDIAN)
    render_protocol_breakdown(FIG_MEDIAN, gap=FIG2_PANEL_GAP)
    print('\nFigure 3: each protocol phase, %s median worker' % FIG_MEDIAN)
    render_phase_median(FIG_MEDIAN)
    print('\nCombined figure: (a) reducer job and (b) protocol, one column wide')
    render_combined(FIG_MEDIAN)
    print('\nDone.')
