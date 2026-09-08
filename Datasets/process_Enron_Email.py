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

# Increase CSV field size limit to prevent errors when writing extremely long text fields
csv.field_size_limit(sys.maxsize)

# A lightweight set of English stop words to filter out meaningless words.
# This significantly reduces the dataset size and the computational load for downstream MapReduce tasks.
STOP_WORDS = {
    "the", "and", "to", "of", "a", "i", "in", "for", "is", "that", "you", "it", 
    "on", "with", "this", "be", "are", "as", "have", "not", "at", "we", "will", 
    "from", "but", "or", "by", "if", "my", "your", "all", "me", "so", "can", 
    "was", "about", "they", "would", "which", "do", "has", "what", "one", 
    "their", "out", "an", "there", "our", "he", "when", "up", "any", "more", 
    "who", "them", "like", "just", "some", "know", "how", "time", "no", "get",
    "am", "pm", "re", "fw", "fwd", "subject", "cc", "enron", "com"
}

# ==========================================
# Helper Functions for Data Extraction
# ==========================================

def get_field(field, messages):
    """Extract a specific header field from the raw email string."""
    column = []
    for message in messages:
        # Check for NaN or non-string values safely
        if pd.isna(message) or not isinstance(message, str):
            column.append(np.nan)
            continue
            
        e = email.message_from_string(message)
        val = e.get(field)
        
        if val:
            # Strip leading/trailing whitespaces but strictly keep angle brackets < > for 'To' and 'From'
            val_str = str(val).strip()
            
            # Replace all `\n` (line feeds) and `\r` (carriage returns) with space 
            # to prevent disruption of the CSV's physical line structure.
            val_str = re.sub(r'[\r\n]+', ' ', val_str)
            column.append(val_str if val_str else np.nan)
        else:
            column.append(np.nan)
    return column

def get_body(messages):
    """Extract the email body and apply regex cleaning at the Python level to prevent Pandas OOM errors."""
    column = []
    for message in messages:
        if pd.isna(message) or not isinstance(message, str):
            column.append(np.nan)
            continue
            
        e = email.message_from_string(message)
        payload = e.get_payload()
        if isinstance(payload, list):
            payload = payload[0].get_payload()
        
        val_str = str(payload)
        
        # Remove email quote characters ('>') typically generated in forwarded or replied emails
        val_str = re.sub(r'>+', ' ', val_str)
        # Compress multiple spaces, tabs, and newlines into a single standard space
        val_str = re.sub(r'\s+', ' ', val_str).strip()
        
        # If the string is empty after cleaning, record as NaN
        column.append(val_str if val_str else np.nan)
    return column

def change_date_format(dates):
    """Format the timestamp using the email-specific date parser to accurately handle RFC 2822 standards."""
    column = []
    for date_str in dates:
        if pd.isna(date_str) or not isinstance(date_str, str) or str(date_str).strip() in ["", "None"]:
            column.append("UNKNOWN")
        else:
            try:
                # Primary method: Parse RFC 2822 email date strings directly
                dt = email.utils.parsedate_to_datetime(date_str)
                formatted_date = dt.strftime("%d-%m-%Y %H:%M:%S")
                column.append(formatted_date)
            except:
                # Fallback method: Remove timezone abbreviations like '(PDT)' and attempt fuzzy parsing
                try:
                    clean_str = re.sub(r'\s*\([A-Za-z]+\)\s*$', '', str(date_str))
                    formatted_date = parser.parse(clean_str, fuzzy=True).strftime("%d-%m-%Y %H:%M:%S")
                    column.append(formatted_date)
                except:
                    # If all parsing methods fail, retain the original string to avoid data loss
                    # Ensure that even the fallback raw date string—used in cases where parsing fails
                    # —does not contain newline characters.
                    clean_fallback = re.sub(r'[\r\n]+', ' ', str(date_str)).strip()
                    column.append(clean_fallback)
    return column

def preprocess_folder(folders):
    """Extract the last level of the folder path and convert it to lowercase for normalization."""
    column = []
    for folder in folders:
        if pd.isna(folder) or not isinstance(folder, str) or str(folder).strip() in ["", "None"]:
            column.append("UNKNOWN")
        else:
            # Ensure that folder pathnames do not contain malicious newline characters.
            clean_folder = re.sub(r'[\r\n]+', ' ', str(folder)).strip()
            column.append(str(folder).split("\\")[-1].lower())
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
            clean_body = re.sub(r'[^a-zA-Z]', ' ', str(body)).lower()
            
            # Tokenization step 2: Split the body string into a list of words
            words = clean_body.split()
            
            # Tokenization step 3: Filter and explode into rows
            for word in words:
                # Exclude single-letter words and common stop words
                if len(word) > 1 and word not in STOP_WORDS:
                    writer.writerow([word, msg_id])
                    word_count += 1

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


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Clean and Explode Enron Email Dataset for MapReduce Architectures")
    parser.add_argument("--input", required=True, help="Path to the raw emails.csv file")
    parser.add_argument("--output", required=True, help="Target directory to save the processed CSVs")
    args = parser.parse_args()
    
    main(args.input, args.output)
