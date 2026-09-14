import csv
import re
import numpy as np
import matplotlib.pyplot as plt
import matplotlib.patches as mpatches

# Set clean, standard fonts for academic papers
plt.rcParams.update({'font.size': 14}) 
plt.rcParams['pdf.fonttype'] = 42 
plt.rcParams['ps.fonttype'] = 42

# ==============================================================================
# Global Configuration & Plotting Options
# ==============================================================================
PLOT_DEVIATION = True  

global_x_nodes = [2, 4, 8]
global_x_indices = np.arange(len(global_x_nodes))

# >>>>>>>>>>>>>>>>>>> [RESTORED: ADDED VARIABLE FOR FIGURE 1 BAR WIDTH] >>>>>>>>>>>>>>>>>>>
# Use 0.22 for Figure 1 to match the original _Figure1.py style
fig1_bar_width = 0.22  
# Use 0.25 for Figure 2 to match the tightly spaced matrix style
global_bar_width = 0.25  
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<

colors = ['#1f77b4', '#ff7f0e', '#d62728', '#7f7f7f', '#aec7e8']
bar_edge_color = '#333333' 
bar_line_width = 0.8       
hatch_weave = '//'         
hatch_rya = '.'      

x_labels_map = {
    '': 'NoReducerJob',
    'histogram': 'HistCt',
    'globalsort': 'Sort',
    'median': 'Med',
    'invertedindex': 'InvIdx',
    'pagerank': 'PageRank'
}

native_data = {}
weave_data = {}
rya_data = {}

# ==============================================================================
# STEP 1: Unified Data Loader Function 
# ==============================================================================
def load_data(filename, is_native=False):
    data = {}
    with open(filename, 'r', encoding='utf-8-sig') as f:
        reader = csv.DictReader(f)
        for row in reader:
            inp = row['InputFile']
            rjob = row['ReducerJob']
            rep = row['Repetition'].strip()
            
            try:
                nodes = int(row['NumWorkers'])
            except ValueError:
                continue
                
            if inp not in data:
                data[inp] = {}
            if rjob not in data[inp]:
                data[inp][rjob] = {}
            if nodes not in data[inp][rjob]:
                data[inp][rjob][nodes] = {'raw_totals': [], 'median': None}
                
            tot_time = float(row['Total_Time(s)'] if is_native else row['TOTAL_TIME(s)'])
            
            if rep.lower() != 'median' and rep.lower() != 'average':
                data[inp][rjob][nodes]['raw_totals'].append(tot_time)
                
            elif rep.lower() == 'median':
                if is_native:
                    p_cpu = 0.0
                    r_cpu = float(row['Reducer_CPU(s)']) if rjob != '' else 0.0
                else:
                    p_cpu = float(row['RYA_CPU(s)'] if 'RYA_CPU(s)' in row else row['WEAVE_CPU(s)'])
                    r_cpu = float(row['REDUCER_CPU(s)']) if rjob != '' else 0.0

                gc = float(row['JVM_GC_TIME(s)']) / nodes
                shuf = float(row['SHUFFLE_WRITE_DISK(s)']) / nodes
                oth = max(0.0, tot_time - p_cpu - r_cpu - gc - shuf)
                
                data[inp][rjob][nodes]['median'] = {
                    'PROTOCOL_CPU': p_cpu,
                    'REDUCER_CPU': r_cpu,
                    'GC_PER_WORKER': gc,
                    'SHUFFLE_PER_WORKER': shuf,
                    'OTHER_TIME': oth,
                    'TOTAL_TIME': tot_time
                }
    return data

native_data = load_data('NativeSpark.csv', is_native=True)
weave_data = load_data('Weave.csv', is_native=False)
rya_data = load_data('Rya.csv', is_native=False)

def get_metrics(dataset, inp, rjob, nodes):
    if inp in dataset and rjob in dataset[inp] and nodes in dataset[inp][rjob] and dataset[inp][rjob][nodes]['median']:
        return dataset[inp][rjob][nodes]['median'], dataset[inp][rjob][nodes]['raw_totals']
    return None, []

# ==============================================================================
# STEP 2: Modular Subplot Rendering Functions
# ==============================================================================

# >>>>>>>>>>>>>>>>>>> [RESTORED: draw_single_job_subplot FOR FIGURE 1] >>>>>>>>>>>>>>>>>>>
def draw_single_job_subplot(ax, inp, rjob, title_str='', y_label=''):
    n_p_cpu, n_r_cpu, n_gc, n_shuf, n_oth, n_err = [], [], [], [], [], []
    w_p_cpu, w_r_cpu, w_gc, w_shuf, w_oth, w_err = [], [], [], [], [], []
    r_p_cpu, r_r_cpu, r_gc, r_shuf, r_oth, r_err = [], [], [], [], [], []
    
    target_rjob_native = rjob
    target_rjob_secure = '' if rjob == 'histogram' else rjob
    has_positive_values = False
    
    for n in global_x_nodes:
        # Native Spark
        med, raw = get_metrics(native_data, inp, target_rjob_native, n)
        if med:
            n_p_cpu.append(med['PROTOCOL_CPU']); n_r_cpu.append(med['REDUCER_CPU'])
            n_gc.append(med['GC_PER_WORKER']); n_shuf.append(med['SHUFFLE_PER_WORKER']); n_oth.append(med['OTHER_TIME'])
            n_err.append(np.std(raw) if len(raw) > 1 else 0.0)
            if med['TOTAL_TIME'] > 0: has_positive_values = True
        else:
            n_p_cpu.append(0); n_r_cpu.append(0); n_gc.append(0); n_shuf.append(0); n_oth.append(0); n_err.append(0)
            
        # Weave
        med, raw = get_metrics(weave_data, inp, target_rjob_secure, n)
        if med:
            w_p_cpu.append(med['PROTOCOL_CPU']); w_r_cpu.append(med['REDUCER_CPU'])
            w_gc.append(med['GC_PER_WORKER']); w_shuf.append(med['SHUFFLE_PER_WORKER']); w_oth.append(med['OTHER_TIME'])
            w_err.append(np.std(raw) if len(raw) > 1 else 0.0)
            if med['TOTAL_TIME'] > 0: has_positive_values = True
        else:
            w_p_cpu.append(0); w_r_cpu.append(0); w_gc.append(0); w_shuf.append(0); w_oth.append(0); w_err.append(0)
            
        # Rya
        med, raw = get_metrics(rya_data, inp, target_rjob_secure, n)
        if med:
            r_p_cpu.append(med['PROTOCOL_CPU']); r_r_cpu.append(med['REDUCER_CPU'])
            r_gc.append(med['GC_PER_WORKER']); r_shuf.append(med['SHUFFLE_PER_WORKER']); r_oth.append(med['OTHER_TIME'])
            r_err.append(np.std(raw) if len(raw) > 1 else 0.0)
            if med['TOTAL_TIME'] > 0: has_positive_values = True
        else:
            r_p_cpu.append(0); r_r_cpu.append(0); r_gc.append(0); r_shuf.append(0); r_oth.append(0); r_err.append(0)

    x_native = global_x_indices - fig1_bar_width
    x_weave  = global_x_indices
    x_rya    = global_x_indices + fig1_bar_width
    
    err_kws = dict(ecolor='#222222', lw=1.2, capsize=3, capthick=1.2)
    n_err_args = {'yerr': n_err, 'error_kw': err_kws} if PLOT_DEVIATION else {}
    w_err_args = {'yerr': w_err, 'error_kw': err_kws} if PLOT_DEVIATION else {}
    r_err_args = {'yerr': r_err, 'error_kw': err_kws} if PLOT_DEVIATION else {}

    # Native Spark
    ax.bar(x_native, n_p_cpu, fig1_bar_width, color=colors[0], edgecolor=bar_edge_color, linewidth=bar_line_width)
    bot = np.array(n_p_cpu)
    ax.bar(x_native, n_r_cpu, fig1_bar_width, bottom=bot, color=colors[1], edgecolor=bar_edge_color, linewidth=bar_line_width)
    bot += n_r_cpu
    ax.bar(x_native, n_gc, fig1_bar_width, bottom=bot, color=colors[2], edgecolor=bar_edge_color, linewidth=bar_line_width)
    bot += n_gc
    ax.bar(x_native, n_shuf, fig1_bar_width, bottom=bot, color=colors[3], edgecolor=bar_edge_color, linewidth=bar_line_width)
    bot += n_shuf
    ax.bar(x_native, n_oth, fig1_bar_width, bottom=bot, color=colors[4], edgecolor=bar_edge_color, linewidth=bar_line_width, **n_err_args)

    # Weave
    ax.bar(x_weave, w_p_cpu, fig1_bar_width, color=colors[0], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave)
    bot = np.array(w_p_cpu)
    ax.bar(x_weave, w_r_cpu, fig1_bar_width, bottom=bot, color=colors[1], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave)
    bot += w_r_cpu
    ax.bar(x_weave, w_gc, fig1_bar_width, bottom=bot, color=colors[2], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave)
    bot += w_gc
    ax.bar(x_weave, w_shuf, fig1_bar_width, bottom=bot, color=colors[3], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave)
    bot += w_shuf
    ax.bar(x_weave, w_oth, fig1_bar_width, bottom=bot, color=colors[4], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave, **w_err_args)

    # Rya
    ax.bar(x_rya, r_p_cpu, fig1_bar_width, color=colors[0], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya)
    bot = np.array(r_p_cpu)
    ax.bar(x_rya, r_r_cpu, fig1_bar_width, bottom=bot, color=colors[1], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya)
    bot += r_r_cpu
    ax.bar(x_rya, r_gc, fig1_bar_width, bottom=bot, color=colors[2], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya)
    bot += r_gc
    ax.bar(x_rya, r_shuf, fig1_bar_width, bottom=bot, color=colors[3], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya)
    bot += r_shuf
    ax.bar(x_rya, r_oth, fig1_bar_width, bottom=bot, color=colors[4], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya, **r_err_args)

    if title_str:
        ax.set_title(title_str, fontsize=16, pad=10)
    
    ax.set_xticks(global_x_indices)
    ax.set_xticklabels([f'# Worker={n}' for n in global_x_nodes], fontsize=13)
    
    # >>>>>>>>>>>>>>>>>>> [MODIFIED: REMOVED GLOBAL BOLD TO ALLOW MIXED WEIGHTS] >>>>>>>>>>>>>>>>>>>
    if rjob == 'pagerank' and has_positive_values:
        ax.set_yscale('log')
        if y_label: ax.set_ylabel(y_label + '\n(Log)', fontsize=14)
    else:
        if y_label: ax.set_ylabel(y_label, fontsize=14)
    # <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
        
    ax.grid(True, which='both', axis='y', linestyle='--', alpha=0.5)

    for spine in ax.spines.values():
        spine.set_linewidth(1.2)
        spine.set_edgecolor('#222222')
        
    # >>>>>>>>>>>>>>>>>>> [ADDED: MEMORY OPTIMIZATION] >>>>>>>>>>>>>>>>>>>
    # Release variables to reduce memory pressure
    n_p_cpu = n_r_cpu = n_gc = n_shuf = n_oth = n_err = None
    w_p_cpu = w_r_cpu = w_gc = w_shuf = w_oth = w_err = None
    r_p_cpu = r_r_cpu = r_gc = r_shuf = r_oth = r_err = None
    bot = None
    # <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<

def draw_panel_by_worker(ax, filename, jobs_list, panel_title, target_worker, y_label):
    n_p_cpu, n_r_cpu, n_gc, n_shuf, n_oth, n_err = [], [], [], [], [], []
    w_p_cpu, w_r_cpu, w_gc, w_shuf, w_oth, w_err = [], [], [], [], [], []
    r_p_cpu, r_r_cpu, r_gc, r_shuf, r_oth, r_err = [], [], [], [], [], []
    
    has_positive_values = False
    
    for job in jobs_list:
        target_rjob_native = job
        target_rjob_secure = '' if job == 'histogram' else job
        
        # Native Spark
        med, raw = get_metrics(native_data, filename, target_rjob_native, target_worker)
        if med:
            n_p_cpu.append(med['PROTOCOL_CPU']); n_r_cpu.append(med['REDUCER_CPU'])
            n_gc.append(med['GC_PER_WORKER']); n_shuf.append(med['SHUFFLE_PER_WORKER']); n_oth.append(med['OTHER_TIME'])
            n_err.append(np.std(raw) if len(raw) > 1 else 0.0)
            if med['TOTAL_TIME'] > 0: has_positive_values = True
        else:
            n_p_cpu.append(0); n_r_cpu.append(0); n_gc.append(0); n_shuf.append(0); n_oth.append(0); n_err.append(0)
            
        # Weave
        med, raw = get_metrics(weave_data, filename, target_rjob_secure, target_worker)
        if med:
            w_p_cpu.append(med['PROTOCOL_CPU']); w_r_cpu.append(med['REDUCER_CPU'])
            w_gc.append(med['GC_PER_WORKER']); w_shuf.append(med['SHUFFLE_PER_WORKER']); w_oth.append(med['OTHER_TIME'])
            w_err.append(np.std(raw) if len(raw) > 1 else 0.0)
            if med['TOTAL_TIME'] > 0: has_positive_values = True
        else:
            w_p_cpu.append(0); w_r_cpu.append(0); w_gc.append(0); w_shuf.append(0); w_oth.append(0); w_err.append(0)
            
        # Rya
        med, raw = get_metrics(rya_data, filename, target_rjob_secure, target_worker)
        if med:
            r_p_cpu.append(med['PROTOCOL_CPU']); r_r_cpu.append(med['REDUCER_CPU'])
            r_gc.append(med['GC_PER_WORKER']); r_shuf.append(med['SHUFFLE_PER_WORKER']); r_oth.append(med['OTHER_TIME'])
            r_err.append(np.std(raw) if len(raw) > 1 else 0.0)
            if med['TOTAL_TIME'] > 0: has_positive_values = True
        else:
            r_p_cpu.append(0); r_r_cpu.append(0); r_gc.append(0); r_shuf.append(0); r_oth.append(0); r_err.append(0)

    # Set up X positions for the 3 grouped bars
    x_indices = np.arange(len(jobs_list))
    x_native = x_indices - global_bar_width
    x_weave  = x_indices
    x_rya    = x_indices + global_bar_width
    
    err_kws = dict(ecolor='#222222', lw=1.2, capsize=3, capthick=1.2)
    n_err_args = {'yerr': n_err, 'error_kw': err_kws} if PLOT_DEVIATION else {}
    w_err_args = {'yerr': w_err, 'error_kw': err_kws} if PLOT_DEVIATION else {}
    r_err_args = {'yerr': r_err, 'error_kw': err_kws} if PLOT_DEVIATION else {}

    # Native Spark Bars
    ax.bar(x_native, n_p_cpu, global_bar_width, color=colors[0], edgecolor=bar_edge_color, linewidth=bar_line_width)
    bot = np.array(n_p_cpu)
    ax.bar(x_native, n_r_cpu, global_bar_width, bottom=bot, color=colors[1], edgecolor=bar_edge_color, linewidth=bar_line_width)
    bot += n_r_cpu
    ax.bar(x_native, n_gc, global_bar_width, bottom=bot, color=colors[2], edgecolor=bar_edge_color, linewidth=bar_line_width)
    bot += n_gc
    ax.bar(x_native, n_shuf, global_bar_width, bottom=bot, color=colors[3], edgecolor=bar_edge_color, linewidth=bar_line_width)
    bot += n_shuf
    ax.bar(x_native, n_oth, global_bar_width, bottom=bot, color=colors[4], edgecolor=bar_edge_color, linewidth=bar_line_width, **n_err_args)

    # Weave Bars
    ax.bar(x_weave, w_p_cpu, global_bar_width, color=colors[0], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave)
    bot = np.array(w_p_cpu)
    ax.bar(x_weave, w_r_cpu, global_bar_width, bottom=bot, color=colors[1], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave)
    bot += w_r_cpu
    ax.bar(x_weave, w_gc, global_bar_width, bottom=bot, color=colors[2], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave)
    bot += w_gc
    ax.bar(x_weave, w_shuf, global_bar_width, bottom=bot, color=colors[3], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave)
    bot += w_shuf
    ax.bar(x_weave, w_oth, global_bar_width, bottom=bot, color=colors[4], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave, **w_err_args)

    # Rya Bars
    ax.bar(x_rya, r_p_cpu, global_bar_width, color=colors[0], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya)
    bot = np.array(r_p_cpu)
    ax.bar(x_rya, r_r_cpu, global_bar_width, bottom=bot, color=colors[1], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya)
    bot += r_r_cpu
    ax.bar(x_rya, r_gc, global_bar_width, bottom=bot, color=colors[2], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya)
    bot += r_gc
    ax.bar(x_rya, r_shuf, global_bar_width, bottom=bot, color=colors[3], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya)
    bot += r_shuf
    ax.bar(x_rya, r_oth, global_bar_width, bottom=bot, color=colors[4], edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya, **r_err_args)

    if panel_title:
        ax.set_title(panel_title, fontsize=16, pad=10)
    
    ax.set_xticks(x_indices)
    mapped_labels = [x_labels_map[j] for j in jobs_list]
    ax.set_xticklabels(mapped_labels, fontsize=13)
    
    # >>>>>>>>>>>>>>>>>>> [MODIFIED: DYNAMIC XLIM FOR WHITESPACE PRESERVATION] >>>>>>>>>>>>>>>>>>>
    # To add whitespace to PageRank without changing the bar width, we need to match the xlim span
    # to the new physical width_ratio of 1.2. 
    # Left panels span is 4 (-0.5 to 3.5). PageRank span must be 1.2 (-0.6 to 0.6).
    if len(jobs_list) == 1:
        ax.set_xlim(-0.6, 0.6) 
    else:
        ax.set_xlim(-0.5, len(jobs_list) - 0.5)
    # <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
    
    # >>>>>>>>>>>>>>>>>>> [MODIFIED: REMOVED GLOBAL BOLD TO ALLOW MIXED WEIGHTS] >>>>>>>>>>>>>>>>>>>
    if 'pagerank' in jobs_list and has_positive_values:
        ax.set_yscale('log')
        if y_label: ax.set_ylabel(y_label + '\n(Log)', fontsize=14)
    else:
        if y_label: ax.set_ylabel(y_label, fontsize=14)
    # <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
        
    ax.grid(True, which='both', axis='y', linestyle='--', alpha=0.5)

    for spine in ax.spines.values():
        spine.set_linewidth(1.2)
        spine.set_edgecolor('#222222')
        
    # >>>>>>>>>>>>>>>>>>> [ADDED: MEMORY OPTIMIZATION] >>>>>>>>>>>>>>>>>>>
    # Release variables to reduce memory pressure
    n_p_cpu = n_r_cpu = n_gc = n_shuf = n_oth = n_err = None
    w_p_cpu = w_r_cpu = w_gc = w_shuf = w_oth = w_err = None
    r_p_cpu = r_r_cpu = r_gc = r_shuf = r_oth = r_err = None
    bot = None
    # <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<


# ==============================================================================
# STEP 3: The EXPLICIT Global Legend (Now supports Simplified Mode)
# ==============================================================================
# >>>>>>>>>>>>>>>>>>> [MODIFIED: ADDED SIMPLIFIED LEGEND LOGIC] >>>>>>>>>>>>>>>>>>>
def attach_global_legend(fig, y_offset=0.02, simplified=False):
    # Base Components
    p1 = mpatches.Patch(facecolor=colors[0], edgecolor=bar_edge_color, linewidth=bar_line_width, label='Protocol CPU')
    p2 = mpatches.Patch(facecolor=colors[1], edgecolor=bar_edge_color, linewidth=bar_line_width, label='Reducer Job CPU')
    p3 = mpatches.Patch(facecolor=colors[2], edgecolor=bar_edge_color, linewidth=bar_line_width, label='GC Time (Avg/Worker)')
    p4 = mpatches.Patch(facecolor=colors[3], edgecolor=bar_edge_color, linewidth=bar_line_width, label='Shuffle I/O (Avg/Worker)')
    p5 = mpatches.Patch(facecolor=colors[4], edgecolor=bar_edge_color, linewidth=bar_line_width, label='Network Comm')
    
    legend_bg = '#e6e6e6'
    
    if simplified:
        # Simplified Legend for narrow figures (e.g., PageRank)
        # Row 1: Protocol CPU, Reducer CPU, Network
        # Row 2: NativeSpark, Weave, Rya (Removed long descriptions)
        p6 = mpatches.Patch(facecolor=legend_bg, edgecolor=bar_edge_color, linewidth=bar_line_width, label='NativeSpark')
        p7 = mpatches.Patch(facecolor=legend_bg, edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave, label='Weave')
        p8 = mpatches.Patch(facecolor=legend_bg, edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya, label='Rya')
        
        legend_handles = [p1, p2, p5, p6, p7, p8]
        cols = 3
    else:
        # Full Legend for wide figures
        p6 = mpatches.Patch(facecolor=legend_bg, edgecolor=bar_edge_color, linewidth=bar_line_width, label='NativeSpark (Baseline)')
        p7 = mpatches.Patch(facecolor=legend_bg, edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_weave, label='Weave (Comm-Oblivious)')
        p8 = mpatches.Patch(facecolor=legend_bg, edgecolor=bar_edge_color, linewidth=bar_line_width, hatch=hatch_rya, label='Rya (Doubly-Oblivious)')
        
        legend_handles = [p1, p2, p3, p4, p5, p6, p7, p8]
        cols = 4
    
    fig.legend(handles=legend_handles, loc='lower center', bbox_to_anchor=(0.5, y_offset), 
               ncol=cols, fontsize=14, frameon=False, handlelength=3.0, handleheight=1.5)
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<

# Target Specific Real Input Files
file_enron = "Enron_Exploded_Rya_Input_2^26.csv"
file_yellow = "yellow_tripdata_20212022_Rya_Input_2^25.csv"
file_pokec = "pokec-relations_Rya_Input_2^24.csv"

# ==============================================================================
# FIGURE 1: NoReducerJob for Enron & NY Taxi (1x2)
# ==============================================================================
# >>>>>>>>>>>>>>>>>>> [RESTORED: FIGURE 1 PLOT GENERATION] >>>>>>>>>>>>>>>>>>>
print("\nRendering Figure 1: NoReducerJob side-by-side comparative views...")
fig1, axes1 = plt.subplots(1, 2, figsize=(14, 5.5))

# >>>>>>>>>>>>>>>>>>> [MODIFIED: MIXED FONT WEIGHT FOR Y-LABEL] >>>>>>>>>>>>>>>>>>>
draw_single_job_subplot(axes1[0], file_enron, '', 'Enron Email', y_label=r'$\mathbf{MapReduce\ Shuffle}$' + '\nTime (s)')
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
draw_single_job_subplot(axes1[1], file_yellow, '', 'NY Taxi', y_label='')

# >>>>>>>>>>>>>>>>>>> [MODIFIED: PULLED LEGEND CLOSER BY DECREASING BOTTOM MARGIN] >>>>>>>>>>>>>>>>>>>
attach_global_legend(fig1, y_offset=0.01, simplified=False)
plt.tight_layout()
fig1.subplots_adjust(bottom=0.22, top=0.93, wspace=0.10)
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
fig1.savefig('Figure1_NoReducerJob_Enron_vs_NYTaxi.png', dpi=300)
fig1.savefig('Figure1_NoReducerJob_Enron_vs_NYTaxi.pdf', format='pdf', bbox_inches='tight')

# Release variables after saving figure to free JVM memory
fig1.clf()
plt.close(fig1)
fig1 = None
axes1 = None
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<

# ==============================================================================
# FIGURE 2 [MERGED]: 3x3 Mega-Matrix Framework (All ReducerJobs Combined)
# ==============================================================================
print("\nRendering Figure 2: Merged 3x3 Matrix (Rows=Workers, Cols=Datasets)...")

# >>>>>>>>>>>>>>>>>>> [MODIFIED: RESTORED WIDTH RATIO TO 1.2 FOR WHITESPACE] >>>>>>>>>>>>>>>>>>>
# To add whitespace to the PageRank column while keeping bar width fixed, 
# we increase its physical width ratio to 1.2 and match this span in its xlim setting.
fig2, axes2 = plt.subplots(3, 3, figsize=(18, 13), gridspec_kw={'width_ratios': [4, 4, 1.15]})
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<

main_jobs = ['histogram', 'globalsort', 'median', 'invertedindex']
pagerank_job = ['pagerank']

for row_idx, w in enumerate(global_x_nodes):
    title_enron  = 'Enron Email' if row_idx == 0 else ''
    title_yellow = 'NY Taxi' if row_idx == 0 else ''
    title_pokec  = 'Pokec Social Net.' if row_idx == 0 else ''
    
    # >>>>>>>>>>>>>>>>>>> [MODIFIED: MIXED FONT WEIGHT FOR Y-LABEL] >>>>>>>>>>>>>>>>>>>
    y_label_str = r'$\mathbf{\#\ Worker=' + str(w) + '}$' + '\nTime (s)'
    # <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<
    
    draw_panel_by_worker(axes2[row_idx, 0], file_enron, main_jobs, title_enron, w, y_label=y_label_str)
    draw_panel_by_worker(axes2[row_idx, 1], file_yellow, main_jobs, title_yellow, w, y_label='')
    draw_panel_by_worker(axes2[row_idx, 2], file_pokec, pagerank_job, title_pokec, w, y_label='')

attach_global_legend(fig2, y_offset=0.01, simplified=False)

# wspace 从 0.15 减小到 0.08，hspace 从 0.25 减小到 0.12
plt.tight_layout()
fig2.subplots_adjust(bottom=0.1, top=0.96, wspace=0.12, hspace=0.12)

fig2.savefig('Figure2_Combined_All_ReducerJobs.png', dpi=300)
fig2.savefig('Figure2_Combined_All_ReducerJobs.pdf', format='pdf', bbox_inches='tight')

# >>>>>>>>>>>>>>>>>>> [RESTORED: MEMORY MANAGEMENT FOR FIGURE 2] >>>>>>>>>>>>>>>>>>>
# Release variables after saving figure
fig2.clf()
plt.close(fig2)
fig2 = None
axes2 = None
# <<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<

print("\nFinished! Figure 1 is restored and Figure 2 is tightly spaced.")
