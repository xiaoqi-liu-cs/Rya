import csv
import re
import numpy as np
import matplotlib.pyplot as plt
from matplotlib.lines import Line2D
from matplotlib.ticker import MultipleLocator
import os

# ==============================================================================
# Global Configuration & Plotting Options
# ==============================================================================
# Set clean, standard fonts for academic papers
plt.rcParams.update({'font.size': 14}) 
# Ensure PDF fonts are embedded correctly for selectable text in LaTeX
plt.rcParams['pdf.fonttype'] = 42 
plt.rcParams['ps.fonttype'] = 42

# Define common edge parameters for the academic look
spine_color = '#222222'
spine_width = 1.2

# Universal line parameters for consistency with Trend charts
line_lw = 2.5
marker_sz = 8

data_dict = {
    'OSORT=Bitonic Sort': {}
}

algo_file_map = {
    'OSORT=Bitonic Sort': 'Bitonic'
}

rows_labels = ['20', '22', '24', '26', '27', '28']
x_rows = [20, 22, 24, 26, 27, 28]
x_keys = [4, 6, 8, 10, 12, 14, 16, 18, 20]

file_pattern = re.compile(r'random_2\^(\d+)Rows_2\^(\d+)Keys')
algos_map = {
    'bitonic': 'OSORT=Bitonic Sort'
}

# ==============================================================================
# STEP 1: Secure Data Parsing
# ==============================================================================
def load_csv_data():
    """Safely loads both Baseline and OHIST CSVs with missing-file protection."""
    # 1.1 Read Baseline Data
    if os.path.exists('benchmark_SortAlign.csv'):
        with open('benchmark_SortAlign.csv', 'r', encoding='utf-8-sig') as f:
            reader = csv.DictReader(f)
            for row in reader:
                # Only keep the aggregated 'Median' repetition row for each group.
                # (Files without a Repetition column default to 'Median' so old-format CSVs still work.)
                if row.get('Repetition', 'Median') != 'Median':
                    continue

                algo = algos_map.get(row['Mode'].lower())
                if not algo: continue
                
                m = file_pattern.search(row['FileName'])
                if not m: continue
                
                r_val, k_val = m.groups()
                k_label = 'Sort+Align' 
                
                if k_label not in data_dict[algo]: data_dict[algo][k_label] = {}
                if 'Total' not in data_dict[algo][k_label]: data_dict[algo][k_label]['Total'] = {}
                
                try:
                    data_dict[algo][k_label]['Total'][r_val] = float(row['Total'])
                except ValueError:
                    data_dict[algo][k_label]['Total'][r_val] = np.nan
    else:
        print("[Warning] benchmark_SortAlign.csv not found!")

    # 1.2 Read OHIST Data
    if os.path.exists('benchmark_OHIST.csv'):
        with open('benchmark_OHIST.csv', 'r', encoding='utf-8-sig') as f:
            reader = csv.DictReader(f)
            for row in reader:
                # Only keep the aggregated 'Median' repetition row for each group.
                if row.get('Repetition', 'Median') != 'Median':
                    continue

                algo = algos_map.get(row['Mode'].lower())
                if not algo: continue
                
                m = file_pattern.search(row['FileName'])
                if not m: continue
                
                r_val, k_val = m.groups()
                batch_size = row.get('BatchSize', '')
                k_label = f'$k=2^{{{k_val}}}$ ({batch_size})' if str(batch_size).isdigit() else f'$k=2^{{{k_val}}}$'
                
                if k_label not in data_dict[algo]: data_dict[algo][k_label] = {}
                if 'Total' not in data_dict[algo][k_label]: data_dict[algo][k_label]['Total'] = {}
                
                try:
                    data_dict[algo][k_label]['Total'][r_val] = float(row['Total'])
                except ValueError:
                    data_dict[algo][k_label]['Total'][r_val] = np.nan
    else:
        print("[Warning] benchmark_OHIST.csv not found!")

load_csv_data()

algo = 'OSORT=Bitonic Sort'
short_algo = algo_file_map[algo]

colors = plt.cm.tab10.colors

def sort_legend(handles, labels):
    """Sorts legend so Sort+Align stays at the end, and numerical k values sort ascending."""
    def extract_val(label):
        if label == 'Sort+Align': return float('inf') 
        m = re.search(r'2\^{?(\d+)}?', label)
        if m: return int(m.group(1))
        return -1
    
    hl = sorted(zip(handles, labels), key=lambda x: extract_val(x[1]))
    if not hl: return [], []
    return zip(*hl)


# ==============================================================================
# Plot 1: Total Time vs Number of Rows (n)
# ==============================================================================
print("\nRendering OHIST Microbenchmark: Time vs Rows (n)...")
fig1, ax1 = plt.subplots(figsize=(8, 6.5))

c_idx = 0
for k in data_dict[algo]:
    y_vals = [data_dict[algo][k]['Total'].get(r, np.nan) for r in rows_labels]
    label = 'Sort+Align' if k == 'Sort+Align' else k.split(' ')[0]
    
    if k == 'Sort+Align':
        ax1.plot(x_rows, y_vals, marker='*', markersize=12, linewidth=line_lw, color='black', linestyle='--', label=label, zorder=10)
    else:
        ax1.plot(x_rows, y_vals, marker='o', markersize=marker_sz, linewidth=line_lw, color=colors[c_idx % len(colors)], label=label, alpha=0.9)
        c_idx += 1

ax1.set_xlabel('# key-value pairs ($n$)', fontsize=15)
ax1.set_ylabel('Time (s)', fontsize=15)

all_n_ticks = np.arange(min(x_rows), max(x_rows) + 1)
ax1.set_xticks(all_n_ticks)
ax1.set_xticklabels([f'$2^{{{r}}}$' if r in x_rows else '' for r in all_n_ticks], fontsize=14)
ax1.tick_params(axis='y', labelsize=14)

ax1.yaxis.set_minor_locator(MultipleLocator(50))
ax1.grid(True, which='major', linestyle='--', alpha=0.5)
ax1.grid(True, which='minor', axis='y', linestyle='--', alpha=0.3)

for spine in ax1.spines.values():
    spine.set_linewidth(spine_width)
    spine.set_edgecolor(spine_color)
    
handles, labels = ax1.get_legend_handles_labels()
sorted_handles, sorted_labels = sort_legend(handles, labels)

# >>>>>>>>>>>>>>>>>>> [MODIFIED: ENLARGED LEGEND AND ADDED BACKGROUND BOX] >>>>>>>>>>>>>>>>>>>
# 1. Set frameon=True to enable the background box.
# 2. Added facecolor='#f8f9fa' (a very light, elegant grey/white) and framealpha=0.95.
# 3. Increased fontsize from 12 to 15.
# 4. Added edgecolor to give it a crisp border.
ax1.legend(sorted_handles, sorted_labels, loc='upper left', fontsize=15, 
           frameon=True, facecolor='#f8f9fa', edgecolor='#cccccc', framealpha=0.95, ncol=1)
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<

plt.tight_layout()
fig1.subplots_adjust(bottom=0.12, top=0.95, left=0.12, right=0.95)

out1 = f'{short_algo}_time_vs_n'
fig1.savefig(f'{out1}.png', dpi=300)
fig1.savefig(f'{out1}.pdf', format='pdf', bbox_inches='tight')
plt.close(fig1)


# ==============================================================================
# Plot 2: Total Time vs Key Size (k)
# ==============================================================================
print("Rendering OHIST Microbenchmark: Time vs Key Size (k)...")
fig2, ax2 = plt.subplots(figsize=(8, 6.5))

for i, r in enumerate(rows_labels):
    y_vals = []
    for key_val in x_keys:
        target_prefix = f'$k=2^{{{key_val}}}$'
        k_str = [key for key in data_dict[algo].keys() if key.startswith(target_prefix) and (len(key) == len(target_prefix) or key[len(target_prefix)] == ' ')]
        if k_str:
            y_vals.append(data_dict[algo][k_str[0]]['Total'].get(r, np.nan))
        else:
            y_vals.append(np.nan)
        
    color = colors[i % len(colors)]
    ax2.plot(x_keys, y_vals, marker='o', markersize=marker_sz, color=color, linewidth=line_lw, label='_nolegend_')
        
    baseline_val = data_dict[algo].get('Sort+Align', {}).get('Total', {}).get(r, np.nan)
    if not np.isnan(baseline_val):
        ax2.axhline(y=baseline_val, color=color, linestyle='--', alpha=0.8, linewidth=line_lw, label='_nolegend_')

ax2.set_xlabel('# keys ($k$)', fontsize=15)
ax2.set_ylabel('Time (s)', fontsize=15)

ax2.set_xticks(x_keys)
ax2.set_xticklabels([f'$2^{{{k}}}$' for k in x_keys], fontsize=14)
ax2.tick_params(axis='y', labelsize=14)

ax2.yaxis.set_minor_locator(MultipleLocator(50))
ax2.grid(True, which='major', linestyle='--', alpha=0.5)
ax2.grid(True, which='minor', axis='y', linestyle='--', alpha=0.3)

for spine in ax2.spines.values():
    spine.set_linewidth(spine_width)
    spine.set_edgecolor(spine_color)

# >>>>>>>>>>>>>>>>>>> [MODIFIED: ENLARGED LEGEND AND ADDED BACKGROUND BOX] >>>>>>>>>>>>>>>>>>>
# 1. Increased markersize from 7 to 10 for better visibility in the legend.
# 2. Increased linewidth inside the legend to 3.0 to make the lines bolder.
custom_lines_2 = [
    Line2D([0], [0], color='black', lw=3.0, label='OHIST'),
    Line2D([0], [0], color='black', lw=3.0, linestyle='--', label='Sort+Align')
]
for i, r in enumerate(rows_labels):
    c = colors[i % len(colors)]
    custom_lines_2.append(Line2D([0], [0], color=c, lw=3.0, marker='s', markersize=10, label=f'$n=2^{{{r}}}$'))
    
# 3. Set frameon=True, added facecolor, and increased fontsize to 15.
ax2.legend(handles=custom_lines_2, loc='upper left', fontsize=15, 
           frameon=True, facecolor='#f8f9fa', edgecolor='#cccccc', framealpha=0.95, ncol=1)
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<

plt.tight_layout()
fig2.subplots_adjust(bottom=0.12, top=0.95, left=0.12, right=0.95)

out2 = f'{short_algo}_time_vs_k'
fig2.savefig(f'{out2}.png', dpi=300)
fig2.savefig(f'{out2}.pdf', format='pdf', bbox_inches='tight')
plt.close(fig2)

print("\nBoth OHIST Microbenchmark plots synchronized with elegant, highly visible internal legends!")
