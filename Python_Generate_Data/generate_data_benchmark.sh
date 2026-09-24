#!/bin/bash

# Define output directory and ensure it exists
OUTPUT_DIR="data_benchmark"
mkdir -p $OUTPUT_DIR

# Set the exact number of rows you want to generate (Excluding Header)
# Supports standard numbers (e.g., 1000000) OR powers of 2 (e.g., "2^20")
NUM_ROWS_INPUT="2^23"

# Set the random digit domain
# Supports standard numbers (e.g., 1000000) OR powers of 2 (e.g., "2^10")
NUM_UNIQUE_KEYS_INPUT="2^14" # 2^16=65,536, 2^18=262,144, 2^20=1,048,576

# Set the number of CSV columns
NUM_COLUMNS=2

# You can change the distribution to 'identical', 'identical+random' or 'random'
DISTRIBUTION="identical+random"

# --- Format NUM_ROWS_INPUT ---
if [[ "$NUM_ROWS_INPUT" == 2^* ]]; then
    # Extract the exponent (e.g., "20" from "2^20")
    POWER_X="${NUM_ROWS_INPUT#2^}"
    # Calculate the actual integer value for the python script
    ACTUAL_NUM_ROWS=$(( 2**POWER_X ))
    # Keep the elegant 2^x format for the filename
    FORMATTED_ROWS="2^${POWER_X}"
else
    ACTUAL_NUM_ROWS=$NUM_ROWS_INPUT
    # Format NUM_ROWS to k or m for filename
    if (( ACTUAL_NUM_ROWS % 1000000 == 0 )); then
        FORMATTED_ROWS="$((ACTUAL_NUM_ROWS / 1000000))m"
    elif (( ACTUAL_NUM_ROWS % 1000 == 0 )); then
        FORMATTED_ROWS="$((ACTUAL_NUM_ROWS / 1000))k"
    else
        FORMATTED_ROWS="${ACTUAL_NUM_ROWS}"
    fi
fi

# --- Format NUM_UNIQUE_KEYS ---
if [[ "$NUM_UNIQUE_KEYS_INPUT" == 2^* ]]; then
    # Extract the exponent (e.g., "20" from "2^20")
    POWER_K="${NUM_UNIQUE_KEYS_INPUT#2^}"
    # Calculate the actual integer value for the python script
    ACTUAL_NUM_UNIQUE_KEYS=$(( 2**POWER_K ))
    # Keep the elegant 2^x format for the filename
    FORMATTED_KEYS="2^${POWER_K}"
else
    ACTUAL_NUM_UNIQUE_KEYS=$NUM_UNIQUE_KEYS_INPUT
    if (( ACTUAL_NUM_UNIQUE_KEYS % 1000000 == 0 )); then
        FORMATTED_KEYS="$((ACTUAL_NUM_UNIQUE_KEYS / 1000000))m"
    elif (( ACTUAL_NUM_UNIQUE_KEYS % 1000 == 0 )); then
        FORMATTED_KEYS="$((ACTUAL_NUM_UNIQUE_KEYS / 1000))k"
    else
        FORMATTED_KEYS="${ACTUAL_NUM_UNIQUE_KEYS}"
    fi
fi

FILENAME="${OUTPUT_DIR}/${DISTRIBUTION}_${FORMATTED_ROWS}Rows_${FORMATTED_KEYS}Keys_${NUM_COLUMNS}Cols.csv"

echo -e "\n===================== Generate Benchmark File (CSV) =====================\n"

echo "Running Benchmark Data Generator..."
echo "Target Rows: ${FORMATTED_ROWS} (Actual: ${ACTUAL_NUM_ROWS})"
echo "Unique Keys: ${FORMATTED_KEYS} (Actual: ${ACTUAL_NUM_UNIQUE_KEYS})"
echo "Columns: ${NUM_COLUMNS}"
echo "Output Directory: ${OUTPUT_DIR}/"

# --- MODIFIED: Pass ACTUAL_NUM_ROWS to the python script ---
python3 generate_data_benchmark.py --num_rows $ACTUAL_NUM_ROWS --num_unique_keys $ACTUAL_NUM_UNIQUE_KEYS --num_columns $NUM_COLUMNS --distribution $DISTRIBUTION --filename $FILENAME

echo -e "\n===================== Show the number of items in the file =====================\n"
LOG_FILE="countItems_log.txt"
# clear the old log
> $LOG_FILE

python3 countItems.py $FILENAME | tee -a $LOG_FILE

echo "Count results written to $LOG_FILE"
