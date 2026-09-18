import pandas as pd
import numpy as np
import email
import email.utils
from dateutil import parser
import os
import argparse
import re
import csv
import sys
# >>>>>>>>>> MODIFIED START <<<<<<<<<<
import gc
# English comment: Imported gc to explicitly manage and release memory resources.
# >>>>>>>>>> MODIFIED END <<<<<<<<<<

# Increase CSV field size limit to prevent errors when writing extremely long text fields
csv.field_size_limit(sys.maxsize)

# A lightweight set of English stop words to filter out meaningless words.
# This significantly reduces the dataset size and the computational load for downstream MapReduce tasks.
# >>>>>>>>>> MODIFIED START <<<<<<<<<<
# English comment: The STOP_WORDS definition has been entirely removed as requested to keep all words.
# >>>>>>>>>> MODIFIED END <<<<<<<<<<

# >>>>>>>>>> MODIFIED START <<<<<<<<<<
# English comment: Allocate compiled regex patterns as global variables globally here 
# instead of repeatedly allocating them inside tight loops (Optimization 3.3).
RE_NEWLINE_CR = re.compile(r'[\r\n]+')
RE_QUOTE_CHARS = re.compile(r'>+')
RE_MULTIPLE_SPACES = re.compile(r'\s+')
RE_TIMEZONE = re.compile(r'\s*\([A-Za-z]+\)\s*$')
RE_EXTRACT_WORDS = re.compile(r'[a-z]+')
# >>>>>>>>>> MODIFIED END <<<<<<<<<<

# ==========================================
# Helper Functions for Data Extraction
# ==========================================

def get_field(field, messages):
    """Extract a specific header field from the raw email string."""
    # >>>>>>>>>> MODIFIED START <<<<<<<<<<
    # English comment: Pre-allocate the entire array to avoid continuously appending and 
    # re-copying previous variables in memory (Optimization 3.2).
    column = [np.nan] * len(messages)
    for i, message in enumerate(messages):
    # >>>>>>>>>> MODIFIED END <<<<<<<<<<
        # Check for NaN or non-string values safely
        if pd.isna(message) or not isinstance(message, str):
            continue
            
        e = email.message_from_string(message)
        val = e.get(field)
        
        if val:
            # Strip leading/trailing whitespaces but strictly keep angle brackets < > for 'To' and 'From'
            val_str = str(val).strip()
            
            # Replace all `\n` (line feeds) and `\r` (carriage returns) with space 
            # to prevent disruption of the CSV's physical line structure.
            # >>>>>>>>>> MODIFIED START <<<<<<<<<<
            # English comment: Replaced inline regex with the global pre-allocated one (Optimization 3.3).
            val_str = RE_NEWLINE_CR.sub(' ', val_str)
            column[i] = val_str if val_str else np.nan
            # >>>>>>>>>> MODIFIED END <<<<<<<<<<
    return column

def get_body(messages):
    """Extract the email body and apply regex cleaning at the Python level to prevent Pandas OOM errors."""
    # >>>>>>>>>> MODIFIED START <<<<<<<<<<
    # English comment: Pre-allocate list to prevent runtime re-allocations (Optimization 3.2).
    column = [np.nan] * len(messages)
    for i, message in enumerate(messages):
    # >>>>>>>>>> MODIFIED END <<<<<<<<<<
        if pd.isna(message) or not isinstance(message, str):
            continue
            
        e = email.message_from_string(message)
        payload = e.get_payload()
        if isinstance(payload, list):
            payload = payload[0].get_payload()
        
        val_str = str(payload)
        
        # Remove email quote characters ('>') typically generated in forwarded or replied emails
        # Compress multiple spaces, tabs, and newlines into a single standard space
        # >>>>>>>>>> MODIFIED START <<<<<<<<<<
        # English comment: Using the globally allocated regex variables to optimize the loop (Optimization 3.3).
        val_str = RE_QUOTE_CHARS.sub(' ', val_str)
        val_str = RE_MULTIPLE_SPACES.sub(' ', val_str).strip()
        
        # If the string is empty after cleaning, record as NaN
        column[i] = val_str if val_str else np.nan
        # >>>>>>>>>> MODIFIED END <<<<<<<<<<
    return column

def change_date_format(dates):
    """Format the timestamp using the email-specific date parser to accurately handle RFC 2822 standards."""
    # >>>>>>>>>> MODIFIED START <<<<<<<<<<
    column = ["UNKNOWN"] * len(dates)
    for i, date_str in enumerate(dates):
    # >>>>>>>>>> MODIFIED END <<<<<<<<<<
        if pd.isna(date_str) or not isinstance(date_str, str) or str(date_str).strip() in ["", "None"]:
            continue
        else:
            try:
                # Primary method: Parse RFC 2822 email date strings directly
                dt = email.utils.parsedate_to_datetime(date_str)
                formatted_date = dt.strftime("%d-%m-%Y %H:%M:%S")
                # >>>>>>>>>> MODIFIED START <<<<<<<<<<
                column[i] = formatted_date
                # >>>>>>>>>> MODIFIED END <<<<<<<<<<
            except:
                # Fallback method: Remove timezone abbreviations like '(PDT)' and attempt fuzzy parsing
                try:
                    # >>>>>>>>>> MODIFIED START <<<<<<<<<<
                    # English comment: Use pre-allocated timezone regex.
                    clean_str = RE_TIMEZONE.sub('', str(date_str))
                    # >>>>>>>>>> MODIFIED END <<<<<<<<<<
                    formatted_date = parser.parse(clean_str, fuzzy=True).strftime("%d-%m-%Y %H:%M:%S")
                    # >>>>>>>>>> MODIFIED START <<<<<<<<<<
                    column[i] = formatted_date
                    # >>>>>>>>>> MODIFIED END <<<<<<<<<<
                except:
                    # If all parsing methods fail, retain the original string to avoid data loss
                    # Ensure that even the fallback raw date string—used in cases where parsing fails
                    # —does not contain newline characters.
                    # >>>>>>>>>> MODIFIED START <<<<<<<<<<
                    clean_fallback = RE_NEWLINE_CR.sub(' ', str(date_str)).strip()
                    column[i] = clean_fallback
                    # >>>>>>>>>> MODIFIED END <<<<<<<<<<
    return column

def preprocess_folder(folders):
    """Extract the last level of the folder path and convert it to lowercase for normalization."""
    # >>>>>>>>>> MODIFIED START <<<<<<<<<<
    column = ["UNKNOWN"] * len(folders)
    for i, folder in enumerate(folders):
    # >>>>>>>>>> MODIFIED END <<<<<<<<<<
        if pd.isna(folder) or not isinstance(folder, str) or str(folder).strip() in ["", "None"]:
            continue
        else:
            # Ensure that folder pathnames do not contain malicious newline characters.
            # >>>>>>>>>> MODIFIED START <<<<<<<<<<
            clean_folder = RE_NEWLINE_CR.sub(' ', str(folder)).strip()
            column[i] = str(folder).split("\\")[-1].lower()
            # >>>>>>>>>> MODIFIED END <<<<<<<<<<
    return column


# ==========================================
# Phase 1: Generate Cleaned Data
# ==========================================

def generate_cleaned_data(input_csv, output_dir):
    """Load raw data, extract metadata, perform cleaning, and save the structured CSV."""
    print(f"[*] Phase 1: Loading raw data from {input_csv} ...")
    df = pd.read_csv(input_csv)
    print(f"[+] Data loaded successfully. Total rows: {df.shape[0]}")

    print("[*] Extracting email metadata and body (This may take a few minutes)...")
    df['Message-ID'] = get_field("Message-ID", df['message'])
    
    # Specifically strip angle brackets ONLY from the 'Message-ID' column
    df['Message-ID'] = df['Message-ID'].astype(str).str.strip('<>')
    
    df['Date'] = get_field("Date", df['message'])
    df['Subject'] = get_field("Subject", df['message'])
    df['X-Folder'] = get_field("X-Folder", df['message'])
    df['From'] = get_field("X-From", df['message'])
    df['To'] = get_field("X-To", df['message'])
    df['Body'] = get_body(df['message'])

    print("[*] Formatting dates and folder directories...")
    df['Date'] = change_date_format(df['Date'])
    df['X-Folder'] = preprocess_folder(df['X-Folder'])
    
    # Replace literal "None" strings with actual numpy NaNs safely
    df.replace("None", np.nan, inplace=True)

    initial_rows = df.shape[0]
    
    # Drop rows that are missing highly critical information (e.g., empty shell emails)
    df.dropna(subset=['Message-ID', 'Body'], inplace=True)
    print(f"[!] Dropped {initial_rows - df.shape[0]} invalid or empty emails.")

    # Fill remaining missing metadata (like 'To' or 'Subject') with a placeholder
    df.fillna("UNKNOWN", inplace=True)

    # Drop the massive original columns to immediately free up system memory
    cols_to_drop = ['file', 'message']
    df.drop(cols_to_drop, axis=1, inplace=True)

    # Rearrange columns into a standard layout
    final_cols = ['Message-ID', 'Date', 'From', 'To', 'Subject', 'X-Folder', 'Body']
    df = df[final_cols]
    
    # Performs a global scan of the entire DataFrame before outputting to CSV. 
    # Forcefully replaces any residual `\n` or `\r` characters that may linger in any column with spaces. 
    # This ensures that the generated CSV strictly adheres to the rule: 1 Record = 1 Line.
    print("[*] Enforcing strict single-line physical records (removing all internal newlines)...")
    for col in df.columns:
        if pd.api.types.is_string_dtype(df[col]) or df[col].dtype == 'object':
            df[col] = df[col].astype(str).str.replace(r'[\r\n]+', ' ', regex=True)
    
    cleaned_csv_path = os.path.join(output_dir, 'enron_spam_data_cleaned.csv')
    print(f"[*] Saving cleaned data to: {cleaned_csv_path} ...")
    df.to_csv(cleaned_csv_path, index=False, encoding='utf-8')
    print(f"[+] Cleaned data processing complete! Total valid rows retained: {df.shape[0]}")
    
    # Return the dataframe to allow seamless transition to the Explode phase
    return df


# ==========================================
# Phase 2: Generate Exploded Data
# ==========================================

def generate_exploded_data(df, output_dir):
    """Generate row-based word mapping from the cleaned DataFrame."""
    exploded_csv_path = os.path.join(output_dir, 'enron_spam_data_exploded.csv')
    print(f"\n[*] Phase 2: Generating exploded word mapping directly from memory...")
    
    # Write directly to CSV using Python's native csv writer to prevent memory spikes
    with open(exploded_csv_path, 'w', encoding='utf-8', newline='') as f_out:
        writer = csv.writer(f_out)
        # Initialize CSV header
        writer.writerow(['Word', 'Message-ID']) 
        
        word_count = 0
        
        # Utilize zip() for high-speed iteration over the two required columns
        for msg_id, body in zip(df['Message-ID'], df['Body']):
            if body == "UNKNOWN":
                continue
                
            # Tokenization step 1: Keep only alphabetic characters and convert to lowercase
            # Tokenization step 2: Split the body string into a list of words
            
            # >>>>>>>>>> MODIFIED START <<<<<<<<<<
            # English comment: Avoided creating 'clean_body' (a massive modified string) and 
            # 'words' (a huge array byproduct). Using global regex to match directly from the 
            # original string works natively without computing unnecessary intermediate lists (Optimization 3.1 & 3.2).
            body_lower = str(body).lower()
            for match in RE_EXTRACT_WORDS.finditer(body_lower):
                word = match.group()
            # >>>>>>>>>> MODIFIED END <<<<<<<<<<
            
                # Tokenization step 3: Filter and explode into rows
                # Exclude single-letter words and common stop words
                
                # >>>>>>>>>> MODIFIED START <<<<<<<<<<
                # English comment: Only checking length. Stop word check has been removed.
                if len(word) > 1:
                    writer.writerow([word, msg_id])
                    word_count += 1
                # >>>>>>>>>> MODIFIED END <<<<<<<<<<

    print(f"[+] Exploded data processing complete! Generated {word_count} high-quality <Word, ID> mapping pairs.")
    print(f"[*] Exploded data saved to: {exploded_csv_path}\n")


# ==========================================
# Main Execution Flow
# ==========================================

def main(input_csv, output_dir):
    # Ensure the output directory exists
    os.makedirs(output_dir, exist_ok=True)
    
    # 1. Execute cleaning phase and retrieve the cleaned DataFrame
    df_cleaned = generate_cleaned_data(input_csv, output_dir)
    
    # 2. Feed the DataFrame seamlessly into the exploding phase
    generate_exploded_data(df_cleaned, output_dir)
    
    # >>>>>>>>>> MODIFIED START <<<<<<<<<<
    # English comment: Timely set the large DataFrame array to None after the experiment code 
    # to relieve memory pressure and force GC collection (Optimization 3.4).
    df_cleaned = None
    gc.collect()
    # >>>>>>>>>> MODIFIED END <<<<<<<<<<


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Clean and Explode Enron Email Dataset for MapReduce Architectures")
    parser.add_argument("--input", required=True, help="Path to the raw emails.csv file")
    parser.add_argument("--output", required=True, help="Target directory to save the processed CSVs")
    args = parser.parse_args()
    
    main(args.input, args.output)