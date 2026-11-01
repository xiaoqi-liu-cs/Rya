"""Timing_Combined for the paper: the figure of paper_plot_Timing.render_combined, with

  * the protocol phases named 'histogram creation [56] / OHIST' and 'balanced allocation [56] / OALLOC'
    in the legend (Weave's steps by their names, with Weave's reference number; Rya's by its algorithms);
  * the legend in one line if it fits, else in two: the worker ranks and the error-bar key, then the
    two phases (paper_plot_Timing's fallback would drop the error-bar key or split it off with the phases);
  * the two rows closer together (ROW_PAD, tight_layout h_pad; render_combined uses 1.2) and lower
    (PANEL_H_IN, the height of every panel; render_combined's are 2.75 in on its 7.6 in canvas).

paper_plot_Timing.py is imported, not changed: data, run selection, error bars ('trimmed': median of five
runs, middle-three min-max), colours, bar layout, text sizes and the rotation check of (b) are its own.
render_combined and finish_combined are copied here with the changes above marked [paper].
Output (this folder): Timing_Combined_Paper.png / .pdf (Timing_Combined.* is left as it is).
"""
import io
import contextlib
import os

import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import matplotlib.patches as mpatches

with contextlib.redirect_stdout(io.StringIO()):     # its load summary is printed by its own run
    import paper_plot_Timing as T

HERE = os.path.dirname(os.path.abspath(__file__))
NAME = 'Timing_Combined_Paper'
# [paper] Weave's steps, with Weave's reference number in the paper (2026-10-24; update if renumbered)
PHASE_NAMES = {'HIST': 'histogram creation [56]', 'ALLOC': 'balanced allocation [56]'}
ROW_PAD = 0.3              # [paper] tight_layout h_pad between the rows (font-size units)
PANEL_H_IN = 2.2           # [paper] slightly flatter panels; 2.4 in before this adjustment
LEGEND_LINE_GAP_IN = 0.02  # between two legend lines (finish_combined's)


def phase_label(i):
    """'histogram creation / OHIST': Weave's step by its name, then Rya's algorithm."""
    return ' / '.join(PHASE_NAMES.get(arm['protocol'][i], arm['protocol'][i]) for arm in T.ARMS)


def finish_combined(fig, lines_options, x_label, span_axes):
    """[paper] As T.finish_combined, but the legend layouts to try are given: the first whose every
    line fits the figure's width is used. Lines along the bottom edge, one x-axis label centred under
    span_axes above them, the panels fitted above that."""
    h = fig.get_figheight()
    inv = fig.transFigure.inverted()
    fig.canvas.draw()
    renderer = fig.canvas.get_renderer()

    def make(items, y):
        return fig.legend([i[0] for i in items], [i[1] for i in items], loc='lower center',
                          bbox_to_anchor=(0.5, y), ncol=len(items), fontsize=T.FS_LEGEND, frameon=False,
                          handlelength=1.8, handleheight=1.2, columnspacing=1.0, handletextpad=0.5,
                          borderpad=0.15, borderaxespad=0.0, handler_map={T.StdDevKey: T.HandlerStdDev()})

    def fits(items):
        probe = make(items, 0.0)
        ok = probe.get_window_extent(renderer).width <= fig.bbox.width * 0.98
        probe.remove()
        return ok

    lines = next((ls for ls in lines_options if all(fits(l) for l in ls)), lines_options[-1])
    print('  legend: %d line(s)' % len(lines))
    y = T.LEGEND_BOTTOM_IN / h
    for items in reversed(lines):
        leg = make(items, y)
        y = leg.get_window_extent(renderer).transformed(inv).y1 + LEGEND_LINE_GAP_IN / h
    label = fig.text(0.5, y + T.LEGEND_GAP_IN / h, x_label, ha='center', va='bottom', fontsize=T.FS_LABEL)
    fig.canvas.draw()
    label_top = label.get_window_extent(renderer).transformed(inv).y1
    rect = (0, label_top + 0.04 / h, 1, 1)
    fig.tight_layout(rect=rect, pad=0.4, h_pad=ROW_PAD)
    fig.canvas.draw()
    x0 = min(ax.get_position().x0 for ax in span_axes)
    x1 = max(ax.get_position().x1 for ax in span_axes)
    label.set_x((x0 + x1) / 2.0)
    return rect


def build(fig_h):
    """The figure on a 13.7 x fig_h in canvas (render_combined, with the [paper] changes)."""
    rank = T.MEDIAN_RANK[T.FIG_MEDIAN]
    pops = list(T.FIG1_POPULARITY)
    reducer = {a['key']: [T.reducer_ranks(a, p) for p in pops] for a in T.ARMS}
    protocol = {a['key']: [T.protocol_breakdown(a, p, rank) for p in pops] for a in T.ARMS}

    ratios = T.COMBINED_WIDTH_RATIOS or T.combined_width_ratios(len(pops))
    fig, axes = plt.subplots(len(T.ARMS), 2, figsize=(T.COMBINED_FIG_SIZE[0], fig_h), sharex='col',
                             squeeze=False, gridspec_kw={'width_ratios': ratios})
    for r, arm in enumerate(T.ARMS):
        ax_a, ax_b = axes[r]
        T.draw_grouped(ax_a, reducer[arm['key']], T.RANK_COLORS)
        T.draw_stacked(ax_b, protocol[arm['key']], T.PROTOCOL_PHASE_COLORS, width=T.COMBINED_PROTOCOL_BAR_WIDTH)
        show = T.COMBINED_SHOW_TITLES and r == 0
        T.style_axes(ax_a, len(pops), T.COMBINED_TITLES[0] if show else '',
                     r'$\mathbf{%s}$' % arm['short'] + '\n' + T.COMBINED_Y_LABEL)
        T.style_axes(ax_b, len(pops), T.COMBINED_TITLES[1] if show else '', '')
        if T.COMBINED_PROTOCOL_BAR_WIDTH >= 1.0:
            ax_b.set_xlim(-0.5 - T.FIG2_BAR_EDGE_PAD, len(pops) - 0.5 + T.FIG2_BAR_EDGE_PAD)
        if T.COMBINED_SHARE_Y:
            top = max(ax_a.get_ylim()[1], ax_b.get_ylim()[1])
            ax_a.set_ylim(0, top)
            ax_b.set_ylim(0, top)
            ax_b.tick_params(axis='y', labelleft=False)
    for c in range(2):
        T.label_x_axes([axes[r][c] for r in range(len(T.ARMS))], pops, uniform_label=T.COMBINED_UNIFORM_TICK)
        axes[-1][c].set_xlabel('')
    labels_b = [T.COMBINED_UNIFORM_TICK if p == T.UNIFORM else T.tick_label(p) for p in pops]
    for r in range(len(T.ARMS)):
        axes[r][1].set_xticklabels(labels_b, fontsize=T.FS_TICK)

    def patch(col):
        return mpatches.Patch(facecolor=col, edgecolor=T.BAR_EDGE_COLOR, linewidth=T.BAR_EDGE_WIDTH)
    ranks = [(patch(c), l) for c, l in zip(T.RANK_COLORS, T.RANK_LABELS)]
    phases = [(patch(c), phase_label(i)) for i, c in enumerate(T.PROTOCOL_PHASE_COLORS)]   # [paper]
    key = [(T.StdDevKey(), T.STD_LABEL)] if T.PLOT_DEVIATION and T.LEGEND_SHOW_ERRBAR_KEY else []
    # [paper] one line; else the ranks and the error-bar key, then the two phases
    rect = finish_combined(fig, [[ranks + phases + key], [ranks + key, phases]], T.X_LABEL, list(axes[-1]))

    fig.canvas.draw()
    boxes = [t.get_window_extent() for t in axes[-1][1].get_xticklabels()]
    gap = 0.2 * T.FS_TICK * fig.dpi / 72.0
    if any(b1.x1 + gap > b2.x0 for b1, b2 in zip(boxes, boxes[1:])):
        for r in range(len(T.ARMS)):
            for t in axes[r][1].get_xticklabels():
                t.set_rotation(T.COMBINED_B_ROTATION)
                t.set_ha('right')
                t.set_rotation_mode('anchor')
        fig.tight_layout(rect=rect, pad=0.4, h_pad=ROW_PAD)
    fig.canvas.draw()
    return fig, axes


def main():
    # [paper] the canvas height that gives every panel PANEL_H_IN: build, measure, correct (twice)
    fig_h = T.COMBINED_FIG_SIZE[1]
    for _ in range(3):
        fig, axes = build(fig_h)
        panel_h = axes[0][0].get_position().height * fig_h
        if abs(panel_h - PANEL_H_IN) < 0.005:
            break
        plt.close(fig)
        fig_h += len(T.ARMS) * (PANEL_H_IN - panel_h)
    gap = (axes[0][0].get_position().y0 - axes[1][0].get_position().y1) * fig_h
    print('  canvas %.2f x %.2f in; panels %.2f in high, %.2f in apart' % (T.COMBINED_FIG_SIZE[0], fig_h, panel_h, gap))
    fig.savefig(os.path.join(HERE, NAME + '.png'), dpi=300)
    fig.savefig(os.path.join(HERE, NAME + '.pdf'), format='pdf', bbox_inches='tight')
    print('[OK] %s.png / .pdf  %s' % (NAME, T.print_width_hint(fig)))
    plt.close(fig)


if __name__ == '__main__':
    main()
