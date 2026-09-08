import sys
import math
import csv
import gc
import time
import os

def process_large_csv():
    # ====== CHANGED HERE ======
    # 1. Parse Arguments (Updated to support power override)
    if len(sys.argv) < 2:
        print("Usage: python process_csv.py <input_file> [column_name] [power_override (e.g., 2^25)]")
        sys.exit(1)
        
    input_file = sys.argv[1]
    target_column = sys.argv[2] if len(sys.argv) > 2 else None
    power_override_str = sys.argv[3] if len(sys.argv) > 3 else None

    # Smart fallback: If the user skips the column name and just inputs the power override (e.g., "2^25")
    # as the second argument, we auto-detect and reassign it.
    if target_column and (target_column.startswith('2^') or target_column.isdigit()) and power_override_str is None:
        power_override_str = target_column
        target_column = None
    # ==========================

    if not os.path.exists(input_file):
        print(f"Error: File '{input_file}' not found.")
        sys.exit(1)

    # 2. Count total rows efficiently (Streaming mode, avoiding memory overload)
    print("Step 1: Counting total rows in the input file...")
    total_lines = 0
    start_time = time.time()
    
    # Open file in text mode and count lines
    with open(input_file, 'r', encoding='utf-8', errors='ignore') as f:
        for line in f:
            total_lines += 1
            # Real-time progress display: update every 1,000,000 lines
            if total_lines % 1000000 == 0:
                sys.stdout.write(f"\rProgress: Counted {total_lines:,} lines")
                sys.stdout.flush()
                
    print(f"\rProgress: Counted {total_lines:,} lines (Completed).")
    
    # Subtract 1 for the header to get the real data row count
    data_rows = total_lines - 1
    if data_rows <= 0:
        print("Error: The file is empty or only contains a header.")
        sys.exit(1)

    # ====== CHANGED HERE ======
    # 3. Calculate the target power of 2 (Supports user override)
    if power_override_str:
        try:
            # Extract the exponent whether the user types "2^25" or just "25"
            if '^' in power_override_str:
                power = int(power_override_str.split('^')[1])
            else:
                power = int(power_override_str)
            print(f"User Override Triggered: Forcing target size to 2^{power}")
        except ValueError:
            print(f"Error: Invalid power override format '{power_override_str}'. Please use a format like '2^25'.")
            sys.exit(1)
    else:
        # Default behavior: Calculate the largest power of 2 less than or equal to data_rows
        power = math.floor(math.log2(data_rows))
        
    target_data_rows = 1 << power # Equivalent to 2 ** power
    
    print(f"Total data rows (excluding header): {data_rows:,}")
    if power_override_str and target_data_rows > data_rows:
        print(f"WARNING: The requested override 2^{power} ({target_data_rows:,}) is larger than the actual data ({data_rows:,}).")
    else:
        print(f"Target power of 2: 2^{power} = {target_data_rows:,}")
    # ==========================

    # 4. Copy the header and the target number of rows to the new file
    # Generate new file name dynamically based on the target row count
    base_name, ext = os.path.splitext(input_file)
    output_file = f"{base_name}_2^{power}{ext}"
    
    print(f"\nStep 2: Copying header and {target_data_rows:,} rows to {output_file}...")
    
    with open(input_file, 'r', encoding='utf-8', errors='ignore') as f_in, \
         open(output_file, 'w', encoding='utf-8', newline='') as f_out:
        
        # Read and write the header directly
        header = f_in.readline()
        f_out.write(header)
        
        # Copy exact number of data rows
        rows_copied = 0
        for line in f_in:
            if rows_copied >= target_data_rows:
                break # Stop once we reach the calculated power of 2 limit
                
            f_out.write(line)
            rows_copied += 1
            
            # Real-time progress display for writing
            if rows_copied % 1000000 == 0:
                sys.stdout.write(f"\rProgress: Copied {rows_copied:,} / {target_data_rows:,} rows")
                sys.stdout.flush()
                
    print(f"\rProgress: Copied {rows_copied:,} / {target_data_rows:,} rows (Completed).")

    # 5. Optional: Calculate Unique Keys if a column name is provided
    if target_column:
        print(f"\nStep 3: Calculating unique keys for column '{target_column}' in {output_file}...")
        
        # Use csv reader to correctly handle commas inside quoted values
        with open(output_file, 'r', encoding='utf-8', errors='ignore') as f_out_read:
            csv_reader = csv.reader(f_out_read)
            
            # Extract header as a list
            try:
                out_header = next(csv_reader)
            except StopIteration:
                print("Error: The output file is empty.")
                sys.exit(1)
                
            # Check if the requested column exists in the header
            if target_column not in out_header:
                print(f"Error: Column '{target_column}' not found in the header.")
                sys.exit(1)
                
            # Get the index of the target column to avoid dictionary lookups per row
            col_idx = out_header.index(target_column)
            
            # Initialize a set to store unique values
            unique_keys_set = set()
            rows_processed = 0
            
            for row in csv_reader:
                # Ensure the row has enough columns to prevent IndexError
                if len(row) > col_idx:
                    unique_keys_set.add(row[col_idx])
                    
                rows_processed += 1
                if rows_processed % 1000000 == 0:
                    sys.stdout.write(f"\rProgress: Processed {rows_processed:,} rows for unique keys")
                    sys.stdout.flush()
                    
            print(f"\rProgress: Processed {rows_processed:,} rows for unique keys (Completed).")
            
            unique_count = len(unique_keys_set)
            
            # Print final results as requested
            print("\n--- FINAL RESULT ---")
            print(f"Number of Rows: {target_data_rows:,}")
            print(f"Key Column Name: {target_column}")
            print(f"Number of Unique Keys: {unique_count:,}")
            
            # Optimization: Explicitly release the large set from memory immediately
            # after we are done with it to relieve the memory footprint.
            del unique_keys_set
            gc.collect() 

    end_time = time.time()
    print(f"\nTotal execution time: {end_time - start_time:.2f} seconds.")

if __name__ == "__main__":
    process_large_csv()
