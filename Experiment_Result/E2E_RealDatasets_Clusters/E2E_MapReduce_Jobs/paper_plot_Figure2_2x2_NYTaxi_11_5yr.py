"""Figure 2 (OnlyOpaqueOSORT variant) as a 2 x 2 arrangement of its rows, plus NY Taxi 11.5 year:

    W=8:  Enron | NY Taxi 1.5 yr | Pokec        W=16: Enron | NY Taxi 1.5 yr | Pokec
    W=32: Enron | NY Taxi 1.5 yr | Pokec        NY Taxi 11.5 yr, W=32 (Shuffle, HistCt, Sort, PK-Med, InvIdx)
    legend: one line along the bottom edge

New figure, new file: paper_plot_All_Together.py and its figures are not changed. Its code draws
everything here:
  * the script is executed up to its render loop (in this folder: it opens its CSVs and run_overrides.csv
    by relative name), so data, run overrides, bands, textures, error bars and text sizes are its own;
  * its render_figure2 is run once with savefig intercepted (nothing is written), to read the final
    position of every panel of Figure 2 in inches; each block here is one row of Figure 2, with those
    panel positions, widths and heights, and the gap Figure 2 leaves between its rows;
  * every panel is drawn by its draw_panel_by_worker, with Figure 2's arguments and post-processing
    (Enron and NY Taxi share the y range of their row; PageRank's y axis on the right);
  * the NY Taxi 11.5 year panel holds 5 groups at the width of Figure 2's groups, so its bars are as wide
    as theirs; it names its dataset inside the panel (upper-left), the y range raised to clear the name,
    and has no row label (its 32 workers go into the caption);
  * Enron and NY Taxi 1.5 year sit ENRON_NY_EXTRA_GAP_IN further apart than in Figure 2.
Output (this folder): Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT.png / .pdf
"""
import os

import numpy as np
import matplotlib
matplotlib.use('Agg')
import matplotlib.figure as mfigure
import matplotlib.pyplot as plt
import matplotlib.transforms as mtransforms
from matplotlib.ticker import MaxNLocator

HERE = os.path.dirname(os.path.abspath(__file__))
NAME = 'Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT'

FILE_11_5YR = 'yellow_tripdata_20112026_Rya_Input_2^30.csv'
TITLE_11_5YR = 'NY Taxi - 11.5 year'
JOBS_11_5YR = ['', 'histogram', 'globalsort', 'perkeymedian', 'invertedindex']
TICKS_11_5YR = ['Shuffle', 'HistCt', 'Sort', 'PK-Med', 'InvIdx']
BLOCK_GAP_IN = 0.45       # between the left block's right-most label and the right block's labels
BOTTOM_IN = 0.75          # below the lower blocks' panels: their tick labels
ENRON_NY_EXTRA_GAP_IN = 0.12   # added to Figure 2's gap between the Enron and NY Taxi 1.5-year panels
TITLE_CLEARANCE = 0.03    # axes fraction between the 11.5-year name and the highest bar below it
LEGEND_ROOM_IN = 0.75     # below the tick labels: the one-line legend
LEGEND_BOTTOM_IN = 0.08   # legend distance from the bottom edge (Figure 2's)
MIN_COLUMNSPACING = 0.5      # the legend's column spacing (font-size units) may not fall below this

# ------------------------------------------------------------------------------------------------
# Figure 2's script, executed up to its render loop, in this folder.
# ------------------------------------------------------------------------------------------------
_src_file = os.path.join(HERE, 'paper_plot_All_Together.py')
with open(_src_file, encoding='utf-8') as f:
    _src = f.read()
E = {'__name__': 'paper_plot_All_Together', '__file__': _src_file}
_cwd = os.getcwd()
os.chdir(HERE)
exec(compile(_src[:_src.index('\nfor arm_keys, suffix in VARIANTS:')], _src_file, 'exec'), E)
E['LEGEND_FONT'] = E['FS_LEGEND']          # as the render loop sets it
ARM_KEYS, SUFFIX = [v for v in E['VARIANTS'] if v[1] == '_OnlyOpaqueOSORT'][0]
ARMS = [E['ARM_BY_KEY'][k] for k in ARM_KEYS]


# ------------------------------------------------------------------------------------------------
# 1. Figure 2's layout: render it with savefig intercepted and read its panel positions (inches).
# ------------------------------------------------------------------------------------------------
LAYOUT = {}


def _capture(fig, *args, **kwargs):
    if LAYOUT:
        return
    fig.canvas.draw()
    w, h = fig.get_size_inches()
    shown = [ax for ax in fig.axes if ax.get_visible()]
    boxes = sorted(((ax.get_position().x0 * w, ax.get_position().y0 * h,
                     ax.get_position().width * w, ax.get_position().height * h) for ax in shown),
                   key=lambda b: (-round(b[1], 3), b[0]))
    rows = [boxes[i:i + 3] for i in range(0, len(boxes), 3)]          # 3 rows x (Enron, NY Taxi, Pokec)
    for leg in fig.legends:      # the row's extent without Figure 2's legend, whose width follows its names (2026-10-24)
        leg.set_visible(False)
    tight = fig.get_tightbbox(fig.canvas.get_renderer())              # inches
    LAYOUT.update(width=w, height=h, cols=[(b[0], b[2]) for b in rows[0]], row_h=rows[0][0][3],
                  row_gap=rows[0][0][1] - (rows[1][0][1] + rows[1][0][3]),
                  top_room=h - (rows[0][0][1] + rows[0][0][3]), tight_x0=tight.x0, tight_x1=tight.x1)


_savefig = mfigure.Figure.savefig
mfigure.Figure.savefig = _capture
try:
    E['_pending'].clear()
    E['render_figure2'](ARMS, SUFFIX)
finally:
    mfigure.Figure.savefig = _savefig


# ------------------------------------------------------------------------------------------------
# 2. The 2 x 2 figure.
# ------------------------------------------------------------------------------------------------
def raise_to_clear(ax, text):
    """Raise the top of ax's y range just enough for `text` (upper-left, axes fraction) to clear every bar
    and error bar under its x span by TITLE_CLEARANCE."""
    ax.figure.canvas.draw()
    box = text.get_window_extent().transformed(ax.transData.inverted())
    highest = 0.0
    for p in ax.patches:
        if p.get_transform() == ax.transData and p.get_x() <= box.x1 and p.get_x() + p.get_width() >= box.x0:
            highest = max(highest, p.get_y() + p.get_height())
    for c in ax.collections:
        for seg in c.get_segments():
            seg = np.asarray(seg)
            if seg.size and seg[:, 0].min() <= box.x1 and seg[:, 0].max() >= box.x0:
                highest = max(highest, seg[:, 1].max())
    ymin, ymax = ax.get_ylim()
    frac = text.get_window_extent().transformed(ax.transAxes.inverted()).y0 - TITLE_CLEARANCE
    if ymin + (highest - ymin) / frac > ymax:
        ax.set_ylim(ymin, ymin + (highest - ymin) / frac)


def row_label(w):
    return r'$\mathbf{\#\ Worker=' + str(w) + '}$' + '\nTime (s)'


L = LAYOUT
block_w = L['tight_x1'] - L['tight_x0'] + ENRON_NY_EXTRA_GAP_IN + BLOCK_GAP_IN   # one row of Figure 2, labels included
W = L['tight_x0'] + 2 * block_w
H = L['top_room'] + 2 * L['row_h'] + L['row_gap'] + BOTTOM_IN + LEGEND_ROOM_IN
fig = plt.figure(figsize=(W, H))
E['BANDS_DRAWN'].clear()


def axes_at(x_in, width_in, row):
    y_in = H - L['top_room'] - (row + 1) * L['row_h'] - row * L['row_gap']
    return fig.add_axes([x_in / W, y_in / H, width_in / W, L['row_h'] / H])


def figure2_row(row, col, w, titles):
    """One row of Figure 2 (W = w): Enron | NY Taxi 1.5 year | Pokec, as render_figure2 draws it."""
    dx = col * block_w
    (x_e, w_e), (x_y, w_y), (x_p, w_p) = L['cols']
    g = ENRON_NY_EXTRA_GAP_IN          # NY Taxi and Pokec move right by it; every panel keeps its width
    ax_e, ax_y, ax_p = (axes_at(x_e + dx, w_e, row), axes_at(x_y + g + dx, w_y, row),
                        axes_at(x_p + g + dx, w_p, row))
    fill = E['FIG2_GROUP_FILL']
    E['draw_panel_by_worker'](ax_e, ARMS, E['file_enron'], E['jobs_enron'],
                              E['title_enron_base'] if titles else '', w, y_label=row_label(w), group_fill=fill)
    E['draw_panel_by_worker'](ax_y, ARMS, E['file_yellow'], E['jobs_yellow'],
                              E['title_yellow_base'] if titles else '', w, y_label='', group_fill=fill)
    E['draw_panel_by_worker'](ax_p, ARMS, E['file_pokec'], E['pagerank_job'],
                              E['title_pokec_base'] if titles else '', w, y_label='', group_fill=fill)
    top = max(ax_e.get_ylim()[1], ax_y.get_ylim()[1])
    for ax in (ax_e, ax_y):
        ax.set_ylim(0, top)
    ax_y.tick_params(axis='y', labelleft=False)
    ax_e.yaxis.label.set_fontsize(E['FIG2_ROW_LABEL_FS'])
    if E['FIG2_PR_YAXIS_RIGHT']:
        ax_p.yaxis.tick_right()


figure2_row(0, 0, 8, titles=True)
figure2_row(0, 1, 16, titles=True)
figure2_row(1, 0, 32, titles=False)

# Lower right: NY Taxi 11.5 year at 32 workers, 5 groups at Figure 2's group width.
x_e, w_e = L['cols'][0]
unit = w_e / 4.0
x_c = x_e + block_w
ax_c = axes_at(x_c, len(JOBS_11_5YR) * unit, 1)
E['draw_panel_by_worker'](ax_c, ARMS, FILE_11_5YR, JOBS_11_5YR, '', 32, y_label='Time (s)',   # no row label
                          group_fill=E['FIG2_GROUP_FILL'])
ax_c.set_xticklabels(TICKS_11_5YR, fontsize=E['FS_TICK'])
ax_c.yaxis.label.set_fontsize(E['FIG2_ROW_LABEL_FS'])
name = ax_c.text(0.012, 0.955, TITLE_11_5YR, transform=ax_c.transAxes, ha='left', va='top',
                 fontsize=E['FS_TITLE'], zorder=6)
raise_to_clear(ax_c, name)
ax_c.yaxis.set_major_locator(MaxNLocator(nbins=4))

# The legend along the bottom edge, in one line: the arms and the error-bar key, then the bands Figure 2
# draws (Figure 2's legend items and handles). It spans the figure: its column spacing is solved so that
# its ends meet the left- and right-most content of the panels (row labels, tick labels); with Figure 2's
# handles, or with shorter ones if the spacing would fall below MIN_COLUMNSPACING (2026-10-24: the names
# now carry reference numbers, and the fixed spacing no longer reached both edges).
arm_items, band_items = E['legend_items'](ARMS, E['HIGHLIGHT_FRAME_WIDTH_FIG2'])
band_items = [it for it, (k, _, _) in zip(band_items, E['ACTIVE_STACK']) if k in E['BANDS_DRAWN']] or band_items
items = arm_items + band_items
highlighted = {a['label'] for a in E['ALL_ARMS'] if a['highlight']} | {'Rya'}
fig.canvas.draw()
renderer = fig.canvas.get_renderer()
ext = mtransforms.Bbox.union([ax.get_tightbbox(renderer) for ax in fig.axes])          # display units
centre = (ext.x0 + ext.x1) / 2.0 / fig.bbox.width
fs_px = E['FS_LEGEND'] * fig.dpi / 72.0


def make_legend(kw):
    leg = fig.legend([i[0] for i in items], [i[1] for i in items], loc='upper center',
                     bbox_to_anchor=(centre, 0.0), ncol=len(items), fontsize=E['FS_LEGEND'],
                     handler_map={E['StdDevKey']: E['HandlerStdDev']()}, **kw)
    for t in leg.get_texts():
        if t.get_text() in highlighted:
            t.set_fontweight('bold')
    return leg


for kw in (dict(E['LEGEND_KW']), dict(E['LEGEND_KW'], handlelength=1.4, handletextpad=0.35)):
    probe = make_legend(dict(kw, columnspacing=0.0))
    fig.canvas.draw()
    w0 = probe.get_window_extent(renderer).width
    probe.remove()
    # the frame is off: the visible ends sit borderpad inside the legend's box
    spacing = (ext.width + 2 * kw['borderpad'] * fs_px - w0) / ((len(items) - 1) * fs_px)
    if spacing >= MIN_COLUMNSPACING:
        break
if spacing < MIN_COLUMNSPACING:
    print('  [!] the legend line is wider than the figure even with short handles')
leg = make_legend(dict(kw, columnspacing=spacing))


def visible(leg):
    """(left, right) of what the legend draws: the first handle's left edge, the last label's right edge."""
    fig.canvas.draw()
    boxes = [a.get_window_extent(renderer) for a in list(leg.legend_handles) + leg.get_texts()]
    return min(b.x0 for b in boxes), max(b.x1 for b in boxes)


for _ in range(3):   # the box has some slack around what it draws: match the drawn ends to the panels'
    x0, x1 = visible(leg)
    if abs(x0 - ext.x0) + abs(x1 - ext.x1) < 1.0:
        break
    spacing += (ext.width - (x1 - x0)) / ((len(items) - 1) * fs_px)
    centre += ((ext.x0 + ext.x1) - (x0 + x1)) / 2.0 / fig.bbox.width
    leg.remove()
    leg = make_legend(dict(kw, columnspacing=spacing))
fig.canvas.draw()
leg_box = leg.get_window_extent()
print('  legend %.2f x %.2f in, one line (column spacing %.2f em); panels span %.2f in'
      % (leg_box.width / fig.dpi, leg_box.height / fig.dpi, spacing, ext.width / fig.dpi))
# The legend's top XTICK_GAP_IN (Figure 2's) below the lowest tick labels; the space left below it is
# cropped when the figure is saved (bbox_inches='tight').
low = min(ax.get_tightbbox(fig.canvas.get_renderer()).y0 for ax in fig.axes)          # display units
leg.set_bbox_to_anchor((centre, (low - E['XTICK_GAP_IN'] * fig.dpi) / fig.bbox.height), transform=fig.transFigure)
fig.canvas.draw()

fig.savefig(os.path.join(HERE, NAME + '.png'), dpi=300, bbox_inches='tight')
fig.savefig(os.path.join(HERE, NAME + '.pdf'), format='pdf', bbox_inches='tight')
plt.close(fig)
os.chdir(_cwd)
print('[OK] %s.png / .pdf' % NAME)
