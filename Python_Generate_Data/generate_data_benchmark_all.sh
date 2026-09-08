#!/bin/bash

# --- Script to generate a comprehensive suite of benchmark datasets ---
# WARNING: This will generate MASSIVE data. Ensure sufficient disk space.

# Define output directory and ensure it exists
OUTPUT_DIR="data_benchmark"
mkdir -p $OUTPUT_DIR

# You can change the distribution to 'identical' or 'identical+random'
DISTRIBUTION="random"

# --- Define the parallel arrays for rows and keys mapping ---
# Elements at the same index correspond to a single specific pair requested.
# 2^16=65,536, 2^18=262,144, 2^20=1,048,576
ROWS_ARRAY=("2^20" "2^20" "2^20" "2^20" "2^20" "2^20" "2^20" "2^20" "2^20" "2^22" "2^22" "2^22" "2^22" "2^22" "2^22" "2^22" "2^22" "2^22" "2^24" "2^24" "2^24" "2^24" "2^24" "2^24" "2^24" "2^24" "2^24" "2^26" "2^26" "2^26" "2^26" "2^26" "2^26" "2^26" "2^26" "2^26" "2^27" "2^27" "2^27" "2^27" "2^27" "2^27" "2^27" "2^27" "2^27" "2^28" "2^28" "2^28" "2^28" "2^28" "2^28" "2^28" "2^28" "2^28")
KEYS_ARRAY=("2^4" "2^6" "2^8" "2^10" "2^12" "2^14" "2^16" "2^18" "2^20" "2^4" "2^6" "2^8" "2^10" "2^12" "2^14" "2^16" "2^18" "2^20" "2^4" "2^6" "2^8" "2^10" "2^12" "2^14" "2^16" "2^18" "2^20" "2^4" "2^6" "2^8" "2^10" "2^12" "2^14" "2^16" "2^18" "2^20" "2^4" "2^6" "2^8" "2^10" "2^12" "2^14" "2^16" "2^18" "2^20" "2^4" "2^6" "2^8" "2^10" "2^12" "2^14" "2^16" "2^18" "2^20")
# Set the number of CSV columns
NUM_COLUMNS=2

echo -e "\n===================== Generate ALL Benchmark Files (CSV) =====================\n"
echo "⚠️ WARNING: This batch process will consume MASSIVE storage space."
echo "Total configurations to process: ${#ROWS_ARRAY[@]}"

# Loop through the array indices
for i in "${!ROWS_ARRAY[@]}"; do
    ROW_INPUT="${ROWS_ARRAY[$i]}"
    KEY_INPUT="${KEYS_ARRAY[$i]}"

    # Smart parser for 2^x notation vs standard notation for ROWS
    if [[ "$ROW_INPUT" == 2^* ]]; then
        POWER_X="${ROW_INPUT#2^}"
        ACTUAL_NUM_ROWS=$(( 2**POWER_X ))
        FORMATTED_ROWS="2^${POWER_X}"
    else
        ACTUAL_NUM_ROWS=$ROW_INPUT
        if (( ACTUAL_NUM_ROWS % 1000000 == 0 )); then
            FORMATTED_ROWS="$((ACTUAL_NUM_ROWS / 1000000))m"
        elif (( ACTUAL_NUM_ROWS % 1000 == 0 )); then
            FORMATTED_ROWS="$((ACTUAL_NUM_ROWS / 1000))k"
        else
            FORMATTED_ROWS="${ACTUAL_NUM_ROWS}"
        fi
    fi

    # Smart parser for 2^x notation vs standard notation for KEYS
    if [[ "$KEY_INPUT" == 2^* ]]; then
        POWER_K="${KEY_INPUT#2^}"
        ACTUAL_NUM_UNIQUE_KEYS=$(( 2**POWER_K ))
        FORMATTED_KEYS="2^${POWER_K}"
    else
        ACTUAL_NUM_UNIQUE_KEYS=$KEY_INPUT
        if (( ACTUAL_NUM_UNIQUE_KEYS % 1000000 == 0 )); then
            FORMATTED_KEYS="$((ACTUAL_NUM_UNIQUE_KEYS / 1000000))m"
        elif (( ACTUAL_NUM_UNIQUE_KEYS % 1000 == 0 )); then
            FORMATTED_KEYS="$((ACTUAL_NUM_UNIQUE_KEYS / 1000))k"
        else
            FORMATTED_KEYS="${ACTUAL_NUM_UNIQUE_KEYS}"
        fi
    fi

    FILENAME="${OUTPUT_DIR}/${DISTRIBUTION}_${FORMATTED_ROWS}Rows_${FORMATTED_KEYS}Keys.csv"

    echo -e "\n\n\n====================================================================================="
    # --- Show both the notation and the computed value in the log ---
    echo -e "Processing Pair $((i+1))/${#ROWS_ARRAY[@]}: Rows=${FORMATTED_ROWS} (Actual:${ACTUAL_NUM_ROWS}), Keys=${FORMATTED_KEYS} (Actual:${ACTUAL_NUM_UNIQUE_KEYS}), Cols=${NUM_COLUMNS}:"
    # Call the python generator
    python3 generate_data_benchmark.py --num_rows $ACTUAL_NUM_ROWS --num_unique_keys $ACTUAL_NUM_UNIQUE_KEYS --num_columns $NUM_COLUMNS --distribution $DISTRIBUTION --filename $FILENAME

done

echo -e "\n===================== ALL PROCESSES FINISHED =====================\n"
ls -l $OUTPUT_DIR
