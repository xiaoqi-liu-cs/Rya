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

# Set clean, standard fonts for academic papers
plt.rcParams.update({'font.size': 14})
plt.rcParams['pdf.fonttype'] = 42
plt.rcParams['ps.fonttype'] = 42

# ==============================================================================
# Global Configuration & Plotting Options
# ==============================================================================
PLOT_DEVIATION = True

# The GC band. Off by default: JVM_GC_TIME is the GC pause time INSIDE the tasks, and every phase
# timer spans the whole task closure, so those pauses are already inside the CPU / I/O bands. Drawn
# as its own band it is counted twice. With the band off, GC is not subtracted from the wall clock
# either, so every bar still ends at the measured end-to-end time. Set True to draw it again.
SHOW_GC = False

# Cross-node runs: 8, 16 and 32 Rya workers (1, 2 and 4 executors on each of 8 nodes).
global_x_nodes = [8, 16, 32]
global_x_indices = np.arange(len(global_x_nodes))

# The arms of one group share 0.85 of the 1.0 slot, which leaves a visible gap between groups.
# Five arms -> 0.17 each, four arms -> 0.2125 each.
GROUP_FILL = 0.85

bar_edge_color = '#333333'
bar_line_width = 0.8

# PageRank used to be drawn on a log axis with the total printed on every bar. It is now an ordinary
# linear bar chart like the other panels; flip these back to restore the old look.
PAGERANK_LOG_Y = False
ANNOTATE_TOTALS = False

# Error bars (the std over the measured repetitions), over a narrow white halo that keeps the part
# dipping into a bar readable on any band colour. The style sits between the two earlier ones:
# magenta #c2008b at 1.8 / cap 4.5 took the eye before the bars did, and muted #5e3c58 at 1.2 /
# cap 3.0 disappeared once the figure was scaled down to the column width.
ERR_COLOR = '#8b1a73'
ERR_LINEWIDTH = 1.5
ERR_CAPSIZE = 4.0
ERR_HALO_EXTRA = 2.2    # how much wider the white halo is than the coloured line
# The error-bar key sits in legend row 1, after the arms.
LEGEND_SHOW_STD = True
# ============== 👇👇👇 Modify START 👇👇👇 ==============
# Reason: error bars from the fastest to the slowest measured run (min-max), not +-np.std | Approved: 2026-10-19
# 'minmax': whiskers from the bar top (the Median run) down to the fastest and up to the slowest
# measured repetition; with 3 runs the bar top and the two ends are the three runs.
# 'std': the earlier +-np.std over the measured repetitions, centred on the bar top.
ERRBAR_MODE = 'minmax'
STD_LABEL = 'Min–Max' if ERRBAR_MODE == 'minmax' else 'Std. Dev.'
# ============== 👆👆👆  Modify END  👆👆👆 ==============

x_labels_map = {
    '': 'NoReducerJob',
    'histogram': 'HistCt',
    'globalsort': 'Sort',
    'median': 'Med',              # legacy spelling of perkeymedian, kept for old CSVs
    'globalmedian': 'Global Med',
    'perkeymedian': 'Per-key Med',
    'invertedindex': 'InvIdx',
    'pagerank': 'PageRank'
}

# ==============================================================================
# The stacked breakdown
#
# Each arm's CSV reports, for every phase, the time split into shuffle-in, CPU and build-out.
#   Protocol CPU                  the protocol: OHIST+OALLOC for Rya, HIST+ALLOC for Weave,
#                                 ColumnSort for Opaque, DISTRIB (encode + distribution
#                                 shuffle) for NativeSpark, whose CPU part is 0.
#   Protocol I/O                  EVERY shuffle-in and build-out: the protocol phases' AND the
#                                 reducer job's. They are the same kind of work - pulling records
#                                 out of a shuffle reader and materialising tuples for a writer -
#                                 and the split between them only reflects where each protocol
#                                 stops: Opaque's column sort drains the last arrival inside its
#                                 protocol, Rya / Weave / NativeSpark drain it in the reducer. Kept
#                                 apart, a shuffle-only run showed "Reducer Job I/O" for three arms
#                                 and none for Opaque.
#   Reducer Job CPU               the reducer-side job (Sort, Med, InvIdx, PageRank, ...).
#   GC Time                       JVM_GC_TIME summed over workers, shown per worker. Only when
#                                 SHOW_GC is True (see there).
#   Shuffle I/O                   SHUFFLE_READ_WAIT + SHUFFLE_WRITE_DISK, shown per worker.
#   Network Comm                  whatever of the end-to-end wall clock the phases do not explain.
# ==============================================================================
STACK = [
    ('PROTOCOL_CPU', 'Protocol CPU',              '#1f77b4'),
    ('PROTOCOL_IO',  'Protocol I/O',              '#aec7e8'),
    ('REDUCER_CPU',  'Reducer Job CPU',           '#ff7f0e'),
    ('GC',           'GC Time',      '#d62728'),
    ('SHUFFLE_IO',   'Shuffle I/O',  '#7f7f7f'),
    ('OTHER',        'Network Comm',              '#c7c7c7'),
]
#    ('GC',           'GC Time (Avg/Worker)',      '#d62728'),
#    ('SHUFFLE_IO',   'Shuffle I/O (Avg/Worker)',  '#7f7f7f'),

# The bands actually drawn (and listed in the legend).
ACTIVE_STACK = [s for s in STACK if SHOW_GC or s[0] != 'GC']


# ==============================================================================
# The five arms, in the order they are drawn: the two Opaque variants sit to the RIGHT of Rya.
# `proto_io` names the shuffle-in and build-out columns of that arm's protocol phases.
#
# NativeSpark now reports a DISTRIB phase: its fixed-length encode and its one distribution
# shuffle, charged the way the other arms charge theirs. Before that phase existed the encode
# had no column and fell into Network Comm.
#
# `unsupported` lists the reducer jobs an arm cannot run at all. Those cells are drawn as "N/A",
# which is different from a cell that is merely not measured yet (drawn empty).
#
# How an arm is told apart. The fill colour already says which PHASE a segment is, so the arm has
# to be carried by something else:
#   * every arm has its own texture (NativeSpark none, Weave //, Rya dots, Opaque xx / +);
#   * Rya is the ONLY bar with a heavy black frame around the whole stack, so it stands out before
#     the legend is read - and its legend entry carries the same frame and a bold name.
# ==============================================================================
PER_KEY_JOBS = {'median', 'perkeymedian', 'invertedindex'}

HIGHLIGHT_FRAME_COLOR = '#000000'
# One frame width per figure (points). Figure 2 packs twelve small panels, where the frame that
# suits Figure 1's few wide bars looks heavy. Each figure's legend swatch uses that figure's width.
HIGHLIGHT_FRAME_WIDTH_FIG1 = 2.2
HIGHLIGHT_FRAME_WIDTH_FIG2 = 1.4

ALL_ARMS = [
    dict(key='native',
         file='NativeSpark.csv',
         label='NativeSpark (Baseline)',
         hatch='',
         highlight=False,
         proto_io=['DISTRIB_IN(s)', 'DISTRIB_OUT(s)'],
         unsupported=set()),
    dict(key='weave',
         file='Weave.csv',
         label='Weave (Comm Oblivious)',
         hatch='//',
         highlight=False,
         proto_io=['HIST_IN(s)', 'HIST_OUT(s)', 'ALLOC_IN(s)', 'ALLOC_OUT(s)'],
         unsupported=set()),
    dict(key='rya',
         file='Rya.csv',
         label='Rya (Doubly Oblivious)',
         hatch='.',
         highlight=True,
         proto_io=['OHIST_IN(s)', 'OHIST_OUT(s)', 'OALLOC_IN(s)', 'OALLOC_OUT(s)'],
         unsupported=set()),
    # Opaque has no per-key non-associative reduce: its oblivious aggregation (Sec. 5.2.2) carries a
    # fixed-size partial aggregate across partitions, and column sort may split a key across them.
    dict(key='opaque_intra',
         file='Opaque-IntraSort.csv',
         label='Opaque-Quicksort (Requires OM)',
         hatch='xx',
         highlight=False,
         proto_io=['COLSORT_IN(s)', 'COLSORT_OUT(s)'],
         unsupported=PER_KEY_JOBS,
         omit_jobs={'pagerank'}),
    dict(key='opaque_osort',
         file='Opaque-OsortWhole.csv',
         label='Opaque (Doubly Oblivious)',
         hatch='+',     # '++' (double density) read as a solid mesh at column width
         highlight=False,
         proto_io=['COLSORT_IN(s)', 'COLSORT_OUT(s)'],
         unsupported=PER_KEY_JOBS,
         omit_jobs={'pagerank'}),
]

# The two figure variants: (arm keys, filename suffix). The unsuffixed files keep the name the
# earlier version of this script wrote, so anything already pointing at them still resolves.
VARIANTS = [
    (['native', 'weave', 'rya', 'opaque_intra', 'opaque_osort'], ''),
    (['native', 'weave', 'rya', 'opaque_osort'],                 '_OnlyOpaqueOSORT'),
]


# ==============================================================================
# STEP 1: Unified Data Loader
# ==============================================================================
def _num(row, key):
    """A column that an arm does not have, or leaves blank, contributes nothing."""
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


# ============== 👇👇👇 Modify START 👇👇👇 ==============
# Reason: run overrides from run_overrides.csv (warm-up <-> one measured run, baseline arms) | Approved: 2026-10-19
# run_overrides.csv lists, per (CSV, input, reducer job, workers), the measured repetition whose place
# the warm-up takes (and the rule that selected it). Applied in memory only: the warm-up row and that
# repetition swap their Repetition labels, and the cell's Median row is rebuilt as a copy of the measured
# run with the median TOTAL_TIME (as the runner picks it). The CSVs on disk are never changed. Set
# APPLY_RUN_OVERRIDES = False (or remove the file) to draw the runs as recorded.
APPLY_RUN_OVERRIDES = True
RUN_OVERRIDES_FILE = 'run_overrides.csv'


def apply_run_overrides(filename, rows):
    if not APPLY_RUN_OVERRIDES or not os.path.exists(RUN_OVERRIDES_FILE):
        return rows
    with open(RUN_OVERRIDES_FILE, 'r', encoding='utf-8-sig', newline='') as f:
        overrides = [o for o in csv.DictReader(f) if o['File'].strip() == filename]

    def cell_key(r):
        return ((r.get('InputFile') or '').strip(), (r.get('ReducerJob') or '').strip(),
                (r.get('NumWorkers') or '').strip())

    def rep_of(r):
        return (r.get('Repetition') or '').strip()

    for o in overrides:
        key = (o['InputFile'].strip(), o['ReducerJob'].strip(), o['NumWorkers'].strip())
        cell = [r for r in rows if cell_key(r) == key]
        warm = [r for r in cell if 'warmup' in rep_of(r).lower()]
        swap = [r for r in cell if rep_of(r) == o['SwapWithWarmup'].strip()]
        med = [r for r in cell if rep_of(r).lower() == 'median']
        if not (len(warm) == 1 and len(swap) == 1 and len(med) == 1):
            raise ValueError('%s: override %s does not match one warm-up, one run %s and one Median row'
                             % (filename, key, o['SwapWithWarmup']))
        old_median = _num(med[0], 'TOTAL_TIME(s)')
        warm[0]['Repetition'], swap[0]['Repetition'] = rep_of(swap[0]), rep_of(warm[0])
        measured = sorted((r for r in cell if rep_of(r).lower() not in ('median', 'average')
                           and 'warmup' not in rep_of(r).lower()), key=lambda r: _num(r, 'TOTAL_TIME(s)'))
        new_med = dict(measured[len(measured) // 2])
        new_med['Repetition'] = rep_of(med[0])
        rows[next(i for i, r in enumerate(rows) if r is med[0])] = new_med
        print("  [override] %s %s %s W=%s: run %s <-> warm-up; runs %s; median %.1f -> %.1f s"
              % (filename, key[0], key[1] or '(none)', key[2], o['SwapWithWarmup'].strip(),
                 ', '.join('%.1f' % _num(r, 'TOTAL_TIME(s)') for r in measured), old_median,
                 _num(new_med, 'TOTAL_TIME(s)')))
    return rows
# ============== 👆👆👆  Modify END  👆👆👆 ==============


def load_data(filename, proto_io_cols):
    """The five CSVs are written on different machines and do not agree on line endings: Rya and
    Weave use bare CR, NativeSpark CRLF, the two Opaque files LF. csv.reader only splits on LF, so
    a CR-only file would arrive as one single row. Normalise first, then parse."""
    data = {}
    if not os.path.exists(filename):
        print("  [!] %s not found - that arm will be drawn empty." % filename)
        return data

    with open(filename, 'r', encoding='utf-8-sig', newline='') as f:
        text = f.read()
    text = text.replace('\r\n', '\n').replace('\r', '\n')

    unaccounted = set()
# ============== 👇👇👇 Modify START 👇👇👇 ==============
# Reason: run overrides from run_overrides.csv (warm-up <-> one measured run, baseline arms) | Approved: 2026-10-19
    for row in apply_run_overrides(filename, list(csv.DictReader(io.StringIO(text)))):
# ============== 👆👆👆  Modify END  👆👆👆 ==============
        inp = (row.get('InputFile') or '').strip()
        rjob = (row.get('ReducerJob') or '').strip()
        rep = (row.get('Repetition') or '').strip()

        try:
            nodes = int(row['NumWorkers'])
        except (KeyError, TypeError, ValueError):
            continue

        slot = data.setdefault(inp, {}).setdefault(rjob, {}).setdefault(
            nodes, {'raw_totals': [], 'median': None})

        tot_time = _num(row, 'TOTAL_TIME(s)')
        rep_l = rep.lower()

        # The first repetition is a declared warm-up, so it is not part of the spread either.
        if rep_l != 'median' and rep_l != 'average':
            if 'warmup' not in rep_l:
                slot['raw_totals'].append(tot_time)
            continue

        if rep_l == 'median':
            # Guard against the schema drifting again: every shuffle-in / build-out column must land
            # in either Protocol I/O or Reducer Job I/O, or it would silently become Network Comm.
            for c in row:
                if c and re.match(r'^\w+_(IN|OUT)\(s\)$', c) and not c.startswith('REDUCER_') \
                        and c not in proto_io_cols:
                    unaccounted.add(c)

            p_cpu = _num(row, 'PROTOCOL_CPU(s)')
            p_io = sum(_num(row, c) for c in proto_io_cols)
            r_cpu = _num(row, 'REDUCER_CPU(s)')
            r_io = _num(row, 'REDUCER_IN(s)') + _num(row, 'REDUCER_OUT(s)')

            gc = _num(row, 'JVM_GC_TIME(s)') / nodes
            shuf = (_num(row, 'SHUFFLE_READ_WAIT(s)') + _num(row, 'SHUFFLE_WRITE_DISK(s)')) / nodes
            # GC leaves the wall clock only when it is drawn as its own band (see SHOW_GC).
            oth = max(0.0, tot_time - p_cpu - p_io - r_cpu - r_io - shuf - (gc if SHOW_GC else 0.0))

            slot['median'] = {
                'PROTOCOL_CPU': p_cpu,
                # the protocol's shuffle-in / build-out plus the reducer's (see STACK)
                'PROTOCOL_IO': p_io + r_io,
                'REDUCER_CPU': r_cpu,
                'GC': gc,
                'SHUFFLE_IO': shuf,
                'OTHER': oth,
                'TOTAL_TIME': tot_time,
            }

    if unaccounted:
        print("  [!] %s has I/O columns no band accounts for: %s - add them to proto_io."
              % (filename, ', '.join(sorted(unaccounted))))
    return data


print("Loading the five arms ...")
for arm in ALL_ARMS:
    arm['data'] = load_data(arm['file'], arm['proto_io'])
    n_pts = sum(len(w) for f in arm['data'].values() for w in f.values())
    print("  %-46s %4d (file, job, worker) points" % (arm['file'], n_pts))

ARM_BY_KEY = {a['key']: a for a in ALL_ARMS}

# Cells that are supported but not measured yet are drawn empty; list them so a half-finished run
# is visible on the console and not mistaken for a zero.
_pending = []

# A cell is (median, raw_totals, status) with status in {'ok', 'na', 'pending', 'omit'}.
# 'omit': the arm is not evaluated on this job (Opaque on Histogram and PageRank); nothing is drawn.
def get_metrics(arm, inp, rjob, nodes):
    if rjob in arm.get('omit_jobs', set()):
        return None, [], 'omit'
    if rjob in arm['unsupported']:
        return None, [], 'na'
    try:
        slot = arm['data'][inp][rjob][nodes]
    except KeyError:
        slot = None
    if not slot or slot['median'] is None:
        _pending.append((arm['key'], inp, rjob or '(shuffle-only)', nodes))
        return None, [], 'pending'
    return slot['median'], slot['raw_totals'], 'ok'


# ==============================================================================
# "N/A" cells: an arm that cannot run the job at all (Opaque on the per-key jobs)
#
# The old marker, a small grey rotated "N/A" on the x axis, disappeared between the bars once the
# figure was scaled to the column width. It is now an empty placeholder in the arm's own slot: white
# fill (which also hides the grid), a dashed dark outline and the arm's texture in light grey, so it
# still reads as that arm, with a bold black "N/A" inside. The placeholder is sized in AXES units: it
# has no value and must not look like one, and it keeps the same printed size in every panel
# whatever that panel's y range. NA_STYLE = 'text' draws the label alone, larger and darker than
# before.
# ==============================================================================
NA_STYLE = 'placeholder'
NA_BOX_HEIGHT = 1.0          # placeholder height, as a fraction of the panel height
NA_EDGE_COLOR = '#333333'     # the dashed outline
NA_EDGE_WIDTH = 1.6           # points; the solid bar edges are 0.8
NA_EDGE_DASH = (0, (3.0, 1.8))
NA_HATCH_COLOR = '#b0b0b0'    # the arm's texture, light enough to stay behind the label
NA_TEXT_COLOR = '#000000'


def draw_na_marker(ax, x, width, arm, n_arms):
    """Mark `arm` as unable to run this job, at bar position x (data units) of bar width `width`."""
    trans = ax.get_xaxis_transform()     # x in data units, y in axes units
    # The rotated label is about one font size wide; with five arms the bars are narrower, so the
    # label is set smaller there to stay inside its own slot.
    fs = FS_NA if n_arms <= 4 else FS_NA_NARROW
    if NA_STYLE == 'placeholder':
        # Texture first, without an outline, then the dashed outline on top. Two patches, so the
        # texture can be lighter than the outline whatever the matplotlib version. The outline is
        # also above the label's white window (zorder 5 > 4): with five arms that window is as wide
        # as the slot and would otherwise cut the outline.
        ax.add_patch(mpatches.Rectangle((x - width / 2.0, 0.0), width, NA_BOX_HEIGHT, transform=trans,
                                        facecolor='white', edgecolor=NA_HATCH_COLOR, linewidth=0.0,
                                        hatch=arm['hatch'], zorder=2))
        ax.add_patch(mpatches.Rectangle((x - width / 2.0, 0.0), width, NA_BOX_HEIGHT, transform=trans,
                                        fill=False, edgecolor=NA_EDGE_COLOR, linewidth=NA_EDGE_WIDTH,
                                        linestyle=NA_EDGE_DASH, zorder=5))
        # A white window behind the letters, so the texture never runs through them.
        y, va = NA_BOX_HEIGHT / 2.0, 'center'
        bbox = dict(boxstyle='square,pad=0.1', facecolor='white', edgecolor='none')
    else:
        y, va, bbox = 0.015, 'bottom', None
    ax.text(x, y, 'N/A', transform=trans, rotation=90, ha='center', va=va,
            fontsize=fs, fontweight='bold', color=NA_TEXT_COLOR, bbox=bbox, zorder=4)


# ==============================================================================
# STEP 2: One rendering routine for both figures
#
# `cells[g][a]` is the (median, raw_totals, status) triple of arm a in group g, so Figure 1
# (groups = worker counts) and Figure 2 (groups = reducer jobs) share exactly the same drawing code.
# ==============================================================================
# Space between the outer bars and the panel edge in a single-group panel with fewer arms
# (data units; the original single-group panel left 0.175).
PR_PAD = 0.12


def single_panel_xhalf(n_drawn, n_slots, fill=GROUP_FILL):
    """Half x-range of a single-group panel drawing n_drawn bars of width fill / n_slots."""
    return n_drawn * fill / n_slots / 2.0 + PR_PAD


def draw_bars(ax, arms, cells, tick_labels, title_str, y_label, frame_width,
              log_scale=False, annotate_totals=False, bar_slots=None, single_xhalf=None,
              group_fill=GROUP_FILL):
    n_groups = len(cells)
    x_indices = np.arange(n_groups)
    # Bar width from the figure's arm count (bar_slots), so a panel with fewer arms keeps the width.
    bar_width = group_fill / (bar_slots or len(arms))
    has_positive_values = False
    # Per-group positions: the arms whose cell is 'omit' leave that group, and the remaining bars
    # are centred in it. An omitted cell keeps the group centre as a position for its zero-height
    # bar, which lies on the x axis and is not visible.
    pos = np.zeros((n_groups, len(arms)))
    for g in range(n_groups):
        present = [a for a in range(len(arms)) if cells[g][a][2] != 'omit']
        c = (len(present) - 1) / 2.0
        for a in range(len(arms)):
            pos[g, a] = g + (present.index(a) - c) * bar_width if a in present else g

    for a_idx, arm in enumerate(arms):
        xs = pos[:, a_idx]

        seg = {k: [] for k, _, _ in ACTIVE_STACK}
        totals, errs = [], []
        for g in range(n_groups):
            med, raw, status = cells[g][a_idx]
            if med:
                for k, _, _ in ACTIVE_STACK:
                    seg[k].append(med[k])
                totals.append(med['TOTAL_TIME'])
                # ============== 👇👇👇 Modify START 👇👇👇 ==============
                # Reason: error bars from the fastest to the slowest measured run (min-max), not +-np.std | Approved: 2026-10-19
                if ERRBAR_MODE == 'minmax':
                    errs.append((min(raw), max(raw)) if len(raw) > 1 else None)   # (fastest, slowest)
                else:
                    errs.append(np.std(raw) if len(raw) > 1 else 0.0)
                # ============== 👆👆👆  Modify END  👆👆👆 ==============
                if med['TOTAL_TIME'] > 0:
                    has_positive_values = True
            else:
                for k, _, _ in ACTIVE_STACK:
                    seg[k].append(0.0)
                totals.append(0.0)
                # ============== 👇👇👇 Modify START 👇👇👇 ==============
                # Reason: error bars from the fastest to the slowest measured run (min-max), not +-np.std | Approved: 2026-10-19
                errs.append(None if ERRBAR_MODE == 'minmax' else 0.0)
                # ============== 👆👆👆  Modify END  👆👆👆 ==============
                if status == 'na':
                    # x in data coordinates, y in axes coordinates: the marker sits on the axis at
                    # the bar's position whatever the y range of the panel turns out to be.
                    draw_na_marker(ax, xs[g], bar_width, arm, len(arms))

        bottom = np.zeros(n_groups)
        for k, _, colour in ACTIVE_STACK:
            vals = np.array(seg[k], dtype=float)
            ax.bar(xs, vals, bar_width, bottom=bottom, color=colour,
                   edgecolor=bar_edge_color, linewidth=bar_line_width,
                   hatch=arm['hatch'], zorder=2)
            bottom += vals
            if (vals > 0).any():
                BANDS_DRAWN.add(k)          # the legend lists the drawn bands only

        # Rya: one heavy frame around the WHOLE stack, drawn over the segment edges, so the bar reads
        # as a single outlined block that no baseline has.
        # Only where the bar exists: a zero-height frame still draws its heavy bottom edge as a dash
        # on the x axis, in cells that are pending or N/A.
        if arm['highlight']:
            has_bar = bottom > 0
            if has_bar.any():
                ax.bar(xs[has_bar], bottom[has_bar], bar_width, bottom=0.0, fill=False,
                       edgecolor=HIGHLIGHT_FRAME_COLOR, linewidth=frame_width, zorder=3)

        # Error bars only where there is a measured spread: a cell with no data (pending / N/A) or a
        # single repetition would otherwise leave a stray cap lying on the x axis.
        if PLOT_DEVIATION:
            # ============== 👇👇👇 Modify START 👇👇👇 ==============
            # Reason: error bars from the fastest to the slowest measured run (min-max), not +-np.std | Approved: 2026-10-19
            if ERRBAR_MODE == 'minmax':
                m = [g for g in range(n_groups)
                     if bottom[g] > 0 and errs[g] is not None and errs[g][1] > errs[g][0]]
            else:
                m = [g for g in range(n_groups) if bottom[g] > 0 and errs[g] > 0]
            if m:
                ex = xs[m]
                ey = bottom[m]
                if ERRBAR_MODE == 'minmax':
                    # asymmetric: from the bar top down to the fastest run, up to the slowest run
                    mm = np.array([errs[g] for g in m])
                    ee = np.clip(np.vstack([ey - mm[:, 0], mm[:, 1] - ey]), 0.0, None)
                else:
                    ee = np.array(errs)[m]
            # ============== 👆👆👆  Modify END  👆👆👆 ==============
                ax.errorbar(ex, ey, yerr=ee, fmt='none', ecolor='white',
                            elinewidth=ERR_LINEWIDTH + ERR_HALO_EXTRA,
                            capsize=ERR_CAPSIZE + 0.6, capthick=ERR_LINEWIDTH + ERR_HALO_EXTRA,
                            zorder=4)
                ax.errorbar(ex, ey, yerr=ee, fmt='none', ecolor=ERR_COLOR,
                            elinewidth=ERR_LINEWIDTH, capsize=ERR_CAPSIZE,
                            capthick=ERR_LINEWIDTH, zorder=5)

        # The measured end-to-end time, printed on the bar itself.
        if annotate_totals:
            for g in range(n_groups):
                if totals[g] <= 0:
                    continue
                txt = ('%.0f' % totals[g]) if totals[g] >= 100 else ('%.1f' % totals[g])
                y = totals[g] * 1.08 if log_scale else totals[g] + max(totals) * 0.02
                ax.text(xs[g], y, txt, ha='center', va='bottom',
                        fontsize=9, rotation=90, color='#222222')

    if title_str:
        ax.set_title(title_str, fontsize=FS_TITLE, pad=10)

    ax.set_xticks(x_indices)
    ax.set_xticklabels(tick_labels, fontsize=FS_TICK)
    ax.tick_params(axis='y', labelsize=FS_TICK)

    if n_groups == 1:
        # A single-group panel with fewer arms is drawn over a tighter x range (see PR_PAD).
        xh = single_xhalf or 0.6
        ax.set_xlim(-xh, xh)
    else:
        ax.set_xlim(-0.5, n_groups - 0.5)

    if log_scale and has_positive_values:
        ax.set_yscale('log')
        if y_label:
            ax.set_ylabel(y_label + '\n(Log)', fontsize=FS_LABEL)
        # room for the rotated value labels above the tallest bar
        ax.set_ylim(top=ax.get_ylim()[1] * 4.0)
    else:
        if y_label:
            ax.set_ylabel(y_label, fontsize=FS_LABEL)
        if annotate_totals:
            ax.set_ylim(top=ax.get_ylim()[1] * 1.25)

    ax.grid(True, which='both', axis='y', linestyle='--', alpha=0.5)
    for spine in ax.spines.values():
        spine.set_linewidth(SPINE_WIDTH)
        spine.set_edgecolor('#222222')


def draw_single_job_subplot(ax, arms, inp, rjob, title_str='', y_label=''):
    """Figure 1: one dataset, one reducer job, the worker count on the x axis."""
    cells = []
    for n in global_x_nodes:
        cells.append([get_metrics(arm, inp, rjob, n) for arm in arms])
    draw_bars(ax, arms, cells,
              [str(n) for n in global_x_nodes],
              title_str, y_label, HIGHLIGHT_FRAME_WIDTH_FIG1,
              log_scale=(PAGERANK_LOG_Y and rjob == 'pagerank'),
              annotate_totals=(ANNOTATE_TOTALS and rjob == 'pagerank'))
    ax.set_xlabel('# Workers', fontsize=FS_LABEL)


def draw_panel_by_worker(ax, arms, filename, jobs_list, panel_title, target_worker, y_label,
                         group_fill=GROUP_FILL):
    """Figure 2: one dataset at one worker count, the reducer jobs on the x axis."""
    # Arms not evaluated on any job of this panel (Opaque on PageRank) are left out of the panel.
    n_slots = len(arms)
    arms = [a for a in arms if not set(jobs_list) <= a.get('omit_jobs', set())]
    xhalf = single_panel_xhalf(len(arms), n_slots, group_fill) if len(arms) < n_slots else None
    cells = []
    for job in jobs_list:
        cells.append([get_metrics(arm, filename, job, target_worker) for arm in arms])
    draw_bars(ax, arms, cells,
              [FIG2_TICK_LABELS[j] for j in jobs_list],
              panel_title, y_label, HIGHLIGHT_FRAME_WIDTH_FIG2,
              log_scale=(PAGERANK_LOG_Y and 'pagerank' in jobs_list),
              annotate_totals=(ANNOTATE_TOTALS and 'pagerank' in jobs_list),
              bar_slots=n_slots, single_xhalf=xhalf, group_fill=group_fill)


# ==============================================================================
# STEP 3: The global legend - the arms of this variant, the error-bar key, the stack components
# ==============================================================================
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


def attach_global_legend(fig, arms, y_offset=0.02, simplified=False, fontsize=13,
                         frame_width=HIGHLIGHT_FRAME_WIDTH_FIG1):
    """Row 1: the arms, then the error-bar key. Row 2: the breakdown bands.

    matplotlib fills a multi-column legend COLUMN by column, so to get whole rows the handles are
    laid out as a grid, padded with invisible blanks, and passed in column-major order."""
    legend_bg = '#e6e6e6'

    comps = [mpatches.Patch(facecolor=c, edgecolor=bar_edge_color,
                            linewidth=bar_line_width, label=lbl)
             for _, lbl, c in ACTIVE_STACK]
    # Each arm's legend swatch looks exactly like its bars: its texture, and for Rya the heavy frame.
    arm_patches = []
    for a in arms:
        arm_patches.append(mpatches.Patch(
            facecolor=legend_bg, hatch=a['hatch'], label=a['label'],
            edgecolor=HIGHLIGHT_FRAME_COLOR if a['highlight'] else bar_edge_color,
            linewidth=frame_width if a['highlight'] else bar_line_width))

    if simplified:
        keep = {'Protocol CPU', 'Reducer Job CPU', 'Network Comm'}
        comps = [p for p in comps if p.get_label() in keep]
        short = {'NativeSpark (Baseline)': 'NativeSpark',
                 'Weave (Comm Oblivious)': 'Weave',
                 'Rya (Doubly Oblivious)': 'Rya',
                 'Opaque-Quicksort (Requires OM)': 'Opaque-Quicksort',
                 'Opaque (Doubly Oblivious)': 'Opaque'}
        for p in arm_patches:
            p.set_label(short.get(p.get_label(), p.get_label()))

    # Row 1: the arms and the error-bar key. Row 2: every band. Without the GC band that is 6 + 5
    # with five arms and 5 + 5 with four.
    row1 = list(arm_patches)
    if PLOT_DEVIATION and LEGEND_SHOW_STD:
        row1.append(StdDevKey())
    rows = [row1, comps]

    ncol = max(len(r) for r in rows)

    def blank():
        return mpatches.Patch(facecolor='none', edgecolor='none', label='')

    grid = [r + [blank() for _ in range(ncol - len(r))] for r in rows]
    handles = [grid[r][c] for c in range(ncol) for r in range(len(grid))]   # column-major
    labels = [h.get_label() for h in handles]

    leg = fig.legend(handles, labels, loc='lower center', bbox_to_anchor=(0.5, y_offset),
                     ncol=ncol, fontsize=fontsize, frameon=False,
                     handlelength=2.2, handleheight=1.3, columnspacing=1.2, handletextpad=0.6,
                     handler_map={StdDevKey: HandlerStdDev()})
    # The highlighted arm's name in bold, so the legend points at it as loudly as the bars do.
    highlighted = {a['label'] for a in arms if a['highlight']} | {'Rya'}
    for t in leg.get_texts():
        if t.get_text() in highlighted:
            t.set_fontweight('bold')
    return leg


def legend_fits(fig, leg):
    """(fits, legend width in inches, figure width in inches), measured after layout."""
    fig.canvas.draw()
    w_leg = leg.get_window_extent().width / fig.dpi
    w_fig = fig.get_figwidth()
    return w_leg <= w_fig, w_leg, w_fig


# Target Specific Real Input Files
file_enron = "Enron_Exploded_Rya_Input_2^27.csv"
file_yellow = "yellow_tripdata_20152026_Rya_Input_2^27.csv"
file_pokec = "pokec-relations_Rya_Input.csv"

title_enron_base = 'Enron Email'
title_yellow_base = 'NY Taxi - 1.5 year'
title_pokec_base = 'Pokec'

# Each dataset shows its own four reducer jobs. Enron has the GLOBAL median and NY Taxi the PER-KEY
# median; both have the inverted index, which Opaque cannot run (drawn as N/A).
jobs_enron = ['histogram', 'globalsort', 'globalmedian', 'invertedindex']
jobs_yellow = ['histogram', 'globalsort', 'perkeymedian', 'invertedindex']
pagerank_job = ['pagerank']


# ==============================================================================
# One size for every figure
#
# Both figures are drawn at the SAME width, so when the paper scales each to the text width every
# font comes out at the same physical size. (Equal point sizes alone are not enough: Figure 1 used
# to be 15 in wide and Figure 2 19 in, so at the same printed width Figure 1's text was 1.27x
# larger.) Figure 1 keeps the aspect ratio it had at 15 x 5.8.
# ==============================================================================
FIG_WIDTH = 19.0
FIG1_SIZE = (FIG_WIDTH, FIG_WIDTH * 5.8 / 15.0)
FIG2_SIZE = (FIG_WIDTH, 13.5)

# ==============================================================================
# Text sizes: the micro-benchmark sizes, at the micro-benchmark print scale
#
# OHIST / OALLOC (Microbenchmark_*/paper_plot_*.py) use 14 pt ticks and 15 pt labels and legends on
# an 8 x 6.5 in canvas, which the paper prints at 0.244 of its PDF width. A figure that fills
# \columnwidth (3.33 in) prints at that same ratio when it is 13.7 in wide (3.33 / 0.244); the
# end-to-end trend (E2E_MapReduce_Shuffle_Trend) is drawn at exactly that width.
#
# These two figures stay 19 in wide, so the hatches, the Rya frame and the error bars tuned at that
# width keep their look. Every text size, and the axes furniture the micro-benchmarks share (spines,
# grid, tick marks), is scaled by 19 / 13.7 instead, so in print it is exactly as large as there.
# ==============================================================================
COLUMN_FIG_WIDTH_IN = 13.7
TEXT_SCALE = FIG_WIDTH / COLUMN_FIG_WIDTH_IN

FS_TICK = 14 * TEXT_SCALE           # tick labels (micro-benchmarks: 14)
FS_LABEL = 15 * TEXT_SCALE          # axis labels (micro-benchmarks: 15)
FS_TITLE = 16 * TEXT_SCALE          # panel titles (the trend figure: 16)
FS_LEGEND_MAX = 15 * TEXT_SCALE     # legends (micro-benchmarks: 15); capped by what fits in two rows
FS_NA = 11 * TEXT_SCALE             # the rotated "N/A" in cells an arm cannot run (was 11: too faint)
FS_NA_NARROW = 11 * TEXT_SCALE      # the same with five arms, whose bars are narrower
SPINE_WIDTH = 1.2 * TEXT_SCALE      # micro-benchmarks: 1.2

# Print-size text, shared by every paper figure. Both figures print PRINTED_WIDTH_IN wide
# (\columnwidth, measured in the PDF), so s pt on this canvas prints at s / PT pt; the sizes below are
# PRINTED points, the same as in the micro-benchmark, trend and timing figures. Spines, grid and tick
# marks keep the TEXT_SCALE sizes above.
PRINTED_WIDTH_IN = 3.34
PT = FIG_WIDTH / PRINTED_WIDTH_IN   # canvas points per printed point
FS_TICK = 5.0 * PT
FS_LABEL = 5.5 * PT
FS_TITLE = 5.5 * PT
FS_LEGEND = 5.0 * PT                # fixed; the legend wraps if it does not fit
FS_NA = 3.6 * PT                    # the rotated "N/A" must stay inside one bar slot
FS_NA_NARROW = 3.2 * PT
XTICK_GAP_IN = 0.06                 # between the lowest tick labels and the legend
# Legend names: True the short names (NativeSpark, Weave, Rya, Opaque), False the full names
# ('Rya (Doubly Oblivious)', ...). The captions say which system is communication / doubly oblivious.
LEGEND_SHORT_NAMES = True
# ============== 👇👇👇 Modify START 👇👇👇 ==============
# Reason: the baselines' reference numbers in the paper (Weave [56], OPAQUE [71]) in the legend | Approved: 2026-10-24
# Update the numbers if the paper's bibliography is renumbered.
# OPAQUE [69] -> [70] (paper version 26 adds a reference before it) | Approved: 2026-10-27
# OPAQUE [70] -> [71] (paper version 46 adds Apache Spark [69] before it) | Approved: 2026-10-31
# NativeSpark -> native Spark (the name in the paper's text) | Approved: 2026-10-31
LEGEND_SHORT = {'NativeSpark (Baseline)': 'native Spark',
                'Weave (Comm Oblivious)': 'Weave [56]',
                'Rya (Doubly Oblivious)': 'Rya',
                'Opaque-Quicksort (Requires OM)': 'Opaque-Quicksort [71]',
                'Opaque (Doubly Oblivious)': 'Opaque [71]'}
# ============== 👆👆👆  Modify END  👆👆👆 ==============
LEGEND_KW = dict(frameon=False, handlelength=1.8, handleheight=1.2, columnspacing=1.0,
                 handletextpad=0.5, borderpad=0.15, borderaxespad=0.0)
LEGEND_LINE_GAP_IN = 0.02           # between two legend lines (the fallback layout)
# The legend: row 1 the arms (and the Std. Dev. key), row 2 the bands this figure draws, in aligned
# columns. The Std. Dev. key is left out when the grid with it is wider than the figure.
# False: centred lines.
LEGEND_GRID = True
# The band keys draw_bars has drawn with a nonzero height in the current figure (Figure 1 runs no
# reducer job, so its legend has no Reducer Job CPU entry). Reset by each render function.
BANDS_DRAWN = set()

# Figure 1: Enron and NY Taxi share one y range (their maxima are about 460 and 500 s), so the NY Taxi
# panel needs no tick labels and the two panels sit FIG1_WSPACE apart. False: two y axes.
FIG1_SHARE_Y = True
FIG1_WSPACE = 0.04
FIG1_Y_LABEL = 'Time (s)'
FIG1_SIZE = (FIG_WIDTH, 7.6)

# Figure 2: Enron and NY Taxi share the y axis of their row (their ranges are equal), so only a thin
# gap separates them. The gaps are spacer columns, in the units of width_ratios (each dataset is 4).
# With FIG2_PAGERANK_AS_TABLE the PageRank column is left out (its numbers are in a table, see
# paper_table_PageRank.py); FIG2_GAP_PAGERANK is the gap before it otherwise.
FIG2_PAGERANK_AS_TABLE = False
# The share of a group's slot its bars fill in Figure 2 (Figure 1 keeps GROUP_FILL, 0.85). The panel
# width is fixed by the column, so a smaller fill gives narrower bars AND larger gaps between the groups;
# 0.86 leaves a gap of 0.14 slot between the groups.
FIG2_GROUP_FILL = 0.86
FIG2_GAP_SHARED = 0.08
FIG2_GAP_PAGERANK = 0.2
# The PageRank panel has its own y range; its tick labels sit on its right side, so the gap before it
# (FIG2_GAP_PAGERANK) can be narrow. False: on the left, which needs FIG2_GAP_PAGERANK = 0.75.
FIG2_PR_YAXIS_RIGHT = True
FIG2_HSPACE = 0.25                  # between the rows
# Job labels in one line: G-Med = global median, PK-Med = per-key median (say so in the caption).
FIG2_TICK_LABELS = dict(x_labels_map, globalmedian='G-Med', perkeymedian='PK-Med', pagerank='PR')
# The row labels ('# Worker=8' over 'Time (s)') are set smaller than the other axis labels, so that the
# longest one fits the height of its row.
FIG2_ROW_LABEL_FS = 5.0 * PT
FIG2_SIZE = (FIG_WIDTH, 13.0)

plt.rcParams.update({
    'font.size': FS_TICK,
    'grid.linewidth': 0.8 * TEXT_SCALE,
    'xtick.major.size': 3.5 * TEXT_SCALE, 'xtick.major.width': 0.8 * TEXT_SCALE,
    'ytick.major.size': 3.5 * TEXT_SCALE, 'ytick.major.width': 0.8 * TEXT_SCALE,
})

# Margins in INCHES, turned into fractions per figure, so the same space is left above the titles
# and below the tick labels in both figures whatever their heights.
TOP_ROOM_IN = 0.50        # above the panel titles
XTICK_ROOM_IN = 0.50      # between the tick labels and the legend
LEGEND_BOTTOM_IN = 0.08   # legend distance from the bottom edge


def choose_legend_font(arm_keys):
    """The largest font at which THIS variant's legend fits FIG_WIDTH. Figure 1 and Figure 2 of a
    variant share it, so within a variant the legends match; the 4-arm variant, whose legend is
    shorter, gets a larger font than the 5-arm one."""
    arms_ = [ARM_BY_KEY[k] for k in arm_keys]
    for fs in range(int(FS_LEGEND_MAX), 9, -1):
        fig = plt.figure(figsize=(FIG_WIDTH, 2.0))
        leg = attach_global_legend(fig, arms_, y_offset=0.0, fontsize=fs)
        fits, w_leg, w_fig = legend_fits(fig, leg)
        plt.close(fig)
        if fits:
            print("  legend font: %d pt  (%.1f of %.1f in)" % (fs, w_leg, w_fig))
            return fs
    print("  [!] even a 10 pt legend overflows %.1f in" % FIG_WIDTH)
    return 10


def legend_items(arms, frame_width):
    """[(handle, label)] of the arms + error-bar key, and of the bands, as two groups."""
    legend_bg = '#e6e6e6'
    arm_items = []
    for a in arms:
        name = LEGEND_SHORT.get(a['label'], a['label']) if LEGEND_SHORT_NAMES else a['label']
        arm_items.append((mpatches.Patch(
            facecolor=legend_bg, hatch=a['hatch'], label=name,
            edgecolor=HIGHLIGHT_FRAME_COLOR if a['highlight'] else bar_edge_color,
            linewidth=frame_width if a['highlight'] else bar_line_width), name))
    if PLOT_DEVIATION and LEGEND_SHOW_STD:
        arm_items.append((StdDevKey(), STD_LABEL))
    band_items = [(mpatches.Patch(facecolor=c, edgecolor=bar_edge_color, linewidth=bar_line_width,
                                  label=lbl), lbl) for _, lbl, c in ACTIVE_STACK]
    return [arm_items, band_items]


def _legend_line(fig, items, fontsize, y):
    leg = fig.legend([h for h, _ in items], [l for _, l in items], loc='lower center',
                     bbox_to_anchor=(0.5, y), ncol=len(items), fontsize=fontsize,
                     handler_map={StdDevKey: HandlerStdDev()}, **LEGEND_KW)
    highlighted = {a['label'] for a in ALL_ARMS if a['highlight']} | {'Rya'}
    for t in leg.get_texts():
        if t.get_text() in highlighted:
            t.set_fontweight('bold')
    return leg


def attach_legend_lines(fig, arms, y_offset, fontsize, frame_width):
    """Each group is split greedily into lines no wider than the figure; the lines are stacked
    bottom-up from y_offset (figure fraction). Returns the legends, top line first."""
    inv = fig.transFigure.inverted()
    renderer = fig.canvas.get_renderer()
    max_w = fig.bbox.width * 0.98

    def fits(items):
        probe = _legend_line(fig, items, fontsize, 0.0)
        ok = probe.get_window_extent(renderer).width <= max_w
        probe.remove()
        return ok

    lines = []
    for group in legend_items(arms, frame_width):
        # The fewest lines that fit, then the group split evenly over them (5 bands -> 3 + 2,
        # not 4 + 1); greedy lines are kept if an even split does not fit.
        greedy, cur = [], []
        for it in group:
            if cur and not fits(cur + [it]):
                greedy.append(cur)
                cur = [it]
            else:
                cur = cur + [it]
        greedy.append(cur)
        per = -(-len(group) // len(greedy))
        even = [group[i:i + per] for i in range(0, len(group), per)]
        lines += even if len(even) == len(greedy) and all(fits(l) for l in even) else greedy
    legs, y = [], y_offset
    for items in reversed(lines):
        leg = _legend_line(fig, items, fontsize, y)
        y = leg.get_window_extent(renderer).transformed(inv).y1 + LEGEND_LINE_GAP_IN / fig.get_figheight()
        legs.append(leg)
    return legs[::-1]


def attach_legend_grid(fig, arms, y_offset, fontsize, frame_width):
    """Row 1 the arms (and the Std. Dev. key), row 2 the bands this
    figure draws (BANDS_DRAWN), in aligned columns. The Std. Dev. key is dropped if the grid with it
    is wider than the figure; if the grid does not fit even then, the centred lines are used."""
    arm_items, band_items = legend_items(arms, frame_width)
    drawn = [it for it, (k, _, _) in zip(band_items, ACTIVE_STACK) if k in BANDS_DRAWN]
    band_items = drawn or band_items
    std = [it for it in arm_items if isinstance(it[0], StdDevKey)]
    plain = [it for it in arm_items if not isinstance(it[0], StdDevKey)]
    renderer = fig.canvas.get_renderer()
    highlighted = {a['label'] for a in ALL_ARMS if a['highlight']} | {'Rya'}
    # The default spacing first, then a tighter one, each with and without the Std. Dev. key.
    tight_kw = dict(LEGEND_KW, handlelength=1.4, columnspacing=0.7, handletextpad=0.35)
    for kw, row1 in ((LEGEND_KW, plain + std), (tight_kw, plain + std),
                     (LEGEND_KW, plain), (tight_kw, plain)):
        rows = [row1, band_items]
        ncol = max(len(r) for r in rows)
        grid = [r + [(mpatches.Patch(facecolor='none', edgecolor='none'), '')] * (ncol - len(r))
                for r in rows]
        items = [grid[r][c] for c in range(ncol) for r in range(len(grid))]   # column-major
        leg = fig.legend([h for h, _ in items], [l for _, l in items], loc='lower center',
                         bbox_to_anchor=(0.5, y_offset), ncol=ncol, fontsize=fontsize,
                         handler_map={StdDevKey: HandlerStdDev()}, **kw)
        for t in leg.get_texts():
            if t.get_text() in highlighted:
                t.set_fontweight('bold')
        if leg.get_window_extent(renderer).width <= fig.bbox.width * 0.98:
            if row1 is plain and std:
                print('  legend: the Std. Dev. key does not fit and is left out')
            return [leg]
        leg.remove()
    return attach_legend_lines(fig, arms, y_offset, fontsize, frame_width)


def finish_layout(fig, arms, wspace, frame_width, hspace=None):
    """Attach the legend at the shared font, then fit the panels between it and the top margin."""
    h = fig.get_figheight()
    fig.canvas.draw()
    attach = attach_legend_grid if LEGEND_GRID else attach_legend_lines
    legs = attach(fig, arms, y_offset=LEGEND_BOTTOM_IN / h, fontsize=LEGEND_FONT,
                  frame_width=frame_width)
    fig.canvas.draw()
    leg_top = max(l.get_window_extent().transformed(fig.transFigure.inverted()).y1 for l in legs)
    kw = dict(bottom=leg_top + XTICK_ROOM_IN / h, top=1.0 - TOP_ROOM_IN / h, wspace=wspace)
    if hspace is not None:
        kw['hspace'] = hspace
    fig.subplots_adjust(**kw)

    # Keep every panel title inside the figure. The PageRank column is narrower than its title, and
    # at the micro-benchmark text size the title ran past the right edge. Pull the right margin in
    # by the overflow; a few passes, since narrowing the panels also moves the title's centre.
    pad = 0.08 / fig.get_figwidth()
    inv = fig.transFigure.inverted()
    for _ in range(4):
        fig.canvas.draw()
        titled = [ax for ax in fig.axes if ax.get_title()]
        if not titled:
            break
        x1 = max(ax.title.get_window_extent().transformed(inv).x1 for ax in titled)
        over = x1 - (1.0 - pad)
        if over <= 1e-4:
            break
        fig.subplots_adjust(right=fig.subplotpars.right - over)

    # The bottom margin follows the lowest tick label, which then sits XTICK_GAP_IN above the legend.
    for _ in range(4):
        fig.canvas.draw()
        renderer = fig.canvas.get_renderer()
        low = min(ax.get_tightbbox(renderer).transformed(inv).y0 for ax in fig.axes if ax.get_visible())
        need = leg_top + XTICK_GAP_IN / h - low
        if abs(need) <= 1e-4:
            break
        fig.subplots_adjust(bottom=fig.subplotpars.bottom + need)


def render_figure1(arms, suffix):
    """FIGURE 1: NoReducerJob for Enron & NY Taxi (1x2)."""
    fig1, axes1 = plt.subplots(1, 2, figsize=FIG1_SIZE)

    BANDS_DRAWN.clear()                 # this figure's drawn bands
    draw_single_job_subplot(axes1[0], arms, file_enron, '', title_enron_base,
                            y_label=FIG1_Y_LABEL)
    draw_single_job_subplot(axes1[1], arms, file_yellow, '', title_yellow_base, y_label='')

    # Both panels share one y range (FIG1_SHARE_Y); NY Taxi then drops its tick labels.
    wspace = 0.12
    if FIG1_SHARE_Y:
        top = max(axes1[0].get_ylim()[1], axes1[1].get_ylim()[1])
        for ax in axes1:
            ax.set_ylim(0, top)
        axes1[1].tick_params(axis='y', labelleft=False)
        wspace = FIG1_WSPACE

    plt.tight_layout()
    finish_layout(fig1, arms, wspace=wspace, frame_width=HIGHLIGHT_FRAME_WIDTH_FIG1)
    name = 'Figure1_NoReducerJob_Enron_vs_NYTaxi' + suffix
    fig1.savefig(name + '.png', dpi=300)
    fig1.savefig(name + '.pdf', format='pdf', bbox_inches='tight')
    fig1.clf()
    plt.close(fig1)
    print("  [OK] %s.png / .pdf" % name)


def render_figure2(arms, suffix):
    """FIGURE 2: 3x3 Mega-Matrix (Rows = Workers, Cols = Datasets)."""
    # The PageRank column has the physical scale of the dataset columns (4 width units for 4 groups),
    # and spans only the bars it draws plus PR_PAD on each side.
    n_pr = len([a for a in arms if 'pagerank' not in a.get('omit_jobs', set())])
    pr_ratio = 2.0 * single_panel_xhalf(n_pr, len(arms), FIG2_GROUP_FILL)
    # With FIG2_PAGERANK_AS_TABLE the PageRank column (and the gap before it) is left out.
    if FIG2_PAGERANK_AS_TABLE:
        fig2, axes_all = plt.subplots(3, 3, figsize=FIG2_SIZE, gridspec_kw={
            'width_ratios': [4, FIG2_GAP_SHARED, 4]})
        for ax in axes_all[:, 1]:
            ax.set_visible(False)
        axes2 = axes_all[:, [0, 2]]
    else:
        fig2, axes_all = plt.subplots(3, 5, figsize=FIG2_SIZE, gridspec_kw={
            'width_ratios': [4, FIG2_GAP_SHARED, 4, FIG2_GAP_PAGERANK, pr_ratio]})
        for ax in axes_all[:, [1, 3]].ravel():
            ax.set_visible(False)
        axes2 = axes_all[:, [0, 2, 4]]
    BANDS_DRAWN.clear()

    for row_idx, w in enumerate(global_x_nodes):
        title_enron = title_enron_base if row_idx == 0 else ''
        title_yellow = title_yellow_base if row_idx == 0 else ''
        title_pokec = title_pokec_base if row_idx == 0 else ''

        y_label_str = r'$\mathbf{\#\ Worker=' + str(w) + '}$' + '\nTime (s)'

        draw_panel_by_worker(axes2[row_idx, 0], arms, file_enron, jobs_enron, title_enron, w,
                             y_label=y_label_str, group_fill=FIG2_GROUP_FILL)
        draw_panel_by_worker(axes2[row_idx, 1], arms, file_yellow, jobs_yellow, title_yellow, w,
                             y_label='', group_fill=FIG2_GROUP_FILL)
        if not FIG2_PAGERANK_AS_TABLE:      # otherwise PageRank is in a table
            draw_panel_by_worker(axes2[row_idx, 2], arms, file_pokec, pagerank_job, title_pokec, w,
                                 y_label='', group_fill=FIG2_GROUP_FILL)

        # Enron and NY Taxi share the y range of their row; NY Taxi drops its tick labels.
        top = max(axes2[row_idx, 0].get_ylim()[1], axes2[row_idx, 1].get_ylim()[1])
        for c in (0, 1):
            axes2[row_idx, c].set_ylim(0, top)
        axes2[row_idx, 1].tick_params(axis='y', labelleft=False)
        axes2[row_idx, 0].yaxis.label.set_fontsize(FIG2_ROW_LABEL_FS)
        if not FIG2_PAGERANK_AS_TABLE and FIG2_PR_YAXIS_RIGHT:
            axes2[row_idx, 2].yaxis.tick_right()

    plt.tight_layout()
    # wspace 0.12 -> 0.22: the larger tick labels of the middle and right columns ran into the
    # panel to their left.
    # The spacer columns set the gaps, so wspace is 0; rows FIG2_HSPACE apart.
    finish_layout(fig2, arms, wspace=0.0, frame_width=HIGHLIGHT_FRAME_WIDTH_FIG2, hspace=FIG2_HSPACE)

    name = 'Figure2_Combined_All_ReducerJobs' + suffix
    fig2.savefig(name + '.png', dpi=300)
    fig2.savefig(name + '.pdf', format='pdf', bbox_inches='tight')
    fig2.clf()
    plt.close(fig2)
    print("  [OK] %s.png / .pdf" % name)


for arm_keys, suffix in VARIANTS:
    arms = [ARM_BY_KEY[k] for k in arm_keys]
    print("\nRendering the %d-arm variant (%s) ..." % (len(arms), suffix or 'both Opaque'))
    # The legend font is the fixed print size; the legend wraps instead of shrinking
    # (choose_legend_font is not used).
    LEGEND_FONT = FS_LEGEND
    _pending.clear()
    render_figure1(arms, suffix)
    render_figure2(arms, suffix)

# The pending list of the LAST (smaller) variant is a subset of the first; report the first's.
_pending.clear()
for arm in ALL_ARMS:
    for inp, jobs in [(file_enron, [''] + jobs_enron), (file_yellow, [''] + jobs_yellow),
                      (file_pokec, pagerank_job)]:
        for j in jobs:
            if j in arm.get('omit_jobs', set()):
                continue
            for w in global_x_nodes:
                get_metrics(arm, inp, j, w)
if _pending:
    by_arm = {}
    for a, inp, j, w in _pending:
        by_arm.setdefault((a, inp.split('_Rya')[0], j), []).append(w)
    print("\nNot measured yet (drawn empty, NOT zero):")
    for (a, inp, j), ws in sorted(by_arm.items()):
        print("  %-13s %-26s %-15s W=%s" % (a, inp, j, ','.join(str(x) for x in sorted(ws))))

print("\nFinished! Both variants rendered: both Opaque arms, and Opaque-OSORT only.")
