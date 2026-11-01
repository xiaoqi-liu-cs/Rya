"""Figure 1 and the 2 x 2 Figure 2 of paper_plot_Figures_Sampling_k=n.py, with Figure 2 in two versions that
differ only in the HistCt cell of Enron (Rya and Weave alike):

    HistCt = histogram-k=n   the exact histogram computed by the reducers from (key, 1) pairs routed by the
                             sampled histogram (SAMPLING=true, BETA=0.01, HIST_PADDING=true). Weave's rows in
                             Weave-Sampling.csv carry the job's first name, samplinghistogram.
    HistCt = histogram       the exact histogram over k = n slots (SAMPLING=false, BETA=1): Rya with
                             Sort+Align, Weave with its local histograms padded to ceil(n/w) entries.

Every other cell is the same in both versions: Rya's and Weave's Enron and Pokec cells from
Rya-Sampling-k=n.csv and Weave-Sampling.csv, everything else from the five original CSVs.

New file: paper_plot_Figures_Sampling_k=n.py is executed as it is, once per version, with HIST_JOB set in
memory; its Figure 2 output is then renamed with the version's suffix. Figure 1 (no reducer job) does not
depend on HIST_JOB, so both runs write the same Figure 1 file.

Output (this folder):
    Figure1_NoReducerJob_Enron_vs_NYTaxi_OnlyOpaqueOSORT_Sampling_k=n.png / .pdf
    Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT_Sampling_k=n_HistCt=histogram-k=n.png / .pdf
    Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT_Sampling_k=n_HistCt=histogram.png / .pdf
"""
import os

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, 'paper_plot_Figures_Sampling_k=n.py')
VERSIONS = ['histogram-k=n', 'histogram']          # HIST_JOB of each version
FIG2 = 'Figure2_2x2_NYTaxi_11_5yr_OnlyOpaqueOSORT_Sampling_k=n'   # the name the wrapper writes

for job in VERSIONS:
    print('\n' + '=' * 100 + '\nHistCt = %s\n' % job + '=' * 100)
    src = open(SRC, encoding='utf-8').read()
    old = "HIST_JOB = 'histogram-k=n' "
    assert src.count(old) == 1, 'paper_plot_Figures_Sampling_k=n.py changed: %r' % old
    src = src.replace(old, "HIST_JOB = %r " % job)
    # The wrapper must still write Figure 2 under FIG2 (WEAVE_SAMPLING_CSV set, no _RyaOnly suffix).
    exec(compile(src, SRC, 'exec'), {'__name__': '__main__', '__file__': SRC})
    for ext in ('.png', '.pdf'):
        made = os.path.join(HERE, FIG2 + ext)
        assert os.path.exists(made), 'the wrapper did not write %s' % made
        os.replace(made, os.path.join(HERE, '%s_HistCt=%s%s' % (FIG2, job, ext)))
    print('[OK] renamed to %s_HistCt=%s.png / .pdf' % (FIG2, job))
