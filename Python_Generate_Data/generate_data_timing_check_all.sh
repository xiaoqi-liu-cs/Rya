#!/bin/bash
set -euo pipefail

# --- Script to generate a comprehensive suite of benchmark datasets ---
# WARNING: This will generate MASSIVE data. Ensure sufficient disk space.

# Define output directory and ensure it exists
OUTPUT_DIR="data_benchmark"
mkdir -p $OUTPUT_DIR

DISTRIBUTIONS=("random" "identical30%" "identical49%" "identical10%" "identical20%" "identical40%" "identical5%"  "identical15%"  "identical25%"  "identical35%"  "identical45%")

# Set your fixed Rows and Keys here (Supports standard numbers or powers of 2)
# 2^16=65,536, 2^18=262,144, 2^20=1,048,576
ROW_INPUT="2^27"
KEY_INPUT="2^20"

# Set the number of CSV columns
NUM_COLUMNS=2
# Set the identical key you want to repeat
FIXED_INT=0
# Set the width of every element
VALUE_WIDTH=7
# Random seed
SEED=42

# Boolean toggle to verify if the generated keys match the exact percentage for each file
CHECK_CORRECTNESS=true

echo -e "\n===================== Generate ALL Benchmark Files (CSV) =====================\n"
echo "⚠️ WARNING: This batch process will consume MASSIVE storage space."

# Calculate total configurations for the fixed pair
echo "Total configurations to process: ${#DISTRIBUTIONS[@]}"

# Smart parser for 2^x notation vs standard notation for ROWS (Moved OUTSIDE the loop for optimization)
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

# Smart parser for 2^x notation vs standard notation for KEYS (Moved OUTSIDE the loop for optimization)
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

# Loop through all distributions for the fixed Row/Key pair
for DISTRIBUTION in "${DISTRIBUTIONS[@]}"; do
    # --- MODIFIED: Added _${NUM_COLUMNS}Cols to the filename ---
    FILENAME="${OUTPUT_DIR}/${DISTRIBUTION}_${FORMATTED_ROWS}Rows_${FORMATTED_KEYS}Keys_${NUM_COLUMNS}Cols.csv"

    echo -e "\n\n\n====================================================================================="
    echo -e "Processing Dist: ${DISTRIBUTION} | Rows=${FORMATTED_ROWS} (Actual:${ACTUAL_NUM_ROWS}), Keys=${FORMATTED_KEYS} (Actual:${ACTUAL_NUM_UNIQUE_KEYS}), Cols=${NUM_COLUMNS}:"
    
    # Call the python generator
    python3 generate_data_timing_check.py --num_rows "$ACTUAL_NUM_ROWS" --num_unique_keys "$ACTUAL_NUM_UNIQUE_KEYS" --num_columns "$NUM_COLUMNS" --distribution "$DISTRIBUTION" --fixed_int "$FIXED_INT" --value_width "$VALUE_WIDTH" --seed "$SEED" --filename "$FILENAME"

    # Check Correctness inside the loop for each generated file
    # Perform correctness check immediately after the python script finishes generating the file
    if [ "$CHECK_CORRECTNESS" = true ]; then
        echo -e "\n--- Check Correctness ---"
        # Only verify if the distribution has a percentage format (e.g., identical20%)
        if [[ "$DISTRIBUTION" == identical* && "$DISTRIBUTION" != "identical" ]]; then
            PERCENT="${DISTRIBUTION#identical}"
            PERCENT="${PERCENT%%%}"
            
            if [[ "$PERCENT" =~ ^[0-9]+$ ]]; then
                EXPECTED_ROWS=$(( ACTUAL_NUM_ROWS * PERCENT / 100 ))
                echo "Checking if EXACTLY ${PERCENT}% of rows contain the identical key ($FIXED_INT)..."
                
                # Count exactly how many rows in the first column match the FIXED_INT (skipping the header)
                ACTUAL_COUNT=$(awk -F, -v target="$FIXED_INT" 'NR>1 {if(($1+0)==target) c++} END{print c+0}' "$FILENAME")
                
                echo "Expected identical rows: $EXPECTED_ROWS"
                echo "Actual identical rows:   $ACTUAL_COUNT"
                
                if [ "$EXPECTED_ROWS" -eq "$ACTUAL_COUNT" ]; then
                    echo "✅ SUCCESS: The identical key count matches EXACTLY ${PERCENT}%!"
                else
                    echo "❌ ERROR: The identical key count does NOT match the expected value!"
                fi
            fi
        else
            echo "Distribution is '$DISTRIBUTION', skipping percentage correctness check."
        fi
    fi

done

echo -e "\n===================== ALL PROCESSES FINISHED =====================\n"
ls -l $OUTPUT_DIR
