import csv
import re
import numpy as np
import matplotlib.pyplot as plt
from matplotlib.lines import Line2D
from matplotlib.ticker import MultipleLocator

# ==============================================================================
# Global Configuration & Plotting Options (Strictly matched with OHIST)
# ==============================================================================
# Set clean, standard fonts for academic papers
plt.rcParams.update({'font.size': 14}) 
# Ensure PDF fonts are embedded correctly for selectable text in LaTeX
plt.rcParams['pdf.fonttype'] = 42 
plt.rcParams['ps.fonttype'] = 42

# Define common edge parameters for the academic look
spine_color = '#222222'
spine_width = 1.2

# Universal line parameters for consistency with OHIST charts
line_lw = 2.5
marker_sz = 8

# ==========================================
# 1. Data Parsing and Loading
# ==========================================
file_pattern = re.compile(r'random_2\^(\d+)Rows_2\^(\d+)Keys')

# Dictionary to store OALLOC data
oalloc_data = {
    'bitonic': {'N': [], 'Total': []}
}

try:
    with open('benchmark_OALLOC.csv', 'r', encoding='utf-8-sig') as f:
        reader = csv.DictReader(f)
        for row in reader:
            # Only keep the aggregated 'Median' repetition row for each group.
            # (Files without a Repetition column default to 'Median' so old-format CSVs still work.)
            if row.get('Repetition', 'Median') != 'Median':
                continue

            mode = row['Mode'].lower().strip()
            if 'bitonic' in mode:
                m = file_pattern.search(row['FileName'])
                if m:
                    r_val, k_val = m.groups()
                    oalloc_data['bitonic']['N'].append(int(r_val))
                    oalloc_data['bitonic']['Total'].append(float(row['Total']))
except FileNotFoundError:
    print("Warning: benchmark_OALLOC.csv not found.")

# ==========================================
# 2. Plot OALLOC Total Time (Bitonic Only)
# ==========================================
if oalloc_data['bitonic']['N']:
    # Match OHIST aspect ratio exactly
    fig_oalloc, ax_oalloc = plt.subplots(figsize=(8, 6.5))

    d = oalloc_data['bitonic']
    sorted_idx = np.argsort(d['N'])
    n_vals = np.array(d['N'])[sorted_idx]
    total_vals = np.array(d['Total'])[sorted_idx]

    all_n_ticks = np.arange(min(n_vals), max(n_vals) + 1)

    plot_color = '#8c564b' # Distinct brown matching the original code
    
    # Apply matching line width and marker size
    ax_oalloc.plot(n_vals, total_vals, 
                   marker='o', markersize=marker_sz, linewidth=line_lw,
                   color=plot_color, label='_nolegend_', zorder=3)

    # Standardize all fonts to match OHIST identically
    ax_oalloc.set_xlabel('# key-value pairs ($n$)', fontsize=15)
    ax_oalloc.set_ylabel('Time (s)', fontsize=15)
    
    ax_oalloc.set_xticks(all_n_ticks)
    
    # Render continuous 2^n labels
    ax_oalloc.set_xticklabels([f'$2^{{{r}}}$' for r in all_n_ticks], fontsize=14)
    ax_oalloc.tick_params(axis='y', labelsize=14)

    # Sparse Y-axis grid to prevent visual clutter
    ax_oalloc.yaxis.set_minor_locator(MultipleLocator(200))
    ax_oalloc.grid(True, which='major', linestyle='--', alpha=0.5, zorder=0)
    ax_oalloc.grid(True, which='minor', axis='y', linestyle='--', alpha=0.3, zorder=0)

    # Apply identical bold Spines
    for spine in ax_oalloc.spines.values():
        spine.set_linewidth(spine_width)
        spine.set_edgecolor(spine_color)

    # Custom bold legend line to match OHIST's enlarged legend setup
    custom_lines = [
        Line2D([0], [0], color=plot_color, lw=3.0, marker='o', markersize=10, label='OALLOC')
    ]

    # Mirror OHIST legend precisely: Internal Upper-Left with elegant background box
    ax_oalloc.legend(handles=custom_lines, loc='upper left', fontsize=15, 
                     frameon=True, facecolor='#f8f9fa', edgecolor='#cccccc', framealpha=0.95, ncol=1)

    # Apply exact same boundary constraints as OHIST_new.py
    plt.tight_layout()
    fig_oalloc.subplots_adjust(bottom=0.12, top=0.95, left=0.12, right=0.95)
    
    # EXPORT: Removed bbox_inches='tight' to strictly enforce the (8, 6.5) dimension!
    out_name = 'OALLOC_Bitonic_time_vs_n'
    fig_oalloc.savefig(f'{out_name}.png', dpi=300)
    fig_oalloc.savefig(f'{out_name}.pdf', format='pdf', bbox_inches='tight')
    plt.close(fig_oalloc)
    
    print(f"OALLOC plot for Bitonic generated successfully! Saved to {out_name}.png & .pdf")
else:
    print("No Bitonic data found to plot.")