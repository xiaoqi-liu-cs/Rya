import random
import os
import time
import argparse

# ================= Argument Parsing =================
parser = argparse.ArgumentParser()
parser.add_argument('--target_mb', type=int, default=50, help='Target file size in MB')
parser.add_argument('--fixed_int', type=str, default="default", help='Fixed integer to repeat, or "default" to calculate automatically')
parser.add_argument('--num_unique_keys', type=int, default=100000, help='Number of Distinct Integers (from 0 to num_unique_keys-1)')
parser.add_argument('--filename', type=str, required=True, help='Output filename')

# arguments for CSV columns and Data Distribution type
parser.add_argument('--num_columns', type=int, default=2, help='Number of columns in the generated CSV')
parser.add_argument('--distribution', type=str, choices=['identical', 'identical+random', 'random'], required=True, help='Type of data distribution to generate')
args = parser.parse_args()

FILENAME = args.filename
NUM_UNIQUE_KEYS = args.num_unique_keys
NUM_COLUMNS = args.num_columns
DISTRIBUTION = args.distribution

# Dynamic fixed_int logic to match random digit length
if args.fixed_int == "default":
    FIXED_INT = str(NUM_UNIQUE_KEYS // 10)
else:
    FIXED_INT = args.fixed_int

TARGET_SIZE_MB = args.target_mb
TARGET_SIZE_BYTES = TARGET_SIZE_MB * 1024 * 1024  # Calculate bytes
SPLIT_POINT = TARGET_SIZE_BYTES // 2              # For mixed distribution

# ================= Generate Data =================
def generate_data():
    print(f"Generating EXACTLY {TARGET_SIZE_MB}MB ({TARGET_SIZE_BYTES} bytes) of {DISTRIBUTION} data in CSV format...")
    start_time = time.time()
    
    # Ensure the target directory exists before creating the file
    output_dir = os.path.dirname(os.path.abspath(FILENAME))
    if output_dir:
        os.makedirs(output_dir, exist_ok=True)
        
    # Unified exact key coverage tracker
    guaranteed_keys = list(range(NUM_UNIQUE_KEYS))
    if DISTRIBUTION in ['random', 'identical+random']:
        print(f"--> Pre-shuffling {NUM_UNIQUE_KEYS} keys to guarantee exact unique count...")
        random.shuffle(guaranteed_keys)
    elif DISTRIBUTION == 'identical':
        print(f"--> Pre-loading {NUM_UNIQUE_KEYS} sequential keys for identical distribution...")
        
    keys_written = 0
    
    # Helper function to generate row data while ensuring domain completeness
    def get_next_row_data(phase):
        nonlocal keys_written
        if phase == 'random':
            if keys_written < NUM_UNIQUE_KEYS:
                val = str(guaranteed_keys[keys_written])
                keys_written += 1
                return [val] * NUM_COLUMNS
            else:
                return [str(random.randint(0, NUM_UNIQUE_KEYS - 1)) for _ in range(NUM_COLUMNS)]
        elif phase == 'identical':
            if DISTRIBUTION == 'identical' and keys_written < NUM_UNIQUE_KEYS:
                val = str(guaranteed_keys[keys_written])
                keys_written += 1
                return [val] * NUM_COLUMNS
            else:
                return [FIXED_INT] * NUM_COLUMNS

    current_bytes = 0
    rows_per_chunk = 10000 
    
    with open(FILENAME, "w", encoding="utf-8") as f:
        
        # Step 0 - Write the CSV Header
        header = ",".join([f"column{i}" for i in range(NUM_COLUMNS)]) + "\n"
        f.write(header)
        current_bytes += len(header.encode('utf-8'))
        
        print(f"--> Writing main data blocks to {FILENAME}...")
        while current_bytes < TARGET_SIZE_BYTES:
            
            # Adaptive Fallback to prevent massive space padding 
            if TARGET_SIZE_BYTES - current_bytes < 200000:
                if DISTRIBUTION == 'identical':
                    row_data = get_next_row_data('identical')
                elif DISTRIBUTION == 'random':
                    row_data = get_next_row_data('random')
                elif DISTRIBUTION == 'identical+random':
                    if current_bytes < SPLIT_POINT:
                        row_data = get_next_row_data('identical')
                    else:
                        row_data = get_next_row_data('random')
                        
                row = ",".join(row_data) + "\n"
                row_len = len(row.encode('utf-8'))
                
                if current_bytes + row_len > TARGET_SIZE_BYTES:
                    remaining = TARGET_SIZE_BYTES - current_bytes
                    f.write(" " * remaining)
                    current_bytes += remaining
                    break
                else:
                    f.write(row)
                    current_bytes += row_len
            
            # Normal Chunk Writing for High Speed
            else:
                chunk_list = []
                for _ in range(rows_per_chunk):
                    if DISTRIBUTION == 'identical':
                        row_data = get_next_row_data('identical')
                    elif DISTRIBUTION == 'random':
                        row_data = get_next_row_data('random')
                    elif DISTRIBUTION == 'identical+random':
                        if current_bytes < SPLIT_POINT:
                            row_data = get_next_row_data('identical')
                        else:
                            row_data = get_next_row_data('random')
                            
                    chunk_list.append(",".join(row_data))
                            
                chunk = "\n".join(chunk_list) + "\n"
                chunk_len = len(chunk.encode('utf-8'))
                
                f.write(chunk)
                current_bytes += chunk_len
                
            # Print progress for every 5MB
            if current_bytes % (5 * 1024 * 1024) < max(200000, len(chunk.encode('utf-8')) if 'chunk' in locals() else 0):
                progress = (current_bytes / TARGET_SIZE_BYTES) * 100
                print(f"\rProgress: {progress:.2f}% ({current_bytes} / {TARGET_SIZE_BYTES} bytes)", end="")
        
    end_time = time.time()
    final_size = os.path.getsize(FILENAME)
    
    print(f"\n\nDone! File '{FILENAME}' created in {end_time - start_time:.2f} seconds.")
    print(f"Target Size: {TARGET_SIZE_BYTES} bytes")
    print(f"Actual Size: {final_size} bytes")
    
    if final_size == TARGET_SIZE_BYTES:
        print(f"✅ Size matches EXACTLY {TARGET_SIZE_MB}MB")
    else:
        print(f"❌ Size mismatch! Diff: {final_size - TARGET_SIZE_BYTES}")

if __name__ == "__main__":
    generate_data()
