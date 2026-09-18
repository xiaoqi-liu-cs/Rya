#!/bin/bash
# =============================================================================
# Rya's OALLOC relies on OSORT, which always pads the input record count up to
# a power of 2, while Weave does not. To compare the two systems on strictly
# identical inputs, every dataset used in the execution-time experiments must
# contain exactly 2^p real records (see Step D of README_Datasets.md).
#
# This script crops ONE processed CSV into SEVERAL power-of-2 sized versions in
# a single run, e.g.
#
#   processed_data/yellow_tripdata_20152026_Rya_Input.csv
#     -> processed_data/yellow_tripdata_20152026_Rya_Input_2^20.csv
#     -> processed_data/yellow_tripdata_20152026_Rya_Input_2^22.csv
#     -> ... -> processed_data/yellow_tripdata_20152026_Rya_Input_2^29.csv
# =============================================================================


# ------------------------------ Configuration --------------------------------

# Input CSV (already passed through Step0_Client_Data_Process, integer keys).
#INPUT_FILE="processed_data/yellow_tripdata_20152026_Rya_Input.csv"
INPUT_FILE="Enron_Exploded_Rya_Input.csv"

# Key column used by Rya's OHIST. Count the number of unique keys fro KEY_COLUMN.
# Leave it to "" to skip counting.
#KEY_COLUMN="pulocationid"
KEY_COLUMN="Word"

# Target sizes, written as exponents of 2. Order does not matter.
POWERS=(20 21 22 23 24 25 26)

# MODE=cascade : crop 2^29 from the original, then 2^28 from the 2^29 file,
#                2^27 from the 2^28 file, and so on. Every crop keeps the FIRST
#                N data rows, so the first 2^28 rows of the first 2^29 rows are
#                exactly the first 2^28 rows of the original.
# MODE=direct  : crop every size independently from the original input file.
#                Much slower on large inputs, kept for verification.
MODE=cascade

# Count the rows of the input once (wc -l) before cropping and drop every
# target larger than the available data.
CHECK_ROWS=true

# -----------------------------------------------------------------------------

PY_SCRIPT="get_first_power_of_2_data.py"


echo "========================================"
echo "Cropping power-of-2 sized datasets for the Weave / Rya comparison"
echo "Input file : $INPUT_FILE"
echo "Key column : ${KEY_COLUMN:-<none, unique-key counting disabled>}"
echo "Targets    : ${POWERS[*]}"
echo "Mode       : $MODE"
echo "========================================"

# --- Sanity checks -----------------------------------------------------------

if [ "$MODE" != "cascade" ] && [ "$MODE" != "direct" ]; then
    echo "Error! Change MODE to be either (cascade, direct)"
    exit 1
fi

if [ ! -f "$PY_SCRIPT" ]; then
    echo "Error: $PY_SCRIPT not found. Run this script from the Datasets/ directory."
    exit 1
fi

if [ ! -f "$INPUT_FILE" ]; then
    echo "Error: input file not found: $INPUT_FILE"
    exit 1
fi

# --- Environment -------------------------------------------------------------

# Ensure virtual environment is activated if applicable.
# get_first_power_of_2_data.py only uses the Python standard library, so no
# additional package has to be installed here.
if [ ! -d "venv" ]; then
    python3 -m venv venv
fi
if [ -f "venv/bin/activate" ]; then
    source venv/bin/activate
fi

# --- Target list -------------------------------------------------------------

# Descending order: required by the cascade mode, harmless in direct mode.
SORTED_POWERS=($(printf '%s\n' "${POWERS[@]}" | sort -rn))

if [ "$CHECK_ROWS" == "true" ]; then
    echo -e "\n----------------------------------------"
    echo "Checking how many data rows are available (reads the input once)..."
    echo -e "----------------------------------------\n"

    TOTAL_LINES=$(wc -l < "$INPUT_FILE")
    DATA_ROWS=$((TOTAL_LINES - 1))
    echo "Available data rows (header excluded): $DATA_ROWS"

    FEASIBLE_POWERS=()
    for p in "${SORTED_POWERS[@]}"; do
        target=$((1 << p))
        if [ "$target" -le "$DATA_ROWS" ]; then
            FEASIBLE_POWERS+=("$p")
        else
            echo "  -> SKIP 2^$p = $target rows (exceeds the $DATA_ROWS available rows)"
        fi
    done
    SORTED_POWERS=("${FEASIBLE_POWERS[@]}")

    if [ ${#SORTED_POWERS[@]} -eq 0 ]; then
        echo "Error: none of the requested sizes fits into $INPUT_FILE."
        deactivate 2>/dev/null
        exit 1
    fi
fi

# --- Cropping ----------------------------------------------------------------

# Split "path/name.csv" into "path/name" and "csv" to rebuild the output names.
BASE="${INPUT_FILE%.*}"
EXT="${INPUT_FILE##*.}"

SRC="$INPUT_FILE"
GENERATED=()

for p in "${SORTED_POWERS[@]}"; do
    # Name the Python script will choose (it derives it from its own input).
    RAW_OUT="${SRC%.*}_2^${p}.${EXT}"
    # Name we want to keep, always derived from the ORIGINAL input file.
    FINAL_OUT="${BASE}_2^${p}.${EXT}"

    echo -e "\n----------------------------------------"
    echo "Extracting 2^${p} rows"
    echo "  from: $SRC"
    echo "  to  : $FINAL_OUT"
    echo -e "----------------------------------------\n"

    if [ -n "$KEY_COLUMN" ]; then
        python3 "$PY_SCRIPT" "$SRC" "$KEY_COLUMN" "2^${p}"
    else
        python3 "$PY_SCRIPT" "$SRC" "2^${p}"
    fi
    STATUS=$?

    if [ $STATUS -ne 0 ] || [ ! -f "$RAW_OUT" ]; then
        echo "  -> ERROR: failed to extract 2^${p} from $SRC"
        deactivate 2>/dev/null
        exit 1
    fi

    # In cascade mode the Python script produces e.g. *_2^29_2^28.csv, because
    # its input already carries a suffix. Flatten it back to *_2^28.csv.
    if [ "$RAW_OUT" != "$FINAL_OUT" ]; then
        mv -f "$RAW_OUT" "$FINAL_OUT"
    fi

    GENERATED+=("$FINAL_OUT")

    # Next (smaller) target reads the file we have just produced.
    if [ "$MODE" == "cascade" ]; then
        SRC="$FINAL_OUT"
    fi
done

# --- Summary -----------------------------------------------------------------

echo -e "\n========================================"
echo "Generated datasets"
echo -e "========================================\n"
ls -l "${GENERATED[@]}"

# Quit virtual environment
deactivate 2>/dev/null

echo ""
echo "========================================"
echo "Reminder: each generated file holds exactly 2^p data rows plus one header"
echo "line, so Rya's OSORT performs no padding and Weave sees the same records."
echo "The 'Number of Unique Keys' printed for each file is the parameter k of"
echo "Rya's OHIST for that dataset size."
echo "========================================"
