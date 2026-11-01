#!/usr/bin/env bash

# ==============================================================================
# Rya re-run with the original OALLOC (Alg. 5: dummies keyed by LastKey, OSORT of reals and dummies), OALLOC_SECURITY="lambda" (LAMBDA = 20) and
# BITONIC_VERSION="recursive" -- cross-node, Rya only, several groups of experiments in a row.
# A copy of run_4Arms_All_Together_Clusters_Loops.sh; only the groups differ (EXPERIMENTS<g>="Rya"):
#   Groups 1-4  E2E jobs: Enron, NY Taxi - 1.5 year, Pokec, NY Taxi - 11.5 year (32 workers only)
#   Groups 5-6  E2E trends: shuffle only, 32 workers, Enron 2^20 - 2^26 and NY Taxi 2^20 - 2^29 (without 2^27);
#               the remaining points come from the shuffle-only runs of groups 1, 2 and 4 at 32 workers:
#               Enron 2^27 (group 1), NY Taxi 2^27 (group 2), NY Taxi 2^30 (group 4).
#   driver on the master, NUM_WORKERS executors (= weavers = reducers) on the workers
#
# Run on the master, with the Spark cluster already started ($SPARK_HOME/sbin/start-all.sh):
#     ./run_4Arms_Rya_Only.sh --print-plan        # check the six groups, contacts nothing
#     ./run_4Arms_Rya_Only.sh                     # all six groups
#     GROUP_IDS="5 6" ./run_4Arms_Rya_Only.sh     # only the two trends
# Timings: result_plot/Rya.csv (an older result_plot/*.csv is moved to result_plot/archive/<time>/ first).
# ==============================================================================

# =============== [CONFIGURATION SECTION] ================
# -------------- [Configure Execution Mode] --------------
# Execution Mode Selection: "native" (no gramine), "direct" (gramine-direct), or "sgx" (gramine-sgx)
# Applies to the driver on the master AND to every executor on the workers.
EXEC_MODE="sgx"

# --------------------- [re-build?] ----------------------
# Only rebuild java .jar on the master. It is copied to every node either way,
# and the driver manifest is only re-signed when its template changes.
export RE_BUILD="true"
# --------------------------------------------------------

# ------------------ [Configure Input & Jobs Groups] -------------------
# Every node reads its input from its own disk, so the files are copied from the master
# to the same path on every worker before the run (skipped when already identical).
# Must be under /opt/rya for direct/sgx: the only data path the enclaves mount.
export INPUT_DIRECTORY="/opt/rya/data/"

# Groups run in this order, each in its own driver JVM (in sgx: its own 128G driver enclave, ~7 min).
# The jobs of one group run one after another in that driver, each with a new SparkContext (new
# executor enclaves, ~2.5 min) and all in the group's log.txt. A job that aborts ends its group, so the
# jobs most likely to succeed come first.
# Run a subset without editing this file:  GROUP_IDS="5 6" ./run_4Arms_Rya_Only.sh
GROUP_IDS="${GROUP_IDS:-1 2 3 4 5 6}"

# A crashed group is retried until it has run MAX_RETRIES times in total.
export MAX_RETRIES="3"

# --- Group 1 Configuration ---
# E2E Jobs, Enron (2^27): shuffle-only, histogram-k=n, global sort, global median, inverted index; no per-key median.
# k unknown (k = n): every job uses the sampled histogram (histogram-k=n always samples), so OHIST_METHOD1 is unused.
export INPUT_FILES1="Enron_Exploded_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES1="Word"
export REDUCER_JOBS1=",histogram-k=n,globalsort,globalmedian,invertedindex"
export OHIST_METHOD1=""                      # Not used: SAMPLING1="true" and no "histogram" job (histogram-k=n samples)
export NUM_UNIQUE_KEYS1="=n"                 # k for OHIST / Sort+Align; see NUM_UNIQUE_KEYS below
export SAMPLING1="true"                      # k unknown (k = n): sampled histogram; see SAMPLING below
export HIST_PADDING1="true"                  # Only with SAMPLING1="true"; see HIST_PADDING below
export SAMPLING_METHOD1="ohist_without_oalign" # Only with SAMPLING1="true"; see SAMPLING_METHOD below
export VALUE_COLUMN_INDEX1="1"               # [Fallback to prevent NullPointer/Parse errors]
export BITONIC_VERSION1="recursive"          # see BITONIC_VERSION below
export OALLOC_SECURITY1="lambda"             # see OALLOC_SECURITY in [Configure Rya]
export LAMBDA1="20"                          # with OALLOC_SECURITY1="lambda"; see LAMBDA in [Configure Rya]
export NUM_WORKERS1="8,16,32"
export EXPERIMENTS1="Rya"

# --- Group 2 Configuration ---
# E2E Jobs, NY Taxi - 1.5 year (2^27): shuffle-only, histogram, global sort, inverted index, per-key median;
# no global median.
export INPUT_FILES2="yellow_tripdata_20152026_Rya_Input_2^27.csv"
export KEY_COLUMN_NAMES2="pulocationid"
export REDUCER_JOBS2=",histogram,globalsort,invertedindex,perkeymedian"
export OHIST_METHOD2="OHIST"                 # For k <= 2^14, NY Taxi-k = 264
export NUM_UNIQUE_KEYS2="auto"               # k for OHIST / Sort+Align; see NUM_UNIQUE_KEYS below
export SAMPLING2="false"                     # k known and small: exact histogram; see SAMPLING below
export HIST_PADDING2="false"                 # Only with SAMPLING2="true"; see HIST_PADDING below
export SAMPLING_METHOD2=""                   # Only with SAMPLING2="true"; see SAMPLING_METHOD below
export VALUE_COLUMN_INDEX2="16"              # Only for REDUCER_JOB="perkeymedian", NY Taxi: 16 -> total_amount
export BITONIC_VERSION2="recursive"          # see BITONIC_VERSION below
export OALLOC_SECURITY2="lambda"             # see OALLOC_SECURITY in [Configure Rya]
export LAMBDA2="20"                          # with OALLOC_SECURITY2="lambda"; see LAMBDA in [Configure Rya]
export NUM_WORKERS2="8,16,32"
export EXPERIMENTS2="Rya"

# --- Group 3 Configuration ---
# E2E Jobs, Pokec PageRank; source_node is the shuffle key.
export INPUT_FILES3="pokec-relations_Rya_Input.csv"
export KEY_COLUMN_NAMES3="source_node"
export REDUCER_JOBS3="pagerank"
export OHIST_METHOD3=""                      # Not used: SAMPLING3="true" (SAMPLING_METHOD3 builds every histogram)
export NUM_UNIQUE_KEYS3="=n"                 # k for OHIST / Sort+Align; see NUM_UNIQUE_KEYS below
export SAMPLING3="true"                      # k unknown (k = n): sampled histogram; see SAMPLING below
export HIST_PADDING3="true"                  # Only with SAMPLING3="true"; see HIST_PADDING below
export SAMPLING_METHOD3="ohist_without_oalign" # Only with SAMPLING3="true"; see SAMPLING_METHOD below
export VALUE_COLUMN_INDEX3="1"               # [Fallback to prevent NullPointer/Parse errors]
export BITONIC_VERSION3="recursive"          # see BITONIC_VERSION below
export OALLOC_SECURITY3="lambda"             # see OALLOC_SECURITY in [Configure Rya]
export LAMBDA3="20"                          # with OALLOC_SECURITY3="lambda"; see LAMBDA in [Configure Rya]
export NUM_WORKERS3="8,16,32"
export EXPERIMENTS3="Rya"

# --- Group 4 Configuration ---
# E2E Jobs, NY Taxi - 11.5 year (2^30), 32 workers only: the jobs of group 2.
export INPUT_FILES4="yellow_tripdata_20112026_Rya_Input_2^30.csv"
export KEY_COLUMN_NAMES4="pulocationid"
export REDUCER_JOBS4=",histogram,globalsort,invertedindex,perkeymedian"
export OHIST_METHOD4="OHIST"                 # For k <= 2^14, NY Taxi-k = 264
export NUM_UNIQUE_KEYS4="auto"               # k for OHIST / Sort+Align; see NUM_UNIQUE_KEYS below
export SAMPLING4="false"                     # k known and small: exact histogram; see SAMPLING below
export HIST_PADDING4="false"                 # Only with SAMPLING4="true"; see HIST_PADDING below
export SAMPLING_METHOD4=""                   # Only with SAMPLING4="true"; see SAMPLING_METHOD below
export VALUE_COLUMN_INDEX4="16"              # Only for REDUCER_JOB="perkeymedian", NY Taxi: 16 -> total_amount
export BITONIC_VERSION4="recursive"          # see BITONIC_VERSION below
export OALLOC_SECURITY4="lambda"             # see OALLOC_SECURITY in [Configure Rya]
export LAMBDA4="20"                          # with OALLOC_SECURITY4="lambda"; see LAMBDA in [Configure Rya]
export NUM_WORKERS4="32"
export EXPERIMENTS4="Rya"

# --- Group 5 Configuration ---
# E2E Trend, Enron 2^20 - 2^26: shuffle only, 32 workers (2^27: group 1's shuffle-only run at 32 workers).
export INPUT_FILES5="Enron_Exploded_Rya_Input_2^20.csv,Enron_Exploded_Rya_Input_2^21.csv,Enron_Exploded_Rya_Input_2^22.csv,Enron_Exploded_Rya_Input_2^23.csv,Enron_Exploded_Rya_Input_2^24.csv,Enron_Exploded_Rya_Input_2^25.csv,Enron_Exploded_Rya_Input_2^26.csv"
export KEY_COLUMN_NAMES5="Word,Word,Word,Word,Word,Word,Word"
export REDUCER_JOBS5=""                      # "" = shuffle only
export OHIST_METHOD5=""                      # Not used: SAMPLING5="true" (SAMPLING_METHOD5 builds every histogram)
export NUM_UNIQUE_KEYS5="=n"                 # k = n of every file; see NUM_UNIQUE_KEYS below
export SAMPLING5="true"                      # k unknown (k = n): sampled histogram; see SAMPLING below
export HIST_PADDING5="true"                  # Only with SAMPLING5="true"; see HIST_PADDING below
export SAMPLING_METHOD5="ohist_without_oalign" # Only with SAMPLING5="true"; see SAMPLING_METHOD below
export VALUE_COLUMN_INDEX5="1"               # [Fallback to prevent NullPointer/Parse errors]
export BITONIC_VERSION5="recursive"          # see BITONIC_VERSION below
export OALLOC_SECURITY5="lambda"             # see OALLOC_SECURITY in [Configure Rya]
export LAMBDA5="20"                          # with OALLOC_SECURITY5="lambda"; see LAMBDA in [Configure Rya]
export NUM_WORKERS5="32"
export EXPERIMENTS5="Rya"

# --- Group 6 Configuration ---
# E2E Trend, NY Taxi 2^20 - 2^29 without 2^27: shuffle only, 32 workers. 2^27 is NY Taxi - 1.5 year, whose
# shuffle-only run at 32 workers group 2 already makes (add yellow_tripdata_20152026_Rya_Input_2^27.csv here to
# measure it again); 2^30 is NY Taxi - 11.5 year (group 4).
export INPUT_FILES6="yellow_tripdata_20152026_Rya_Input_2^20.csv,yellow_tripdata_20152026_Rya_Input_2^21.csv,yellow_tripdata_20152026_Rya_Input_2^22.csv,yellow_tripdata_20152026_Rya_Input_2^23.csv,yellow_tripdata_20152026_Rya_Input_2^24.csv,yellow_tripdata_20152026_Rya_Input_2^25.csv,yellow_tripdata_20152026_Rya_Input_2^26.csv,yellow_tripdata_20152026_Rya_Input_2^28.csv,yellow_tripdata_20152026_Rya_Input_2^29.csv"
export KEY_COLUMN_NAMES6="pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid,pulocationid"
export REDUCER_JOBS6=""                      # "" = shuffle only
export OHIST_METHOD6="OHIST"                 # For k <= 2^14, NY Taxi-k = 264
export NUM_UNIQUE_KEYS6="auto"               # k for OHIST / Sort+Align; see NUM_UNIQUE_KEYS below
export SAMPLING6="false"                     # k known and small: exact histogram; see SAMPLING below
export HIST_PADDING6="false"                 # Only with SAMPLING6="true"; see HIST_PADDING below
export SAMPLING_METHOD6=""                   # Only with SAMPLING6="true"; see SAMPLING_METHOD below
export VALUE_COLUMN_INDEX6="1"               # [Fallback to prevent NullPointer/Parse errors]
export BITONIC_VERSION6="recursive"          # see BITONIC_VERSION below
export OALLOC_SECURITY6="lambda"             # see OALLOC_SECURITY in [Configure Rya]
export LAMBDA6="20"                          # with OALLOC_SECURITY6="lambda"; see LAMBDA in [Configure Rya]
export NUM_WORKERS6="32"
export EXPERIMENTS6="Rya"
# ----------------------------------------------------------------------

# ---------------- [Configure Algorithms] ----------------
# Shared settings
# OSORT_ALGO: "bitonic", "bucket", or "bucket_strict".
export OSORT_ALGO="bitonic"
# BITONIC_VERSION is selected per group above (BITONIC_VERSION<g>; Rya only, only with OSORT_ALGO="bitonic"):
#   "recursive"  (default) bitonic sort on arbitrary sizes, no padding to a power of two.
#   "padded"     pad every sort to the next power of two
# With SAMPLING="true" the two sorts of the sampled histogram (the sample, |L~_y| keys, and the merged
# sum_y |L~_y| entries; their sizes are not powers of two) always use "recursive"; BITONIC_VERSION sets every
# other sort.
# Cache-blocking budget for ONE bitonic block, in KB (0 disables).
# The three bitonic sorts carry different payload sizes and strides:
#   BitonicSort 4 B/element; KeyCounterPair 8 B; Record about 12 B.
# 256 KB was recommended for the SGX server's 1.25 MiB/core L2 cache.
export BITONIC_BLOCK_KB="256"

# OCOMPACT_ALGO: "orcompact" or "tight"; orcompact was measured faster.
export OCOMPACT_ALGO="orcompact"
# OSHUFFLE_ALGO: "orshuffle" or "bitonic"; orshuffle was measured faster.
export OSHUFFLE_ALGO="orshuffle"

# OHIST_METHOD is selected per group above:
#   "OHIST"      two sorts per batch plus a butterfly; cost grows with k.
#   "Sort+Align" one whole-partition sort followed by OALIGN; independent of k.
# The original Rya launcher recommends OHIST for k <= 2^14.
# Used only for the exact k-slot histogram (SAMPLING<g>="false", and the histogram job); "" when
# SAMPLING_METHOD<g> builds every histogram of the group (see SAMPLING_METHOD below).
# --------------------------------------------------------

# --------------- [Configure k is unknown] ---------------
# NUM_UNIQUE_KEYS is selected per group above (NUM_UNIQUE_KEYS<g>): the public bound k on the number of
# distinct keys; OHIST and Sort+Align build a histogram of length k.
#   "auto"   scan the input once and use its exact number of distinct keys (the previous behaviour)
#   "=n"     k = n, the number of input records; no scan, valid for every input
#   "=n/8"   k = ceil(n/8), any divisor works; no scan
#   "16384"  k = this number; no scan
# Keys lie in [0, k), so a declared k must be at least the number of distinct keys, otherwise the histogram is wrong.
# One value applies to every input file of the group; a comma-separated list gives one value per file.
# SAMPLING, SAMPLING_METHOD and HIST_PADDING are selected per group above (SAMPLING<g>, SAMPLING_METHOD<g>,
# HIST_PADDING<g>).
# SAMPLING and HIST_PADDING are ONLY for inputs whose number of keys k is NOT known, i.e. the runs
# that set k = n (Rya: NUM_UNIQUE_KEYS="=n"), here Enron and Pokec. With a small k that is known
# (NY Taxi: 265 keys) keep both "false": the histogram is already small and exact.
# SAMPLING="true": each weaver keeps each of its pairs with probability BETA and builds a small local histogram
#                  by SAMPLING_METHOD (below); the weavers exchange these, OSORT + count them into one
#                  global sampled histogram, run Next-Fit on it (a key between two sampled keys stays
#                  on the current reducer, so the key order holds for globalsort); every reducer still
#                  receives the same public number of pairs (OALLOC_SECURITY in [Configure Rya]).
# SAMPLING="false": OHIST / Sort+Align over the k slots (the version used so far); BETA unused.
# REDUCER_JOBS="histogram" always runs with BETA = 1 (SAMPLING is ignored for it).
# SAMPLING_METHOD (only with SAMPLING="true"): how each weaver builds its local sampled histogram.
#   "ohist_without_oalign"  (default) OHIST's steps 1-8 on the sample (OLABEL + OBINSUM) without OALIGN (paper Sec. 5.4).
#   "sort+count"            OSORT the sample, then one scan counts every run of equal keys (faster on its own, the
#                           same E2E: the global OSORT that follows costs ~10x the local step).
# Both sort the sample with the recursive bitonic sort and give the same |L~_y| entries, so the global histogram
# (OSORT + count of all weavers' entries) and everything after it are the same for both.
# Only the method a group uses is set: SAMPLING<g>="true" -> OHIST_METHOD<g>="" (unless the group runs the
# "histogram" job, which always builds the exact k-slot histogram with OHIST_METHOD<g>), SAMPLING<g>="false" ->
# SAMPLING_METHOD<g>="". At least one of the two must be set (checked below; RyaJobs checks every job).
# HIST_PADDING="true": every local sampled histogram is sent with one entry per sampled pair (|L~_y|
#                  entries); "false": only its real entries are sent. Used only with SAMPLING="true".
# Rya and Weave read SAMPLING, HIST_PADDING, BETA and GLOBAL_SEED (the same values for both arms);
# Opaque and NativeSpark do not. Rya keeps each pair with probability BETA (Rya paper Sec. 5.4), Weave keeps
# exactly ceil(BETA * n_w) pairs (Weave paper Sec. 3.4). Also: with SAMPLING="false" and HIST_PADDING="true"
# Weave pads its exact local histogram to n/w entries, while Rya ignores HIST_PADDING; keep both "false" or
# both "true".
export BETA="0.01"        # sampling rate, used only when SAMPLING<g>="true" (Weave paper: 1%)
export GLOBAL_SEED="42"   # PRG seed of the sampling, GLOBAL_SEED ^ weaver (Rya and Weave)
# --------------------------------------------------------

# ------------------- [Configure Rya] --------------------
# numUniqueKeys makes the OHIST batch size depend on the input's key count.
export BATCH_SIZE="numUniqueKeys"
export ALPHA="2"                           # Dummy factor for OALLOC
# OALLOC_SECURITY and LAMBDA are selected per group above (OALLOC_SECURITY<g>, LAMBDA<g>; Rya only).
# OALLOC_SECURITY (Step 3, OALLOC):
#   "lambda"  (default) the paper's padding (Thm. 5.4): Next-Fit fills up to n_r, every weaver sends
#             C(lambda) = ceil(n_r/w + sqrt(4*lambda*n_r/w) + 2*lambda) pairs to every reducer. With SAMPLING="true"
#             (Thm. 5.6; eps from a Chernoff bound over all key ranges) the next-fit capacity becomes n_r + eps, so
#             that each reducer receives at most n_r~ = n_r + 2*eps real pairs, and C(lambda) is computed with n_r~.
#   "off"     the per-pair quotas split n_r exactly; Next-Fit keeps a 6-sigma reserve inside n_r.
# LAMBDA: statistical security parameter of OALLOC_SECURITY="lambda" (failure probability 2^-LAMBDA).
#   n = 2^30, r = w = 32, alpha = 2: 20 -> +0.62% pairs over alpha*n, 40 -> +0.88%.
# --------------------------------------------------------

# ----------------- [Configure PageRank] -----------------
# PageRank iteration count is shared by every selected arm.
export PR_ITER="10"
# --------------------------------------------------------

# ------------------ [Configure Opaque] ------------------
# Size of Opaque's oblivious memory in records. IntraSort uses half of this
# as its local sort block size; OsortWhole sorts the whole local column.
export OM_SIZE_RECORDS="524288"
# Opaque's two sort variants are selected by the EXPERIMENTS group entries:
# Opaque-IntraSort and Opaque-OsortWhole. Main sets the matching Opaque
# driver/executor sort property immediately before invoking that arm.
# --------------------------------------------------------

# ------------ [Configure Reducer-side Job] --------------
# REDUCER_JOBS may contain an initial empty entry (shuffle-only), histogram,
# globalsort, globalmedian, invertedindex, perkeymedian, pagerank, or histogram-k=n.
# "histogram-k=n" = an optimized version of histogram when k=n (Can not sample in this case;
# "samplinghistogram", its earlier name, is still accepted);
# only Rya and Weave have it, so Main drops it from the other arms' REDUCER_JOBS.
# Opaque does not support invertedindex/perkeymedian. Enron omits perkeymedian;
# NY Taxi omits globalmedian. Those combinations are rejected by validate_groups.
# Inverted index reads the document ID from this zero-based input column.
export DOC_ID_COLUMN_INDEX="1"
# VALUE_COLUMN_INDEX is selected per group; only perkeymedian reads it.
# NY Taxi's column 16 (total_amount) is numeric. Enron perkeymedian is omitted.
export VALUE_STRING="false"
export VALUE_STRING_WIDTH="0"
# --------------------------------------------------------

# ------------------ [Other Configure] -------------------
# In SGX, optionally verify the actual enclave mode on all executors.
export VERIFY_ENCLAVES="false"
# Compression would expose size differences before encryption; keep it off
# for the cross-arm comparison.
export SPARK_COMPRESSION="false"
# Avoid caching intermediate data for the timing comparison.
export STORE_IN_CACHE="false"
export CHECK_CORRECTNESS="false"
export SAVE_RESULT="false"                   # Reducer_Results only; timing CSVs are still saved

# REPETITIONS is the total count. The first repetition is a warm-up:
#   4 -> 1 warm-up + 3 measured, median of 3 (current setting)
#   2 -> 1 warm-up + 1 measured; 1 -> one measured run without a warm-up.
# Each repetition creates a SparkContext and, in SGX mode, executor enclaves.
export REPETITIONS="4"
# Give memory time to be released between repetitions (milliseconds).
export SLEEPING_TIME="3000"
# --------------------------------------------------------

# ------------------ [Configure Memory] ------------------
# These settings have the same meaning as in the single-arm cluster launchers.
# Spark's default memory.fraction=0.6 reserves most of the heap for its pools;
# setting the fraction to 0.1 leaves more room for algorithm arrays.
# Keep MANUALLY_SET_SPARK_MEMORY=false to use Spark's configured defaults;
# enable the override only when a run encounters an OutOfMemoryError.
# The cluster setup supplies 96 GB driver and 25 GB executor heaps, with
# 128 GB driver and 32 GB executor enclaves in SGX mode.
export MANUALLY_SET_SPARK_MEMORY="false"
export SPARK_MEMORY_FRACTION="0.1"
export SPARK_MEMORY_STORAGE_FRACTION="0.5"
# Set true to collect per-repetition executor memory breakdowns.
export MEMORY_MONITOR="false"
# --------------------------------------------------------

# Resolve a group-specific setting such as INPUT_FILES3 or EXPERIMENTS5.
# Keeping this helper also makes --print-plan safe without sourcing cluster commands.
group_value() {
    local variable="$1$2"
    printf '%s' "${!variable}"
}

# Reject unsupported job/arm combinations before copying files or starting SGX.
validate_groups() {
    local g files keys jobs workers arms job arm
    for g in $GROUP_IDS; do
        [[ "$g" =~ ^[1-6]$ ]] || { echo "Invalid GROUP_IDS entry: $g" >&2; return 1; }
        files="$(group_value INPUT_FILES "$g")"
        keys="$(group_value KEY_COLUMN_NAMES "$g")"
        jobs="$(group_value REDUCER_JOBS "$g")"
        workers="$(group_value NUM_WORKERS "$g")"
        arms="$(group_value EXPERIMENTS "$g")"
        [[ -n "$files" && -n "$keys" && -n "$workers" && -n "$arms" ]] \
            || { echo "Incomplete configuration for group $g" >&2; return 1; }
        [[ "$workers" =~ ^[0-9]+(,[0-9]+)*$ ]] \
            || { echo "Invalid NUM_WORKERS$g: $workers" >&2; return 1; }
        [[ "$(group_value SAMPLING "$g")" =~ ^(true|false)$ && "$(group_value HIST_PADDING "$g")" =~ ^(true|false)$ ]] \
            || { echo "SAMPLING$g and HIST_PADDING$g must be true or false" >&2; return 1; }
        # Rya's per-group algorithm settings.
        [[ "$(group_value BITONIC_VERSION "$g")" =~ ^(recursive|padded)$ ]] \
            || { echo "BITONIC_VERSION$g must be recursive or padded" >&2; return 1; }
        [[ "$(group_value OALLOC_SECURITY "$g")" =~ ^(lambda|off)$ ]] \
            || { echo "OALLOC_SECURITY$g must be lambda or off" >&2; return 1; }
        [[ "$(group_value LAMBDA "$g")" =~ ^[0-9]+([.][0-9]+)?$ ]] \
            || { echo "Invalid LAMBDA$g: $(group_value LAMBDA "$g")" >&2; return 1; }
        # OHIST_METHOD<g> builds the exact k-slot histogram, SAMPLING_METHOD<g> the sampled one: at least one must be
        # set. (RyaJobs then checks, for every REDUCER_JOB, that the one that job uses is set.)
        [[ -n "$(group_value OHIST_METHOD "$g")" || -n "$(group_value SAMPLING_METHOD "$g")" ]] \
            || { echo "OHIST_METHOD$g and SAMPLING_METHOD$g are both empty: set at least one of them" >&2; return 1; }
        IFS=',' read -r -a arm_array <<< "$arms"
        for arm in "${arm_array[@]}"; do
            case "$arm" in Weave|Rya|Opaque-IntraSort|Opaque-OsortWhole|NativeSpark) ;;
                *) echo "Unknown arm in group $g: $arm" >&2; return 1;; esac
        done
        IFS=',' read -r -a job_array <<< "$jobs"
        for job in "${job_array[@]}"; do
            case "$job" in ''|histogram|globalsort|globalmedian|perkeymedian|invertedindex|pagerank|histogram-k=n|samplinghistogram) ;;
                *) echo "Unknown reducer job in group $g: $job" >&2; return 1;; esac
        done
        if [[ "$files" == Enron_* && ",$jobs," == *,perkeymedian,* ]]; then
            echo "Enron perkeymedian is excluded from this comparison (group $g)." >&2; return 1
        fi
        if [[ "$files" == yellow_tripdata_* && ",$jobs," == *,globalmedian,* ]]; then
            echo "NY Taxi globalmedian is excluded from this comparison (group $g)." >&2; return 1
        fi
        if [[ ",$arms," == *,Opaque-* && ",$jobs," == *,invertedindex,* ]]; then
            echo "Opaque cannot run invertedindex (group $g)." >&2; return 1
        fi
        if [[ ",$arms," == *,Opaque-* && ",$jobs," == *,perkeymedian,* ]]; then
            echo "Opaque cannot run perkeymedian (group $g)." >&2; return 1
        fi
    done
}

validate_groups || exit 2
[[ "$MAX_RETRIES" =~ ^[1-9][0-9]*$ ]] || { echo "MAX_RETRIES must be positive" >&2; exit 2; }

# Inspect all six group settings without contacting the cluster or changing files.
if [[ "${1:-}" == "--print-plan" ]]; then
    for g in $GROUP_IDS; do
        printf 'Group %s | %s | key=%s | jobs=%s | workers=%s | arms=%s | OHIST=%s | k=%s | sampling=%s | samplingMethod=%s | histPadding=%s | valueColumn=%s | bitonic=%s | security=%s | lambda=%s\n' \
            "$g" "$(group_value INPUT_FILES "$g")" "$(group_value KEY_COLUMN_NAMES "$g")" \
            "$(group_value REDUCER_JOBS "$g")" "$(group_value NUM_WORKERS "$g")" \
            "$(group_value EXPERIMENTS "$g")" "$(group_value OHIST_METHOD "$g")" "$(group_value NUM_UNIQUE_KEYS "$g")" \
            "$(group_value SAMPLING "$g")" "$(group_value SAMPLING_METHOD "$g")" "$(group_value HIST_PADDING "$g")" \
            "$(group_value VALUE_COLUMN_INDEX "$g")" "$(group_value BITONIC_VERSION "$g")" \
            "$(group_value OALLOC_SECURITY "$g")" "$(group_value LAMBDA "$g")"
    done
    exit 0
fi
[[ $# -eq 0 ]] || { echo "Usage: $0 [--print-plan]" >&2; exit 2; }

# ===================================================================
# Start Running Experiment
# ===================================================================
source "$(dirname "${BASH_SOURCE[0]}")/cmds_4Arms_All_Together_Clusters.sh"

# Check the Spark cluster against every requested worker count before syncing.
echo -e "\n===================================================================="
echo "0. Checking the Cluster, then Copying Input Files of All Groups to All Workers..."
check_cluster "$(for g in $GROUP_IDS; do group_value NUM_WORKERS "$g"; printf ','; done)"

# Iterate through configured GROUP_IDS to sync every required file exactly once.
# sync_inputs recognizes files already present and identical on worker nodes.
for g in $GROUP_IDS; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    sync_inputs "${!var_files}" "${!var_keys}"
done
echo "All Input Files validated successfully."
echo "===================================================================="

echo -e "\n===================================================================="
echo "1. Building FourArmsJobs.jar and Copying it to All Nodes..."
build_and_distribute_jar
echo "===================================================================="

echo -e "\n===================================================================="
echo "2. Preparing Environment: Mode = ${EXEC_MODE^^}..."
prepare_mode
echo "===================================================================="

# Initialize a clean set of named timing result files for this loops run.
# Main sets RESULT_CSV_PATH for each arm, so its SaveResult writes timings
# directly to its own named CSV without a filesystem link.
# Preserve files from a prior run in one timestamped archive directory.
mkdir -p result_plot logs Reducer_Results
archive="result_plot/archive/$(date +%Y%m%d-%H%M%S)-$$"
for arm in Weave Rya Opaque-IntraSort Opaque-OsortWhole NativeSpark; do
    if [[ -f "result_plot/$arm.csv" ]]; then
        mkdir -p "$archive"
        mv "result_plot/$arm.csv" "$archive/$arm.csv" || die "Cannot archive old $arm results"
    fi
done

# A failed driver may have written timing rows before exiting. Restore the five
# CSVs to their sizes before that attempt, so a retry cannot count partial rows.
declare -A before_size
snapshot_results() {
    local arm
    for arm in Weave Rya Opaque-IntraSort Opaque-OsortWhole NativeSpark; do
        if [[ -f "result_plot/$arm.csv" ]]; then
            before_size[$arm]="$(stat -c %s "result_plot/$arm.csv")"
        else
            before_size[$arm]=-1
        fi
    done
}
rollback_results() {
    local arm
    for arm in Weave Rya Opaque-IntraSort Opaque-OsortWhole NativeSpark; do
        if (( before_size[$arm] < 0 )); then
            rm -f "result_plot/$arm.csv"
        elif [[ -f "result_plot/$arm.csv" ]]; then
            truncate -s "${before_size[$arm]}" "result_plot/$arm.csv"
        else
            die "Cannot restore missing result_plot/$arm.csv after a failed attempt"
        fi
    done
}

# [Outer Loop: Iterate over multiple Groups]
echo -e "\n===================================================================="
echo "3. Starting Four-Arm Spark Jobs for Configured Groups..."
echo "===================================================================="
failed_groups=()
for g in $GROUP_IDS; do
    var_files="INPUT_FILES$g"
    var_keys="KEY_COLUMN_NAMES$g"
    var_jobs="REDUCER_JOBS$g"
    var_workers="NUM_WORKERS$g"
    var_arms="EXPERIMENTS$g"

    # Extract this group's input, jobs, worker counts, and arm order indirectly.
    files="${!var_files}"
    keys="${!var_keys}"
    jobs="${!var_jobs}"
    workers="${!var_workers}"
    arms="${!var_arms}"

    # cmds_4Arms_All_Together_Clusters.sh passes these settings to Main.
    var_ohist="OHIST_METHOD$g"
    var_validx="VALUE_COLUMN_INDEX$g"
    export OHIST_METHOD="${!var_ohist}"
    var_nuk="NUM_UNIQUE_KEYS$g"
    export NUM_UNIQUE_KEYS="${!var_nuk}"
    var_sampling="SAMPLING$g"
    export SAMPLING="${!var_sampling}"
    var_hpad="HIST_PADDING$g"
    export HIST_PADDING="${!var_hpad}"
    var_smethod="SAMPLING_METHOD$g"
    export SAMPLING_METHOD="${!var_smethod}"
    export VALUE_COLUMN_INDEX="${!var_validx}"
    # Rya's per-group algorithm settings (cmds_4Arms_All_Together_Clusters.sh passes them to the driver and executors).
    var_bitonic="BITONIC_VERSION$g"
    export BITONIC_VERSION="${!var_bitonic}"
    var_security="OALLOC_SECURITY$g"
    export OALLOC_SECURITY="${!var_security}"
    var_lambda="LAMBDA$g"
    export LAMBDA="${!var_lambda}"

    echo -e "\n===================================================================="
    echo ">>> Starting Complete Group Run $g"
    echo ">>> Passing Complete Files: $files"
    echo ">>> Passing Complete Jobs: ${jobs:-"Shuffle-Only"}"
    echo ">>> Current OHIST_METHOD: ${OHIST_METHOD:-"(none)"} | NUM_UNIQUE_KEYS: $NUM_UNIQUE_KEYS | SAMPLING: $SAMPLING (beta: $BETA) | SAMPLING_METHOD: ${SAMPLING_METHOD:-"(none)"} | HIST_PADDING: $HIST_PADDING | VALUE_COLUMN_INDEX: $VALUE_COLUMN_INDEX"
    echo ">>> Rya: BITONIC_VERSION: $BITONIC_VERSION | OALLOC_SECURITY: $OALLOC_SECURITY | LAMBDA: $LAMBDA"
    echo ">>> Workers: $workers | Arms: $arms"
    echo "===================================================================="

    # Confirm the requested worker count is still available before this group.
    check_cluster "$workers"

    # Remember the five CSV sizes at the group boundary. Each failed attempt
    # is rolled back to these sizes before the complete group is retried.
    snapshot_results
    attempt=1
    success=false

    # Retry Guard Loop for a failed multi-arm driver or Spark cluster failure.
    while (( attempt <= MAX_RETRIES )); do
        # Free Spark temporary state before sending the full group to Main.
        clean_spark_local
        echo "[Group $g] attempt $attempt/$MAX_RETRIES"

        # Pass the complete comma-separated job and arm lists in one SparkSubmit.
        # Main dispatches the arms in order inside this group's driver JVM.
        run_4arms "$files" "$keys" "$jobs" "$workers" "$arms" "$g"
        rc=$?
        if (( rc == 0 )); then success=true; break; fi

        echo "[Group $g] driver failed (exit $rc); discarding partial rows from this attempt" >&2
        rollback_results
        if (( attempt < MAX_RETRIES )); then
            # Recover worker daemons and leave time for SGX/OS memory release.
            recover_cluster "$workers"
            sleep 60
        fi
        ((attempt++))
    done
    if [[ "$success" != true ]]; then
        failed_groups+=("$g")
        echo "[Group $g] failed after $MAX_RETRIES attempts" >&2
    fi

    # Cool down before starting the next large dataset/group.
    sleep 10
done

echo -e "\n===================================================================="
if (( ${#failed_groups[@]} )); then
    echo "Failed groups: ${failed_groups[*]}. Completed groups remain in result_plot/*.csv" >&2
    exit 1
fi
echo "All Experiment Groups and Loops execution finished."
echo "Timing CSVs: $ARMS_DIR/result_plot/{Weave,Rya,Opaque-IntraSort,Opaque-OsortWhole,NativeSpark}.csv"
echo "===================================================================="
