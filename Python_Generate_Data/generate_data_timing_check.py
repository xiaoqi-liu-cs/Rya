import random
import time
import argparse
import os
import re

# ================= Argument Parsing =================
parser = argparse.ArgumentParser(description="Generate fixed-row CSV data for Benchmarking.")
parser.add_argument('--num_rows', type=int, default=1000000, help='Target number of data rows (excluding header)')
parser.add_argument('--num_unique_keys', type=int, default=100000, help='Number of Distinct Integers')
parser.add_argument('--num_columns', type=int, default=2, help='Number of columns in the CSV')
parser.add_argument('--distribution', type=str, default='random', help='Data distribution type (e.g., random, identical, identical20%%)')
parser.add_argument('--fixed_int', type=str, default="default", help='Fixed integer to repeat, or "default" to calculate automatically')
parser.add_argument('--filename', type=str, default="benchmark_data.csv", help='Output filename')
args = parser.parse_args()

FILENAME = args.filename
NUM_ROWS = args.num_rows
NUM_UNIQUE_KEYS = args.num_unique_keys
NUM_COLUMNS = args.num_columns
DISTRIBUTION = args.distribution

if args.fixed_int == "default":
    FIXED_INT = str(NUM_UNIQUE_KEYS // 10)
else:
    FIXED_INT = args.fixed_int

# Parse new identicalX% distribution logic
match = re.match(r'identical(\d+)%?', DISTRIBUTION)
if match:
    IDENTICAL_RATIO = int(match.group(1)) / 100.0
elif DISTRIBUTION == 'identical':
    IDENTICAL_RATIO = 1.0
elif DISTRIBUTION == 'random':
    IDENTICAL_RATIO = 0.0
elif DISTRIBUTION == 'identical+random':
    IDENTICAL_RATIO = 0.5
else:
    raise ValueError(f"Unknown distribution type: {DISTRIBUTION}")

# ================= Generate Data =================
def generate_data():
    print(f"Generating EXACTLY {NUM_ROWS} rows of {DISTRIBUTION} data in CSV format...")
    start_time = time.time()
    
    output_dir = os.path.dirname(os.path.abspath(FILENAME))
    if output_dir:
        os.makedirs(output_dir, exist_ok=True)
    
    fixed_int_val = int(FIXED_INT)
    
    #  Allocate a global string for identical rows instead of generating list in the loop
    identical_row_str = ",".join([FIXED_INT] * NUM_COLUMNS) + "\n"
    
    target_identical_rows = int(NUM_ROWS * IDENTICAL_RATIO)
    target_random_rows = NUM_ROWS - target_identical_rows
    
    # Calculate random domain exactly once, strictly EXCLUDING fixed_int
    if target_random_rows > 0:
        print(f"--> Pre-shuffling keys (excluding {fixed_int_val}) to guarantee exact unique count...")
        guaranteed_random_keys = [str(k) for k in range(NUM_UNIQUE_KEYS) if k != fixed_int_val]
        random.shuffle(guaranteed_random_keys)
    else:
        guaranteed_random_keys = []
        
    def get_random_key():
        # Fast generation of a random number strictly excluding the fixed_int
        r = random.randint(0, NUM_UNIQUE_KEYS - 2)
        if r >= fixed_int_val:
            r += 1
        return str(r)
        
    current_rows = 0
    batch_size = 10000 
    ident_written = 0
    rand_written = 0
    guaranteed_len = len(guaranteed_random_keys)
    
    with open(FILENAME, "w", encoding="utf-8") as f:
        header = ",".join([f"column{i}" for i in range(NUM_COLUMNS)]) + "\n"
        f.write(header)

        print(f"--> Writing main data blocks to {FILENAME}...")
        
        # Write all identical rows directly as block strings
        while ident_written < target_identical_rows:
            chunk_size = min(batch_size, target_identical_rows - ident_written)
            f.write(identical_row_str * chunk_size)
            ident_written += chunk_size
            current_rows += chunk_size
            if current_rows % 100000 == 0:
                print(f"\rProgress: {(current_rows / NUM_ROWS) * 100:.2f}% ({current_rows} / {NUM_ROWS} rows)", end="")
                
        # Write random rows (guaranteeing non-fixed unique keys first)
        while current_rows < NUM_ROWS:
            chunk_size = min(batch_size, NUM_ROWS - current_rows)
            chunk_list = []
            
            for _ in range(chunk_size):
                if rand_written < guaranteed_len:
                    # Mix the guaranteed key randomly across columns
                    row_vals = [get_random_key() for _ in range(NUM_COLUMNS - 1)]
                    row_vals.append(guaranteed_random_keys[rand_written])
                    random.shuffle(row_vals)
                    chunk_list.append(",".join(row_vals))
                    rand_written += 1
                else:
                    chunk_list.append(",".join([get_random_key() for _ in range(NUM_COLUMNS)]))
                    
            f.write("\n".join(chunk_list) + "\n")
            current_rows += chunk_size
            
            if current_rows % 100000 == 0 or current_rows == NUM_ROWS:
                print(f"\rProgress: {(current_rows / NUM_ROWS) * 100:.2f}% ({current_rows} / {NUM_ROWS} rows)", end="")

    # Explicitly release large array to ease GC pressure
    guaranteed_random_keys = None

    end_time = time.time()
    print(f"\n\nDone! File '{FILENAME}' created in {end_time - start_time:.2f} seconds.")

if __name__ == "__main__":
    generate_data()