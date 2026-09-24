import csv
import re
import numpy as np
import matplotlib.pyplot as plt
from matplotlib.lines import Line2D
import os

# ==============================================================================
# Global Configuration & Plotting Options
# ==============================================================================
plt.rcParams.update({'font.size': 14}) 
plt.rcParams['pdf.fonttype'] = 42 
plt.rcParams['ps.fonttype'] = 42

PLOT_DEVIATION = False  

color_native = '#2ca02c'  
color_weave  = '#1f77b4'  
color_rya    = '#ff7f0e' 

enron_base = 'Enron_Exploded_Rya_Input'
yellow_base = 'yellow_tripdata_20212022_Rya_Input'

WORKER_LINESTYLES = {2: '-', 4: '--', 8: ':'}

def load_trend_data(filename, is_native=False):
    data = {}
    if not os.path.exists(filename):
        print(f"  [Warning] {filename} not found. Skipping its data load.")
        return data

    with open(filename, 'r', encoding='utf-8-sig') as f:
        reader = csv.DictReader(f)
        for row in reader:
            inp = row['InputFile']
            rjob = row['ReducerJob']
            rep = row['Repetition'].strip()
            
            if rjob != '':
                continue
                
            match = re.search(r'(.*)_2\^(\d+)\.csv', inp)
            if not match:
                continue
                
            base_dataset = match.group(1)
            size = int(match.group(2))
            
            try:
                nodes = int(row['NumWorkers'])
            except ValueError:
                continue
                
            if base_dataset not in data:
                data[base_dataset] = {}
            if nodes not in data[base_dataset]:
                data[base_dataset][nodes] = {}
            if size not in data[base_dataset][nodes]:
                data[base_dataset][nodes][size] = {'raw_totals': [], 'median': None}
                
            tot_time = float(row['Total_Time(s)'] if is_native else row['TOTAL_TIME(s)'])
            
            if rep.lower() != 'median' and rep.lower() != 'average':
                data[base_dataset][nodes][size]['raw_totals'].append(tot_time)
                
            elif rep.lower() == 'median':
                data[base_dataset][nodes][size]['median'] = tot_time
                
    return data

print("Loading dataset scaling trends...")
native_data = load_trend_data('NativeSpark.csv', is_native=True)
weave_data  = load_trend_data('Weave.csv', is_native=False)
rya_data    = load_trend_data('Rya.csv', is_native=False)

def draw_trend_subplot(ax, base_dataset, target_workers, title_str, y_label=''):
    n_x, n_y, n_err = [], [], []
    w_x, w_y, w_err = [], [], []
    r_x, r_y, r_err = [], [], []
    
    available_sizes = set()
    for d_store in [native_data, weave_data, rya_data]:
        if base_dataset in d_store and target_workers in d_store[base_dataset]:
            available_sizes.update(d_store[base_dataset][target_workers].keys())
            
    if not available_sizes:
        ax.text(0.5, 0.5, "No Data Yet", ha='center', va='center', fontsize=15)
        return
        
    sorted_sizes = sorted(list(available_sizes))
    
    for size in sorted_sizes:
        n_dict = native_data.get(base_dataset, {}).get(target_workers, {}).get(size, {})
        w_dict = weave_data.get(base_dataset, {}).get(target_workers, {}).get(size, {})
        r_dict = rya_data.get(base_dataset, {}).get(target_workers, {}).get(size, {})
        
        if n_dict.get('median') is not None:
            n_x.append(size)
            n_y.append(n_dict['median'])
            n_err.append(np.std(n_dict['raw_totals']) if len(n_dict['raw_totals']) > 1 else 0.0)
            
        if w_dict.get('median') is not None:
            w_x.append(size)
            w_y.append(w_dict['median'])
            w_err.append(np.std(w_dict['raw_totals']) if len(w_dict['raw_totals']) > 1 else 0.0)
            
        if r_dict.get('median') is not None:
            r_x.append(size)
            r_y.append(r_dict['median'])
            r_err.append(np.std(r_dict['raw_totals']) if len(r_dict['raw_totals']) > 1 else 0.0)

    e_kws = dict(linewidth=2.5, markersize=8, capsize=4, capthick=1.5)
    
    if PLOT_DEVIATION:
        if n_x: ax.errorbar(n_x, n_y, yerr=n_err, fmt='o-', color=color_native, label='NativeSpark', **e_kws)
        if w_x: ax.errorbar(w_x, w_y, yerr=w_err, fmt='s-', color=color_weave, label='Weave', **e_kws)
        if r_x: ax.errorbar(r_x, r_y, yerr=r_err, fmt='^-', color=color_rya, label='Rya', **e_kws)
    else:
        p_kws = {k: v for k, v in e_kws.items() if k not in ['capsize', 'capthick']}
        if n_x: ax.plot(n_x, n_y, 'o-', color=color_native, label='NativeSpark', **p_kws)
        if w_x: ax.plot(w_x, w_y, 's-', color=color_weave, label='Weave', **p_kws)
        if r_x: ax.plot(r_x, r_y, '^-', color=color_rya, label='Rya', **p_kws)

    if title_str:
        ax.set_title(title_str, fontsize=16, pad=10)
        
    ax.set_xlabel('# key-value pairs (n)', fontsize=15)
    
    if y_label:
        ax.set_ylabel(y_label, fontsize=15)  
        
    min_x, max_x = min(sorted_sizes), max(sorted_sizes)
    dense_x_range = list(range(min_x, max_x + 1))
    
    ax.set_xticks(dense_x_range)
    ax.set_xticklabels([f'$2^{{{x}}}$' if x in sorted_sizes else '' for x in dense_x_range], fontsize=14)
    
    ax.grid(True, linestyle='--', alpha=0.5)
    
    for spine in ax.spines.values():
        spine.set_linewidth(1.2)
        spine.set_edgecolor('#222222')


def attach_global_line_legend(ax):
    line_kws = dict(linewidth=2.5, markersize=8)
    native_line = Line2D([0], [0], marker='o', color=color_native, label='NativeSpark', **line_kws)
    weave_line  = Line2D([0], [0], marker='s', color=color_weave, label='Weave', **line_kws)
    rya_line    = Line2D([0], [0], marker='^', color=color_rya, label='Rya', **line_kws)
    
    legend_handles = [native_line, weave_line, rya_line]
    
    # Increased fontsize from 13 to 15 to match OHIST_new.py
    ax.legend(handles=legend_handles, loc='upper left', fontsize=15, 
              frameon=True, facecolor='#f8f9fa', edgecolor='#cccccc', framealpha=0.95, ncol=1)


def draw_combined_trend_subplot(ax, base_dataset, title_str, y_label=''):
    available_sizes = set()
    for d_store in [native_data, weave_data, rya_data]:
        if base_dataset in d_store:
            for w in target_worker_configs:
                if w in d_store[base_dataset]:
                    available_sizes.update(d_store[base_dataset][w].keys())
                    
    if not available_sizes:
        ax.text(0.5, 0.5, "No Data Yet", ha='center', va='center', fontsize=15)
        return
        
    sorted_sizes = sorted(list(available_sizes))
    e_kws = dict(linewidth=2.5, markersize=5, capsize=4, capthick=1.5)
    
    for w in target_worker_configs:
        n_x, n_y, n_err = [], [], []
        w_x, w_y, w_err = [], [], []
        r_x, r_y, r_err = [], [], []
        
        l_style = WORKER_LINESTYLES.get(w, '-')
        
        for size in sorted_sizes:
            if base_dataset in native_data and w in native_data[base_dataset] and size in native_data[base_dataset][w]:
                n_dict = native_data[base_dataset][w][size]
                if n_dict.get('median') is not None:
                    n_x.append(size)
                    n_y.append(n_dict['median'])
                    n_err.append(np.std(n_dict['raw_totals']) if len(n_dict['raw_totals']) > 1 else 0.0)
            
            if base_dataset in weave_data and w in weave_data[base_dataset] and size in weave_data[base_dataset][w]:
                w_dict = weave_data[base_dataset][w][size]
                if w_dict.get('median') is not None:
                    w_x.append(size)
                    w_y.append(w_dict['median'])
                    w_err.append(np.std(w_dict['raw_totals']) if len(w_dict['raw_totals']) > 1 else 0.0)
                    
            if base_dataset in rya_data and w in rya_data[base_dataset] and size in rya_data[base_dataset][w]:
                r_dict = rya_data[base_dataset][w][size]
                if r_dict.get('median') is not None:
                    r_x.append(size)
                    r_y.append(r_dict['median'])
                    r_err.append(np.std(r_dict['raw_totals']) if len(r_dict['raw_totals']) > 1 else 0.0)

        if PLOT_DEVIATION:
            if n_x: ax.errorbar(n_x, n_y, yerr=n_err, marker='o', linestyle=l_style, color=color_native, **e_kws)
            if w_x: ax.errorbar(w_x, w_y, yerr=w_err, marker='o', linestyle=l_style, color=color_weave, **e_kws)
            if r_x: ax.errorbar(r_x, r_y, yerr=r_err, marker='o', linestyle=l_style, color=color_rya, **e_kws)
        else:
            p_kws = {k: v for k, v in e_kws.items() if k not in ['capsize', 'capthick']}
            if n_x: ax.plot(n_x, n_y, marker='o', linestyle=l_style, color=color_native, **p_kws)
            if w_x: ax.plot(w_x, w_y, marker='o', linestyle=l_style, color=color_weave, **p_kws)
            if r_x: ax.plot(r_x, r_y, marker='o', linestyle=l_style, color=color_rya, **p_kws)

    if title_str:
        ax.set_title(title_str, fontsize=16, pad=10)
    ax.set_xlabel('# key-value pairs (n)', fontsize=15)
    if y_label: ax.set_ylabel(y_label, fontsize=15)  
        
    min_x, max_x = min(sorted_sizes), max(sorted_sizes)
    dense_x_range = list(range(min_x, max_x + 1))
    ax.set_xticks(dense_x_range)
    ax.set_xticklabels([f'$2^{{{x}}}$' if x in sorted_sizes else '' for x in dense_x_range], fontsize=14)
    ax.grid(True, linestyle='--', alpha=0.5)
    for spine in ax.spines.values():
        spine.set_linewidth(1.2)
        spine.set_edgecolor('#222222')


def attach_combined_legend(ax):
    line_kws = dict(linewidth=2.5, markersize=5)
    
    n_line = Line2D([0], [0], marker='o', color=color_native, linestyle='-', label='NativeSpark', **line_kws)
    w_line = Line2D([0], [0], marker='o', color=color_weave, linestyle='-', label='Weave (Comm-Oblivious)', **line_kws)
    r_line = Line2D([0], [0], marker='o', color=color_rya, linestyle='-', label='Rya (Doubly-Oblivious)', **line_kws)
    
    w2_line = Line2D([0], [0], color='gray', linestyle=WORKER_LINESTYLES[2], label='# Worker=2', linewidth=3.0)
    w4_line = Line2D([0], [0], color='gray', linestyle=WORKER_LINESTYLES[4], label='# Worker=4', linewidth=3.0)
    w8_line = Line2D([0], [0], color='gray', linestyle=WORKER_LINESTYLES[8], label='# Worker=8', linewidth=3.0)
    
    # 1. Straight order for 1x6 vertical stack
    legend_handles = [r_line, w_line, n_line, w2_line, w4_line, w8_line]
    
    # 2. Changed ncol=1 for strict vertical alignment. 
    # 3. Increased fontsize to 15 to match OHIST_new.py
    ax.legend(handles=legend_handles, loc='upper left', fontsize=15, 
              frameon=True, facecolor='#f8f9fa', edgecolor='#cccccc', framealpha=0.95, ncol=1)


target_worker_configs = [2, 4, 8]

for w in target_worker_configs:
    print(f"\nRendering Scalability Trend Figure for NumWorkers = {w}...")
    
    # Changed from (14, 6.5) to (16, 6.5) so each subplot is exactly 8x6.5, matching OHIST_new.py
    fig, axes = plt.subplots(1, 2, figsize=(16, 6.5))
    
    y_label_str = f'Time (s)\n[W={w}]'
    
    draw_trend_subplot(axes[0], enron_base, w, title_str='Enron Email', y_label=y_label_str)
    draw_trend_subplot(axes[1], yellow_base, w, title_str='NY Taxi', y_label='')
    
    attach_global_line_legend(axes[0])
    plt.tight_layout()
    # ==============================================================================
    # ⬇️⬇️⬇️ MODIFIED CODE: REDUCED WSPACE ⬇️⬇️⬇️
    # ==============================================================================
    # Optimization: Reduced wspace from 0.15 to 0.10 to pull the subplots closer together,
    # mimicking the approach used in paper_plot_All_Together.py.
    fig.subplots_adjust(bottom=0.12, top=0.90, wspace=0.10)
    # ==============================================================================
    # ⬆️⬆️⬆️ END MODIFIED CODE ⬆️⬆️⬆️
    # ==============================================================================
    
    base_out_name = f'Trend_NoReducerJob_Workers={w}'
    fig.savefig(f'{base_out_name}.png', dpi=300)
    fig.savefig(f'{base_out_name}.pdf', format='pdf', bbox_inches='tight')
    plt.close(fig)
    
    print(f"  [✓] Successfully exported {base_out_name}.png & .pdf")

print("\nRendering Combined Scalability Trend Figure (All Workers)...")

# Changed from (14, 7.5) to (16, 6.5) so each subplot is exactly 8x6.5, matching OHIST_new.py
fig_combined, axes_combined = plt.subplots(1, 2, figsize=(16, 6.5)) 

draw_combined_trend_subplot(axes_combined[0], enron_base, title_str='Enron Email', y_label='Time (s)')
draw_combined_trend_subplot(axes_combined[1], yellow_base, title_str='NY Taxi', y_label='')

attach_combined_legend(axes_combined[0])

plt.tight_layout()
# ==============================================================================
# ⬇️⬇️⬇️ MODIFIED CODE: REDUCED WSPACE ⬇️⬇️⬇️
# ==============================================================================
# Optimization: Reduced wspace from 0.15 to 0.10 to pull the subplots closer together,
# mimicking the approach used in paper_plot_All_Together.py.
fig_combined.subplots_adjust(bottom=0.12, top=0.90, wspace=0.10) 
# ==============================================================================
# ⬆️⬆️⬆️ END MODIFIED CODE ⬆️⬆️⬆️
# ==============================================================================

combined_out_name = 'Trend_All_Together_All_Workers'
fig_combined.savefig(f'{combined_out_name}.png', dpi=300)
fig_combined.savefig(f'{combined_out_name}.pdf', format='pdf', bbox_inches='tight')
plt.close(fig_combined)
print(f"  [✓] Successfully exported {combined_out_name}.png & .pdf")

native_data = None
weave_data = None
rya_data = None
del native_data, weave_data, rya_data
print("  [✓] Memory explicitly released for large dataset variables.")
