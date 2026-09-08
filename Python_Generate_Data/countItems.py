import argparse
import os

# Helper function to format numbers with 'k' or 'm'
def format_number(num):
    if num >= 1000000:
        return f"{num/1000000:g}m"
    elif num >= 1000:
        return f"{num/1000:g}k"
    return str(num)

def analyze_items(file_path):
    unique_items = set()
    total_count = 0
    
    # variables to track columns and rows
    num_columns = 0
    num_rows = 0
    
    # --- MODIFIED: Calculate file size in MB ---
    file_size_bytes = os.path.getsize(file_path)
    file_size_mb = file_size_bytes / (1024 * 1024)
    
    with open(file_path, 'r', encoding='utf-8') as f:
        # Read the header first to determine the number of columns 
        header = f.readline()
        if header:
            num_columns = len(header.strip().split(','))
            
        for line in f:
            clean_line = line.strip()
            # Skip empty lines
            if not clean_line:
                continue
                
            # Split by comma instead of whitespace
            items_in_line = clean_line.split(',')
            
            num_rows += 1
            total_count += len(items_in_line)
            unique_items.update(items_in_line)
                
        return num_columns, num_rows, total_count, len(unique_items), file_size_mb

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("filename", help="Input file to analyze")
    args = parser.parse_args()

    # --- MODIFIED: Unpack the new file_size_mb variable ---
    num_cols, rows, total, distinct, size_mb = analyze_items(args.filename)
   
    print("-------------------------------------------")
    print(f"For the file:   {args.filename}")
    print(f"FileSize:       {size_mb:.2f} MB")
    print(f"NumColumn:      {num_cols}")
    print(f"NumRows:        {rows} - {format_number(rows)}") 
    print(f"TotalItems:     {total} - {format_number(total)}")
    print(f"NumUniqueItems: {distinct} - {format_number(distinct)}")
    print()
