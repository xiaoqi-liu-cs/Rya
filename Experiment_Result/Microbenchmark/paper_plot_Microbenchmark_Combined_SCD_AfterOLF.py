"""Figure 4 of the paper as one column-wide figure: the three micro-benchmark panels.

    (a) OHIST vs. # keys (k)          (b) OHIST vs. # key-value pairs (n)
    (c) OALLOC vs. # key-value pairs (n), as wide as (a) and (b) together, and much lower

Reads the same CSVs (in this folder), with the same rules (the 'Median' repetition row of every group),
as paper_plot_OHIST.py and paper_plot_OALLOC.py, which still render the three panels as separate
figures. Text sizes are given in printed points, as in the other
paper figures; the figure prints PRINTED_WIDTH_IN wide (\\columnwidth).

COPY of paper_plot_Microbenchmark_Combined.py (2026-10-20; the original and its figure are unchanged)
that adds SODA to (a), as a dotted horizontal line per n next to the dashed Sort+Align line, and to (b),
as a black dotted line next to the black dashed Sort+Align line. Every
added or changed line is marked [SODA]; the output is Microbenchmark_Combined_SODA.
  SODA = SODA-Code (the authors' released code, ported) at k = 2^20, every step after OLOCALFILTER:
  OSORT-KEY + AGG-SCAN + OSORT-BUCKET + ODISTRIBUTE (none in the released code) + OMERGE + AGG-SCAN-2
  (SODA_COLUMNS; SODA_ONLY_SORTS = True keeps the two sorts only). Read from the 'Median' rows of
  benchmark_SODA.csv (this folder; a copy of SortAlign_vs_SODA/result_compute_only.csv: one node, no
  Spark). Like Sort+Align, these steps sort
  and scan the n records whatever k is, so the value measured at k = 2^20 is drawn across all k.
  Note: that CSV comes from the Sort+Align vs. SODA harness (OSORT_IMPL = recursive), not from the
  micro-benchmark runs of OHIST / Sort+Align in this folder (Rya's padded bitonic sort).

COPY of paper_plot_Microbenchmark_Combined_SODA.py (2026-10-27; the original and its figure are unchanged):
the paper no longer discusses Sort-Count-Align, so (a) and (b) show only OHIST and SODA's
Sort-Count-Distribute. Every changed line is marked [SCD]:
  * Sort+Align (benchmark_SortAlign.csv) is neither read nor drawn;
  * SODA is drawn DASHED (SODA_LS_SCD), the style Sort+Align had: (a) one dashed horizontal line per n,
    (b) the black dashed line with stars. The caption says that it is SODA's Sort-Count-Distribute;
  * the legend name stays 'SODA [36]' (SODA_LABEL; 'Sort-Count-Distribute [36]' at full size made (a)'s
    legend cover the n = 2^28 curve), at SCD_LEGEND_FS_SCALE times the legend font size;
  * the comparison legends: the two SODA [36] entries are left-aligned on separate rows; OHIST shares a row
    with the first n or k entry, and the remaining data entries use two columns whose alignment is not
    widened by the SODA labels.
Output: Microbenchmark_Combined_SCD_AfterOLF.png / .pdf, plus comparison figures for SODA k = 2^20
with k = 2^14 and k = 2^16 from benchmark_SODA_Final.csv.
"""
import csv
import os
import re

import numpy as np
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import matplotlib.patheffects as pe   # [SODA] SODA_STYLE = 'dashdot'
from matplotlib.gridspec import GridSpec
from matplotlib.lines import Line2D
from matplotlib.offsetbox import AnchoredOffsetbox, DrawingArea, HPacker, TextArea, VPacker   # [SODA]
from matplotlib.ticker import MaxNLocator

plt.rcParams['pdf.fonttype'] = 42
plt.rcParams['ps.fonttype'] = 42

HERE = os.path.dirname(os.path.abspath(__file__))
# [SODA] How SODA stands out. 'dotted': dotted lines (diamonds in (b)); 'markers': + open diamonds on (a)'s
# lines and in (b); 'dashdot': thicker dash-dot lines with a white halo; 'labels': dotted, plus the name
# written next to the line. PLOT_SODA_STYLE / PLOT_OUT_DIR override them (used to preview the styles).
SODA_STYLE = os.environ.get('PLOT_SODA_STYLE', 'dotted')
OUT_DIR = os.environ.get('PLOT_OUT_DIR', HERE)
SODA_LS = '-.' if SODA_STYLE == 'dashdot' else ':'
SODA_LS_SCD = '--'   # [SCD] SODA dashed in (a), (b) and the legends (the caption says "dashed"); None: SODA_LS
SODA_LS = SODA_LS_SCD or SODA_LS   # [SCD]
SODA_LW_SCALE = 1.35 if SODA_STYLE == 'dashdot' else 1.0
SODA_HALO = [pe.withStroke(linewidth=3.0 * 1.35 + 3.0, foreground='white')] if SODA_STYLE == 'dashdot' else None
OHIST_DIR = HERE      # benchmark_OHIST.csv, benchmark_SortAlign.csv
OALLOC_DIR = HERE     # benchmark_OALLOC.csv
SODA_CSV = os.path.join(HERE, 'benchmark_SODA.csv')   # [SODA] (copy of ../SortAlign_vs_SODA/result_compute_only.csv)
SODA_FINAL_CSV = os.path.join(HERE, 'benchmark_SODA_Final.csv')   # [SODA] additional k=2^20 comparisons
SODA_METHOD, SODA_K = 'SODA-Code', 20                                                 # [SODA]
SODA_LABEL = 'SODA [36]'   # [SCD] [ref] legend name with the paper's reference number (update if the bibliography is renumbered)
SCD_LEGEND_FS_SCALE = 1.0   # [SCD] font size of SODA_LABEL in the legends, relative to FS_LEGEND
SODA_ONLY_SORTS = False   # [SODA] True: OSORT-KEY + OSORT-BUCKET only
SODA_COLUMNS = (['OSORT-KEY(s)', 'OSORT-BUCKET(s)'] if SODA_ONLY_SORTS else           # [SODA]
                ['OSORT-KEY(s)', 'AGG-SCAN(s)', 'OSORT-BUCKET(s)', 'ODISTRIBUTE(s)', 'OMERGE(s)', 'AGG-SCAN-2(s)', 'OLOCALFILTER(s)'])

# ==============================================================================
# Sizes. The canvas is CANVAS_W wide and prints PRINTED_WIDTH_IN wide, so s pt on the canvas prints
# at s / PT pt; the text sizes below are PRINTED points (the same as in the other paper figures).
# Lines and markers are those of the end-to-end trend figure, which has the same canvas width.
# ==============================================================================
CANVAS_W = 13.7
PRINTED_WIDTH_IN = 3.34
PT = CANVAS_W / PRINTED_WIDTH_IN
FS_TICK = 5.0 * PT
FS_XPOW = 6.0 * PT           # 2^x tick labels: larger, because mathtext sets the exponent smaller
FS_LABEL = 5.5 * PT
FS_TITLE = 5.5 * PT
FS_LEGEND = 4.6 * PT
LINE_LW = 3.0
MARKER_SZ = 10
LEGEND_LW, LEGEND_MS = 3.5, 12
SPINE_COLOR, SPINE_WIDTH = '#222222', 1.2
LEGEND_BOX = dict(frameon=True, facecolor='#f8f9fa', edgecolor='#cccccc', framealpha=0.95,
                  handlelength=1.6, handletextpad=0.4, borderpad=0.4, labelspacing=0.3,
                  columnspacing=0.8)

# Panel heights: (a) and (b) about 1.35 in printed (the end-to-end trend figure uses the same height),
# (c) much lower.
CANVAS_H = 10.6
HEIGHT_RATIOS = (1.0, 0.42)  # (a)/(b) row : (c) row
LEGEND_CLEARANCE = 0.03     # (a), (b): gap between a legend and the highest line below it (axes fraction)
K_LABEL_EVERY = 4            # (a): label 2^4, 2^8, ... (every tick is kept)
N_LABEL_EVERY = 2            # (b): label 2^20, 2^22, ... (every tick is kept)
TITLES = ('(a) OHIST vs. # keys', '(b) OHIST vs. # key-value pairs', '(c) OALLOC vs. # key-value pairs')

# ==============================================================================
# Data: as in paper_plot_OHIST.py / paper_plot_OALLOC.py
# ==============================================================================
ALGO = 'OSORT=Bitonic Sort'
data_dict = {ALGO: {}}
rows_labels = ['20', '22', '24', '26', '27', '28']
x_rows = [20, 22, 24, 26, 27, 28]
x_keys = [4, 6, 8, 10, 12, 14, 16, 18, 20]
file_pattern = re.compile(r'random_2\^(\d+)Rows_2\^(\d+)Keys')
algos_map = {'bitonic': ALGO}


def load_ohist():
    for name, is_sort_align in (('benchmark_OHIST.csv', False),):   # [SCD] Sort+Align is not drawn
        path = os.path.join(OHIST_DIR, name)
        if not os.path.exists(path):
            print('[Warning] %s not found!' % path)
            continue
        with open(path, 'r', encoding='utf-8-sig') as f:
            for row in csv.DictReader(f):
                if row.get('Repetition', 'Median') != 'Median':
                    continue
                algo = algos_map.get(row['Mode'].lower())
                m = file_pattern.search(row['FileName'])
                if not algo or not m:
                    continue
                r_val, k_val = m.groups()
                if is_sort_align:
                    k_label = 'Sort+Align'
                else:
                    batch = row.get('BatchSize', '')
                    k_label = (f'$k=2^{{{k_val}}}$ ({batch})' if str(batch).isdigit()
                               else f'$k=2^{{{k_val}}}$')
                cell = data_dict[algo].setdefault(k_label, {}).setdefault('Total', {})
                try:
                    cell[r_val] = float(row['Total'])
                except ValueError:
                    cell[r_val] = np.nan


def load_oalloc():
    n, total = [], []
    path = os.path.join(OALLOC_DIR, 'benchmark_OALLOC.csv')
    with open(path, 'r', encoding='utf-8-sig') as f:
        for row in csv.DictReader(f):
            if row.get('Repetition', 'Median') != 'Median':
                continue
            if 'bitonic' in row['Mode'].lower().strip():
                m = file_pattern.search(row['FileName'])
                if m:
                    n.append(int(m.group(1)))
                    total.append(float(row['Total']))
    order = np.argsort(n)
    return np.array(n)[order], np.array(total)[order]


def load_soda():   # [SODA]
    """{log2 n (str): seconds of SODA_COLUMNS} from the Median rows of SODA_METHOD at k = 2^SODA_K."""
    out = {}
    with open(SODA_CSV, 'r', encoding='utf-8-sig') as f:
        for row in csv.DictReader(f):
            m = file_pattern.search(row['InputFile'])
            if row['Repetition'] != 'Median' or row['Method'] != SODA_METHOD or not m or int(m.group(2)) != SODA_K:
                continue
            out[m.group(1)] = sum(float(row[c] or 0) for c in SODA_COLUMNS)
    return out


def load_soda_at_k(csv_path, key_bits):
    """{log2 n (str): seconds} from Median SODA-Code rows at k = 2^key_bits."""
    out = {}
    with open(csv_path, 'r', encoding='utf-8-sig') as f:
        for row in csv.DictReader(f):
            m = file_pattern.search(row['InputFile'])
            if (row.get('Repetition') != 'Median' or row.get('Method') != SODA_METHOD or not m
                    or int(m.group(2)) != key_bits):
                continue
            out[m.group(1)] = sum(float(row[c] or 0) for c in SODA_COLUMNS)
    return out


LEGEND_NCOL = 2      # [SODA] (a) and (b): two columns, read row by row
AB_WSPACE = 0.04     # [SODA] gap between (a) and (b), as a fraction of a panel's width
LEGEND_X_MARGIN = 0.03   # [SODA] fit_legend_top: a marker this close (axes fraction) beside a legend counts as under it


def rows_legend(ax, rows, alpha=0.95, free_rows=()):   # [SODA]
    """A legend built row by row, in the upper-left corner, styled as LEGEND_BOX. `rows` is a list of rows of
    one or two handles. A row listed in free_rows is not aligned. Each handle is drawn as a short line with
    its style and marker."""
    fs = FS_LEGEND
    fig = ax.figure
    renderer = fig.canvas.get_renderer()

    def entry(h):
        w, hgt = LEGEND_BOX['handlelength'] * fs, fs
        da = DrawingArea(w, hgt, 0, 0)
        da.add_artist(Line2D([0, w], [hgt / 2] * 2, color=h.get_color(), linestyle=h.get_linestyle(),
                             linewidth=h.get_linewidth()))
        if h.get_marker() not in (None, 'None', '', ' '):
            da.add_artist(Line2D([w / 2], [hgt / 2], marker=h.get_marker(), markersize=h.get_markersize(),
                                 color=h.get_color(), markerfacecolor=h.get_markerfacecolor(),
                                 markeredgecolor=h.get_markeredgecolor(),
                                 markeredgewidth=h.get_markeredgewidth(), linestyle='none'))
        e_fs = fs * SCD_LEGEND_FS_SCALE if h.get_label().startswith(SODA_LABEL) else fs   # [SCD]
        e = HPacker(children=[da, TextArea(h.get_label(), textprops=dict(fontsize=e_fs))],
                    align='center', pad=0, sep=LEGEND_BOX['handletextpad'] * fs)
        e.set_figure(fig)   # measured below, before it is placed
        return e

    boxes = [[entry(h) for h in row] for row in rows]
    pts = lambda b: (b.get_bbox(renderer).width if hasattr(b, 'get_bbox') else b.get_extent(renderer)[0]) * 72.0 / fig.dpi
    col1 = max(pts(r[0]) for i, r in enumerate(boxes) if len(r) == 2 and i not in free_rows)
    packed = []
    for i, r in enumerate(boxes):
        if len(r) == 1:
            packed.append(r[0])
        else:
            pad = DrawingArea(0 if i in free_rows else col1 - pts(r[0]), 1, 0, 0)
            packed.append(HPacker(children=[r[0], pad, r[1]], align='center', pad=0,
                                  sep=LEGEND_BOX['columnspacing'] * fs / 2))   # pad + 2 seps = columnspacing
    box = VPacker(children=packed, align='left', pad=0, sep=LEGEND_BOX['labelspacing'] * fs * 1.6)
    anchored = AnchoredOffsetbox(loc='upper left', child=box, pad=LEGEND_BOX['borderpad'], borderpad=0.5,
                                 frameon=True, prop=dict(size=fs))
    anchored.patch.set_boxstyle('round,pad=0,rounding_size=0.2')
    anchored.patch.set_facecolor(LEGEND_BOX['facecolor'])
    anchored.patch.set_edgecolor(LEGEND_BOX['edgecolor'])
    anchored.patch.set_alpha(alpha)
    anchored.set_zorder(20)
    ax.add_artist(anchored)
    return anchored


def blank_handle():   # [SODA] an empty legend slot
    return Line2D([], [], linestyle='none', label=' ')


def row_major(handles, ncol):   # [SODA]
    """matplotlib fills a legend column by column; reorder (and pad with blanks) so it reads row by row."""
    handles = list(handles)
    nrow = -(-len(handles) // ncol)
    handles += [blank_handle()] * (nrow * ncol - len(handles))
    return [handles[r * ncol + c] for c in range(ncol) for r in range(nrow)]


def sort_legend(handles, labels):
    """Sort+Align last, the k values ascending (as in paper_plot_OHIST.py)."""
    def key(label):
        if label == 'Sort+Align':
            return float('inf')
        m = re.search(r'2\^{?(\d+)}?', label)
        return int(m.group(1)) if m else -1
    hl = sorted(zip(handles, labels), key=lambda x: key(x[1]))
    return zip(*hl) if hl else ([], [])


def style(ax, title, xlabel, ylabel):
    ax.set_title(title, fontsize=FS_TITLE, pad=6)
    ax.set_xlabel(xlabel, fontsize=FS_LABEL)
    if ylabel:
        ax.set_ylabel(ylabel, fontsize=FS_LABEL)
    ax.tick_params(axis='y', labelsize=FS_TICK)
    ax.grid(True, which='major', linestyle='--', alpha=0.5)
    for sp in ax.spines.values():
        sp.set_linewidth(SPINE_WIDTH)
        sp.set_edgecolor(SPINE_COLOR)


def fit_legend_top(ax, leg, ignore_hlines=False):   # [SODA] ignore_hlines: let axhlines pass behind it
    """Raise the top of the y range only as far as needed for the legend (anchored in the upper-left
    corner) to clear every line under it: the highest point of a line whose x lies in the legend's x
    span, or a horizontal line (axhline) anywhere, must end LEGEND_CLEARANCE below the legend."""
    fig = ax.figure
    fig.canvas.draw()
    ymin, ymax = ax.get_ylim()
    box = leg.get_window_extent().transformed(ax.transAxes.inverted())   # axes fraction
    x0, x1 = ax.transAxes.transform((box.x0, 0))[0], ax.transAxes.transform((box.x1, 0))[0]
    x0, x1 = ax.transData.inverted().transform((x0, 0))[0], ax.transData.inverted().transform((x1, 0))[0]
    highest = ymin
    for line in ax.get_lines():
        xs, ys = np.asarray(line.get_xdata(), float), np.asarray(line.get_ydata(), float)
        if line.get_gid() == 'behind_legend':   # [SODA] SODA's markers in (a): hidden by the legend there
            continue
        if line.get_transform() != ax.transData:          # axhline: x in axes fraction, spans the panel
            if not ignore_hlines:   # [SODA]
                highest = max(highest, np.nanmax(ys))
            continue
        pad = LEGEND_X_MARGIN * (ax.get_xlim()[1] - ax.get_xlim()[0])   # [SODA] points just beside the legend count
        under = (xs >= x0 - pad) & (xs <= x1 + pad) & ~np.isnan(ys)
        if under.any():
            highest = max(highest, ys[under].max())
    frac = box.y0 - LEGEND_CLEARANCE      # the highest point must stay below this fraction of the range
    top = ymin + (highest - ymin) / frac
    if top > ymax:
        ax.set_ylim(ymin, top)


def pow2_labels(ticks, every, first, last=None):
    return [f'$2^{{{t}}}$' if ((t - first) % every == 0 or t == last) else '' for t in ticks]


load_ohist()
oalloc_n, oalloc_t = load_oalloc()
soda = load_soda()   # [SODA]
print('[SODA] %s, k = 2^%d, after OLOCALFILTER: %s' % (SODA_METHOD, SODA_K,   # [SODA]
      ', '.join('n=2^%s %.2f s' % (r, soda[r]) for r in rows_labels if r in soda)))
colors = plt.cm.tab10.colors
soda_hlines = []   # [SODA] retained so the additional figure can replace only the original SODA overlays

fig = plt.figure(figsize=(CANVAS_W, CANVAS_H))
gs = GridSpec(2, 2, figure=fig, height_ratios=HEIGHT_RATIOS)
ax_k = fig.add_subplot(gs[0, 0])
ax_n = fig.add_subplot(gs[0, 1], sharey=ax_k)   # (a) and (b) show the same OHIST times: one y axis
ax_c = fig.add_subplot(gs[1, :])

# (a) OHIST vs. k: one line per n, with Sort+Align of the same n as a dashed horizontal line.
for i, r in enumerate(rows_labels):
    y_vals = []
    for key_val in x_keys:
        prefix = f'$k=2^{{{key_val}}}$'
        k_str = [k for k in data_dict[ALGO] if k.startswith(prefix)
                 and (len(k) == len(prefix) or k[len(prefix)] == ' ')]
        y_vals.append(data_dict[ALGO][k_str[0]]['Total'].get(r, np.nan) if k_str else np.nan)
    c = colors[i % len(colors)]
    ax_k.plot(x_keys, y_vals, marker='o', markersize=MARKER_SZ, color=c, linewidth=LINE_LW)
    # [SCD] no dashed Sort+Align line
    if r in soda:   # [SODA] dotted, the same colour as the n
        soda_hlines.append(ax_k.axhline(y=soda[r], color=c, linestyle=SODA_LS, alpha=0.9,
                                       linewidth=LINE_LW * SODA_LW_SCALE, path_effects=SODA_HALO))
        if SODA_STYLE == 'markers':   # open diamonds at every k, as SODA's points in (b)
            ax_k.plot(x_keys, [soda[r]] * len(x_keys), linestyle='none', marker='D', markersize=MARKER_SZ * 0.8,
                      markerfacecolor='white', markeredgecolor=c, markeredgewidth=2.0, gid='behind_legend',
                      zorder=4)
ax_k.set_xticks(x_keys)
ax_k.set_xticklabels(pow2_labels(x_keys, K_LABEL_EVERY, x_keys[0]), fontsize=FS_XPOW)
style(ax_k, TITLES[0], '# keys ($k$)', 'Time (s)')
# [SODA] (a)'s legend, row by row (rows_legend): Sort-Count-Align alone / OHIST, SODA / the six n, two
# per row, in the upper-left corner, where the OHIST curves are low. It clears the curves; only the left
# ends of the horizontal Sort-Count-Align / SODA lines pass behind it (they are constant across k).
# The legends say Sort-Count-Align, the paper's name (Sec. 3.4.3); the CSV and the code say Sort+Align.
SCA_LABEL = 'Sort-Count-Align'
style_handles = [Line2D([0], [0], color='black', lw=LEGEND_LW, label='OHIST'),
                 Line2D([0], [0], color='black', lw=LEGEND_LW * SODA_LW_SCALE, linestyle=SODA_LS, label=SODA_LABEL,
                        **(dict(marker='D', markersize=LEGEND_MS * 0.7, markerfacecolor='white',
                                markeredgecolor='black', markeredgewidth=2.0) if SODA_STYLE == 'markers' else {})),
                 Line2D([0], [0], color='black', lw=LEGEND_LW, linestyle='--', label=SCA_LABEL)]
n_handles = [Line2D([0], [0], color=colors[i % len(colors)], lw=LEGEND_LW, marker='o',
                    markersize=LEGEND_MS * 0.8, label=f'$n=2^{{{r}}}$') for i, r in enumerate(rows_labels)]
ohist_h, soda_h, sca_h = style_handles
# [SCD] OHIST and SODA on one row (Sort-Count-Align is gone), then the six n
leg_k = rows_legend(ax_k, [[ohist_h, soda_h]] + [n_handles[i:i + 2] for i in range(0, len(n_handles), 2)],
                    alpha=1.0, free_rows=(0,))   # row 1 (OHIST, SODA): its own, closer spacing

# (b) OHIST vs. n: one line per k, Sort+Align as the dashed black line.
c_idx = 0
for k in data_dict[ALGO]:
    y_vals = [data_dict[ALGO][k]['Total'].get(r, np.nan) for r in rows_labels]
    if k == 'Sort+Align':
        ax_n.plot(x_rows, y_vals, marker='*', markersize=MARKER_SZ * 1.5, linewidth=LINE_LW,
                  color='black', linestyle='--', label='Sort+Align', zorder=10)
    else:
        ax_n.plot(x_rows, y_vals, marker='o', markersize=MARKER_SZ, linewidth=LINE_LW,
                  color=colors[c_idx % len(colors)], label=k.split(' ')[0], alpha=0.9)
        c_idx += 1
# [SODA] SODA (after OLOCALFILTER, k = 2^20) vs. n: black and dotted, as Sort+Align is black and dashed.
# [SCD] drawn as Sort+Align was: black dashed line with stars
ax_n.plot([int(r) for r in rows_labels if r in soda], [soda[r] for r in rows_labels if r in soda], marker='*',
          markersize=MARKER_SZ * 1.5, linewidth=LINE_LW * SODA_LW_SCALE, color='black', linestyle=SODA_LS, label=SODA_LABEL,
          zorder=10, path_effects=SODA_HALO,
          **(dict(markerfacecolor='white', markeredgewidth=2.0) if SODA_STYLE == 'markers' else {}))
n_ticks = list(range(min(x_rows), max(x_rows) + 1))
ax_n.set_xticks(n_ticks)
ax_n.set_xticklabels(pow2_labels(n_ticks, N_LABEL_EVERY, n_ticks[0]), fontsize=FS_XPOW)
style(ax_n, TITLES[1], '# key-value pairs ($n$)', '')
ax_n.tick_params(axis='y', labelleft=False)
# [SODA] (b)'s legend, row by row as (a)'s: Sort-Count-Align alone / SODA, k = 2^4 / the other k, two per
# row, in the upper-left corner, where every line is still near zero.
h, l = ax_n.get_legend_handles_labels()
methods = {lab: hd for hd, lab in zip(h, l) if lab in ('Sort+Align', SODA_LABEL)}   # [ref]
k_items = sorted(((hd, lab) for hd, lab in zip(h, l) if lab not in methods),
                 key=lambda x: int(re.search(r'2\^{?(\d+)}?', x[1]).group(1)))
k_hd = [hd for hd, _ in k_items]
# [SCD] the OHIST entry of (a) and SODA on one row, as in (a), then the nine k, two per row
leg_n = rows_legend(ax_n, [[ohist_h, methods[SODA_LABEL]]] + [k_hd[i:i + 2] for i in range(0, len(k_hd), 2)],
                    free_rows=(0,))

# (c) OALLOC vs. n, as wide as (a) and (b) together and lower; a single series, named by the title.
ax_c.plot(oalloc_n, oalloc_t, marker='o', markersize=MARKER_SZ, linewidth=LINE_LW, color='#8c564b')
c_ticks = list(range(int(min(oalloc_n)), int(max(oalloc_n)) + 1))
ax_c.set_xticks(c_ticks)
ax_c.set_xticklabels([f'$2^{{{t}}}$' for t in c_ticks], fontsize=FS_XPOW)
ax_c.yaxis.set_major_locator(MaxNLocator(nbins=3))
style(ax_c, TITLES[2], '# key-value pairs ($n$)', 'Time (s)')
ax_c.legend(handles=[Line2D([0], [0], color='#8c564b', lw=LEGEND_LW, marker='o', markersize=LEGEND_MS * 0.8,
                            label='OALLOC')], loc='upper left', fontsize=FS_LEGEND, **LEGEND_BOX)   # [SODA]

fig.tight_layout(pad=0.4, h_pad=1.6, w_pad=1.0)
gs.update(wspace=AB_WSPACE)   # [SODA] (a) and (b) share the y axis: only a narrow gap between them
# The shared y range of (a) and (b) is raised only as far as either legend needs; the layout does not
# change the panel heights again, so one pass after tight_layout is enough.
# [SODA] (a): only the OHIST curves must clear its legend; the horizontal lines pass behind it.
fit_legend_top(ax_k, leg_k, ignore_hlines=True)
fit_legend_top(ax_n, leg_n)
name = 'Microbenchmark_Combined_SCD_AfterOLF'   # [SCD]
for nm, ax, leg in (('(a)', ax_k, leg_k), ('(b)', ax_n, leg_n)):   # [SCD] for checking that the legends fit
    fig.canvas.draw()
    bb = leg.get_window_extent().transformed(ax.transAxes.inverted())
    print('[SCD] %s legend: x %.3f..%.3f, y %.3f..%.3f of the panel; y range %.1f..%.1f s'
          % (nm, bb.x0, bb.x1, bb.y0, bb.y1, ax.get_ylim()[0], ax.get_ylim()[1]))
if SODA_STYLE == 'labels':   # [SODA] the name next to the highest SODA line of (a) and the last point of (b)
    top = max(rows_labels, key=lambda r: soda.get(r, -1))
    ax_k.text(ax_k.get_xlim()[1] - 0.2, soda[top], SODA_LABEL, ha='right', va='bottom', fontsize=FS_LEGEND,
              color=colors[rows_labels.index(top) % len(colors)], fontweight='bold')
    ax_n.annotate(SODA_LABEL, (int(top), soda[top]), xytext=(-0.6 * FS_LEGEND, 0), textcoords='offset points',
                  ha='right', va='center', fontsize=FS_LEGEND, fontweight='bold')
fig.savefig(os.path.join(OUT_DIR, name + '.png'), dpi=300)
fig.savefig(os.path.join(OUT_DIR, name + '.pdf'), format='pdf', bbox_inches='tight')
print('[OK] %s.png / .pdf' % name)

# [SODA] Add two comparison candidates from the final ComputeOnly data. The compact method row groups
# both SODA line styles together, removing the extra legend row from the earlier figure.
soda_final = {bits: load_soda_at_k(SODA_FINAL_CSV, bits) for bits in (14, 16, 20)}
for bits, values in soda_final.items():
    missing = [r for r in rows_labels if r not in values]
    if missing:
        raise ValueError('Missing SODA Final Median rows for k=2^%d at n exponents: %s'
                         % (bits, ', '.join(missing)))
    print('[SODA Final] k=2^%d: %s' % (bits, ', '.join('n=2^%s %.3f s' % (r, values[r])
                                                       for r in rows_labels)))

for line in soda_hlines:
    line.remove()
for line in list(ax_n.get_lines()):
    if line.get_label() == SODA_LABEL:
        line.remove()
leg_k.remove()
leg_n.remove()

comparison_hlines = []
comparison_n_lines = []
comparison_legends = []
for other_bits in (14, 16):
    # Remove the preceding comparison while retaining the OHIST curves and OALLOC panel.
    for line in comparison_hlines + comparison_n_lines:
        line.remove()
    for leg in comparison_legends:
        leg.remove()
    comparison_hlines, comparison_n_lines, comparison_legends = [], [], []

    soda_k20_label = SODA_LABEL + r' ($k=2^{20}$)'
    soda_other_label = SODA_LABEL + rf' ($k=2^{{{other_bits}}}$)'
    for i, r in enumerate(rows_labels):
        c = colors[i % len(colors)]
        comparison_hlines.append(ax_k.axhline(y=soda_final[20][r], color=c, linestyle='--', alpha=0.9,
                                               linewidth=LINE_LW * SODA_LW_SCALE, path_effects=SODA_HALO))
        comparison_hlines.append(ax_k.axhline(y=soda_final[other_bits][r], color=c, linestyle=':', alpha=0.95,
                                               linewidth=LINE_LW * SODA_LW_SCALE))

    # Dashed, filled stars for k=2^20; dotted, open stars for the comparison k.
    comparison_n_lines.append(ax_n.plot(x_rows, [soda_final[20][r] for r in rows_labels], marker='*',
          markersize=MARKER_SZ * 1.5, linewidth=LINE_LW * SODA_LW_SCALE, color='black', linestyle='--',
          label=soda_k20_label, zorder=10, path_effects=SODA_HALO)[0])
    comparison_n_lines.append(ax_n.plot(x_rows, [soda_final[other_bits][r] for r in rows_labels], marker='*',
          markerfacecolor='white', markeredgecolor='black', markeredgewidth=1.5,
          markersize=MARKER_SZ * 1.5, linewidth=LINE_LW * SODA_LW_SCALE, color='black', linestyle=':',
          label=soda_other_label, zorder=11)[0])

    soda20_k_handle = Line2D([0], [0], color='black', lw=LEGEND_LW * SODA_LW_SCALE,
                             linestyle='--', label=soda_k20_label)
    soda_other_k_handle = Line2D([0], [0], color='black', lw=LEGEND_LW * SODA_LW_SCALE,
                                 linestyle=':', label=soda_other_label)
    n_handles = [Line2D([0], [0], color=colors[i % len(colors)], lw=LEGEND_LW, marker='o',
                        markersize=LEGEND_MS * 0.8, label=f'$n=2^{{{r}}}$') for i, r in enumerate(rows_labels)]
    leg_k = rows_legend(ax_k, [[soda20_k_handle],
                               [soda_other_k_handle],
                               [ohist_h, n_handles[0]]] +
                        [n_handles[i:i + 2] for i in range(1, len(n_handles), 2)],
                        alpha=1.0)

    h, l = ax_n.get_legend_handles_labels()
    methods = {lab: hd for hd, lab in zip(h, l) if lab in (soda_k20_label, soda_other_label)}
    k_items = sorted(((hd, lab) for hd, lab in zip(h, l)
                      if lab not in methods and lab != 'Sort+Align'),
                     key=lambda x: int(re.search(r'2\^{?(\d+)}?', x[1]).group(1)))
    k_hd = [hd for hd, _ in k_items]
    leg_n = rows_legend(ax_n, [[methods[soda_k20_label]],
                               [methods[soda_other_label]],
                               [ohist_h, k_hd[0]]] +
                        [k_hd[i:i + 2] for i in range(1, len(k_hd), 2)])
    comparison_legends = [leg_k, leg_n]

    fit_legend_top(ax_k, leg_k, ignore_hlines=True)
    fit_legend_top(ax_n, leg_n)
    new_name = f'Microbenchmark_Combined_SCD_AfterOLF_SODA_k20_k{other_bits}'
    for panel, ax, leg in (('(a)', ax_k, leg_k), ('(b)', ax_n, leg_n)):
        fig.canvas.draw()
        bb = leg.get_window_extent().transformed(ax.transAxes.inverted())
        print('[SODA Final k20/k%d] %s legend: x %.3f..%.3f, y %.3f..%.3f; y range %.1f..%.1f s'
              % (other_bits, panel, bb.x0, bb.x1, bb.y0, bb.y1, ax.get_ylim()[0], ax.get_ylim()[1]))
    fig.savefig(os.path.join(OUT_DIR, new_name + '.png'), dpi=300)
    fig.savefig(os.path.join(OUT_DIR, new_name + '.pdf'), format='pdf', bbox_inches='tight')
    print('[OK] %s.png / .pdf' % new_name)

plt.close(fig)
