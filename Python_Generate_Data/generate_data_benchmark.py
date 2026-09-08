import random
import time
import argparse
import os

# ================= Argument Parsing =================
parser = argparse.ArgumentParser(description="Generate fixed-row CSV data for Benchmarking.")
parser.add_argument('--num_rows', type=int, default=1000000, help='Target number of data rows (excluding header)')
parser.add_argument('--num_unique_keys', type=int, default=100000, help='Number of Distinct Integers')
parser.add_argument('--num_columns', type=int, default=2, help='Number of columns in the CSV')
parser.add_argument('--distribution', type=str, choices=['random', 'identical', 'identical+random'], default='random', help='Data distribution type')
parser.add_argument('--fixed_int', type=str, default="default", help='Fixed integer to repeat, or "default" to calculate automatically')
parser.add_argument('--filename', type=str, default="benchmark_data.csv", help='Output filename')
args = parser.parse_args()

FILENAME = args.filename
NUM_ROWS = args.num_rows
NUM_UNIQUE_KEYS = args.num_unique_keys
NUM_COLUMNS = args.num_columns
DISTRIBUTION = args.distribution

# Dynamic fixed_int calculation
if args.fixed_int == "default":
    FIXED_INT = str(NUM_UNIQUE_KEYS // 10)
else:
    FIXED_INT = args.fixed_int

# ================= Generate Data =================
def generate_data():
    print(f"Generating EXACTLY {NUM_ROWS} rows of {DISTRIBUTION} data in CSV format...")
    start_time = time.time()
    
    # Ensure the target directory exists before creating the file
    output_dir = os.path.dirname(os.path.abspath(FILENAME))
    if output_dir:
        os.makedirs(output_dir, exist_ok=True)
    
    # We load all keys into memory and shuffle them to prevent pure sequential numbers in random files.
    guaranteed_keys = list(range(NUM_UNIQUE_KEYS))
    if DISTRIBUTION in ['random', 'identical+random']:
        print(f"--> Pre-shuffling {NUM_UNIQUE_KEYS} keys to guarantee exact unique count...")
        random.shuffle(guaranteed_keys)
    elif DISTRIBUTION == 'identical':
        print(f"--> Pre-loading {NUM_UNIQUE_KEYS} sequential keys for identical distribution...")
        
    keys_written = 0
    
    # Helper function to generate row data based on exact coverage constraints
    def get_next_row_data(phase):
        nonlocal keys_written
        if phase == 'random':
            # Inject guaranteed keys first
            if keys_written < NUM_UNIQUE_KEYS:
                val = str(guaranteed_keys[keys_written])
                keys_written += 1
                return [val] * NUM_COLUMNS
            # Once exhausted, switch to pure random
            else:
                return [str(random.randint(0, NUM_UNIQUE_KEYS - 1)) for _ in range(NUM_COLUMNS)]
                
        elif phase == 'identical':
            # For identical, we only guarantee keys if the overall distribution is 'identical'
            if DISTRIBUTION == 'identical' and keys_written < NUM_UNIQUE_KEYS:
                val = str(guaranteed_keys[keys_written])
                keys_written += 1
                return [val] * NUM_COLUMNS
            else:
                return [FIXED_INT] * NUM_COLUMNS

    current_rows = 0
    rows_per_chunk = 10000 
    split_row = NUM_ROWS // 2 
    
    with open(FILENAME, "w", encoding="utf-8") as f:
        # Write Header
        header = ",".join([f"column{i}" for i in range(NUM_COLUMNS)]) + "\n"
        f.write(header)

        print(f"--> Writing main data blocks to {FILENAME}...")
        while current_rows < NUM_ROWS:
            chunk_list = []
            
            # Determine exactly how many rows we need to write in this specific batch
            batch_size = min(rows_per_chunk, NUM_ROWS - current_rows)
            
            for i in range(batch_size):
                global_row_index = current_rows + i
                
                # Use the helper function to fetch the row data elegantly
                if DISTRIBUTION == 'random':
                    row_data = get_next_row_data('random')
                elif DISTRIBUTION == 'identical':
                    row_data = get_next_row_data('identical')
                elif DISTRIBUTION == 'identical+random':
                    if global_row_index < split_row:
                        row_data = get_next_row_data('identical')
                    else:
                        row_data = get_next_row_data('random')
                    
                chunk_list.append(",".join(row_data))
            
            # Flush batch to file
            f.write("\n".join(chunk_list) + "\n")
            current_rows += batch_size
            
            # Print progress every 10% or so
            if current_rows % 100000 == 0 or current_rows == NUM_ROWS:
                progress = (current_rows / NUM_ROWS) * 100
                print(f"\rProgress: {progress:.2f}% ({current_rows} / {NUM_ROWS} rows)", end="")

    end_time = time.time()
    print(f"\n\nDone! File '{FILENAME}' created in {end_time - start_time:.2f} seconds.")

if __name__ == "__main__":
    generate_data()
