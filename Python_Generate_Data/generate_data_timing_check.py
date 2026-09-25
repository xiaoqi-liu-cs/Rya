import random
import time
import argparse
import os
import re
import tempfile
from contextlib import contextmanager

# ================= Argument Parsing =================
parser = argparse.ArgumentParser(description="Generate fixed-row CSV data for Benchmarking.")
parser.add_argument('--num_rows', type=int, default=1000000, help='Target number of data rows (excluding header)')
parser.add_argument('--num_unique_keys', type=int, default=100000, help='Number of Distinct Integers')
parser.add_argument('--num_columns', type=int, default=2, help='Number of columns in the CSV')
parser.add_argument('--distribution', type=str, default='random', help='Data distribution type (e.g., random, identical, identical20%%)')
parser.add_argument('--fixed_int', type=str, default="default", help='Fixed integer to repeat, or "default" to calculate automatically')
parser.add_argument('--value_width', type=int, default=0, help='Zero-pad every CSV integer to this width; 0 keeps the original variable-width output')
parser.add_argument('--seed', type=int, default=None, help='Optional random seed for reproducible benchmark files')
parser.add_argument('--filename', type=str, default="benchmark_data.csv", help='Output filename')
args = parser.parse_args()

if args.num_rows < 0 or args.num_unique_keys < 1 or args.num_columns < 1:
    parser.error('num_rows must be non-negative; num_unique_keys and num_columns must be positive')
if args.value_width < 0:
    parser.error('--value_width must be non-negative')
if args.seed is not None:
    random.seed(args.seed)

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
match = re.fullmatch(r'identical(\d+)%?', DISTRIBUTION)
if match:
    IDENTICAL_PERCENT = int(match.group(1))
    if IDENTICAL_PERCENT > 100:
        parser.error('identical percentage must be at most 100')
elif DISTRIBUTION == 'identical':
    IDENTICAL_PERCENT = 100
elif DISTRIBUTION == 'random':
    IDENTICAL_PERCENT = 0
elif DISTRIBUTION == 'identical+random':
    IDENTICAL_PERCENT = 50
else:
    raise ValueError(f"Unknown distribution type: {DISTRIBUTION}")

if not 0 <= int(FIXED_INT) < NUM_UNIQUE_KEYS:
    parser.error('--fixed_int must be in [0, num_unique_keys)')
if args.value_width and args.value_width < len(str(NUM_UNIQUE_KEYS - 1)):
    parser.error('--value_width is too small for the key universe')


@contextmanager
def atomic_writer(path):
    """Keep an existing benchmark file intact if generation is interrupted."""
    directory = os.path.dirname(os.path.abspath(path))
    fd, temporary = tempfile.mkstemp(prefix=f'.{os.path.basename(path)}.',
                                      suffix='.tmp', dir=directory)
    try:
        with os.fdopen(fd, 'w', encoding='utf-8') as output:
            yield output
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)

# ================= Generate Data =================
def generate_data():
    print(f"Generating EXACTLY {NUM_ROWS} rows of {DISTRIBUTION} data in CSV format...")
    start_time = time.time()
    
    output_dir = os.path.dirname(os.path.abspath(FILENAME))
    if output_dir:
        os.makedirs(output_dir, exist_ok=True)
    
    fixed_int_val = int(FIXED_INT)
    def format_key(key):
        return str(key).zfill(args.value_width)

    
    #  Allocate a global string for identical rows instead of generating list in the loop
    identical_row_str = ",".join([format_key(fixed_int_val)] * NUM_COLUMNS) + "\n"
    
    target_identical_rows = NUM_ROWS * IDENTICAL_PERCENT // 100
    target_random_rows = NUM_ROWS - target_identical_rows
    exclude_fixed = target_identical_rows > 0
    if exclude_fixed and target_random_rows > 0 and NUM_UNIQUE_KEYS < 2:
        raise ValueError('Mixed distributions need at least two keys')
    
    # Random-only input uses the full key universe. Mixed input excludes the fixed key
    # from random rows so its requested percentage remains exact.
    if target_random_rows > 0:
        print("--> Pre-shuffling first-column keys to guarantee the declared key universe...")
        guaranteed_random_keys = [format_key(k) for k in range(NUM_UNIQUE_KEYS)
                                  if not exclude_fixed or k != fixed_int_val]
        if target_random_rows < len(guaranteed_random_keys):
            raise ValueError("Not enough random rows to place every non-fixed key in column0")
        random.shuffle(guaranteed_random_keys)
    else:
        guaranteed_random_keys = []
        
    def get_random_key():
        if not exclude_fixed:
            return format_key(random.randrange(NUM_UNIQUE_KEYS))
        # Mixed input: exclude the fixed key to keep the identical count exact.
        r = random.randint(0, NUM_UNIQUE_KEYS - 2)
        if r >= fixed_int_val:
            r += 1
        return format_key(r)
        
    current_rows = 0
    batch_size = 10000 
    ident_written = 0
    rand_written = 0
    guaranteed_len = len(guaranteed_random_keys)
    
    with atomic_writer(FILENAME) as f:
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
                    # Rya counts distinct keys in column0; keep the guarantee in that column.
                    row_vals = [guaranteed_random_keys[rand_written]]
                    row_vals.extend(get_random_key() for _ in range(NUM_COLUMNS - 1))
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
