import pandas as pd
import argparse
import os

def process_pokec(input_file, output_file):
    print(f"Loading input file: {input_file} ...")
    df = pd.read_csv(input_file, sep='\t', header=None, names=['source_node', 'destination_node'])
    print(f"Loaded {df.shape[0]} edges ...")
    
    print(f"Converting to CSV and save as {output_file} ...")
    df.to_csv(output_file, index=False)
    print("Processing Pokec dataset success!")

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Clean and Explode Enron Email Dataset for MapReduce Architectures")
    parser.add_argument("--input", required=True, help="Path to the pokec-relations file")
    parser.add_argument("--output", required=True, help="Target file to save the processed CSVs")
    args = parser.parse_args()
    
    process_pokec(args.input, args.output)
