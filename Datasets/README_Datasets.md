# Experiment Datasets

This directory contains the scripts and instructions for acquiring and preprocessing the datasets required to reproduce the execution time overhead experiments across systems like Weave or Rya. See our paper for more details.

# 1. Required Datasets

To fully replicate the benchmark experiments, the following original datasets are needed:
* **NYC TLC Yellow Taxi Trip Records (2015 - 2026):** Used for VERY large-scale benchmarks.
* **Enron Spam Email Dataset:** Used for text processing and distributed join performance testing.
* **Pokec Social Network Dataset:** Used for graph traversal and random memory access benchmarking.

# 2. Environment Setup

To avoid `externally-managed-environment` errors on modern Linux distributions, data processing libraries must be installed in a Python virtual environment. 

You can either set this up manually using the commands below, or simply run the automated processing script in **Step B** (which handles virtual environment creation and dependency installation for you).

```bash
# Manually create and activate the virtual environment
python3 -m venv venv
source venv/bin/activate

# Install required packages (including email parsers)
pip install pandas pyarrow fastparquet python-dateutil
```

# 3. Step-by-Step Data Preparation
## Step A: Download the Raw Data
### 1. NYC Yellow Taxi Dataset
Use the provided bash script `download_NY_Taxi.sh` to download the Yellow Taxi Parquet files.
**Important**: Make sure you have enough disk space (~200GB) before downloading the full 2015-2026 dataset (or change it manually).

To choose what to download, open `download_NY_Taxi.sh` in a text editor and modify the MODE variable at the top of the file:
* MODE="month": Downloads a single month (edit YEAR and MONTH variables).
* MODE="single_year": Downloads a whole year (edit SINGLE_YEAR variable).
* MODE="multi_year": Downloads multiple years (edit START_YEAR and END_YEAR variables).

After configuring the script, execute it:
```bash
chmod +x download_NY_Taxi.sh
./download_NY_Taxi.sh
```
*(Place raw datasets in the raw_data/ directory manually if not using an automated script for them)*.

### 2. Enron Email Dataset
Since the Enron dataset requires Kaggle authentication, it must be downloaded manually:
* 1. Visit the Kaggle repository: `https://www.kaggle.com/datasets/wcukierski/enron-email-dataset`
* 2. Move the downloaded `emails.csv` directly into this `Datasets/` directory

### 3. Pokec Social Network Dataset
This dataset represents the relationships within a social network. Download it directly from the Stanford Network Analysis Project (SNAP): `https://snap.stanford.edu/data/soc-pokec-relationships.txt.gz`

## Step B: Process the Datasets
### 1. Processing NYC Taxi Data (Parquet to CSV)
We provide two ways to process the downloaded Taxi datasets:

#### Option 1: Automated Pipeline (Recommended)
Automatically merges the 2020, 2021-2026, and 2015-2026 data and converts them to CSV.
```bash
chmod +x process_NY_Taxi.sh
./process_NY_Taxi.sh
```

#### Option 2: Manual Step-by-Step Execution
If you prefer to process specific files manually, make sure your **virtual environment** is activated, then use the Python CLI commands:
* 1. Merge a Single Year (e.g., 2020):
```bash
python3 process_NY_Taxi.py merge_single_year 2020
```
* 2. Merge Multiple Years (e.g., 2021-2026):
```bash
python3 process_NY_Taxi.py merge_multi_year 2021 2026
```
* 3. Convert any Parquet file to CSV:
```bash
python3 process_NY_Taxi.py convert_to_csv raw_data/yellow_tripdata_2020-01.parquet processed_data/yellow_tripdata_2020-01.csv
```

### 2. Processing Enron Email Data (Clean & Explode)
The raw Enron dataset contains completely unstructured text that will crash distributed databases. Run our processing script to normalize it:
```bash
python3 process_Enron_Email.py --input emails.csv --output processed_data/
```

This script sequentially generates two critical files:
* I. The **Cleaned** Data (`enron_spam_data_cleaned.csv`)
 - Why we need it: Raw emails store all headers (From, To, Date) and multi-line body text in a single messy string. We need structured tabular data to efficiently query specific attributes.
 - How it's implemented: We use Python's built-in email library to securely extract headers. Timestamps are accurately converted to standard DD-MM-YYYY HH:MM:SS using email.utils (to handle RFC 2822 timezones like PDT). The multi-line body is flattened using Regex by removing email quote symbols (>) and compressing newlines/spaces, ensuring each email occupies exactly one standard CSV row.
* II. The **Exploded** Data (`enron_spam_data_exploded.csv`)
 - Why we need it: MapReduce algorithms (like Word Count or Inverted Index) operate on **(Key, Value)** pairs. We must tokenize the text so each row represents a single word mapped to its origin Message-ID.
 - How it's implemented: The script reads the cleaned body in memory, converts it to lowercase, removes punctuation, and splits it into tokens. It strictly filters out meaningless stop words (e.g., "the", "is", "to") and single characters to drastically reduce the computational load. It utilizes Python's native csv writer with a zip() iterator to prevent Pandas Out-Of-Memory (OOM) matrix allocation crashes, cleanly resulting in tens of millions of key-value pairs.


### 3. Processing Pokec Social Network Data (Format & Add Headers)
The raw Pokec relationships dataset is a tab-separated text file without headers. It needs to be converted into a standard comma-separated CSV with appropriate column names to be compatible with our system.
```bash
python3 process_Pokec.py --input soc-pokec-relationships.txt --output processed_data/pokec-relations.csv
```

### Dataset Previews (Data Snippets)
Below are previews of what the processed .csv files look like before entering the Rya protocol.
* NYC Taxi (Aggregated CSV)
```bash
VendorID,tpep_pickup_datetime,tpep_dropoff_datetime,passenger_count,trip_distance,RatecodeID,store_and_fwd_flag,PULocationID,DOLocationID,payment_type,fare_amount,extra,mta_tax,tip_amount,tolls_amount,improvement_surcharge,total_amount,congestion_surcharge,airport_fee
1,2020-01-01 00:28:15,2020-01-01 00:33:03,1.0,1.2,1.0,N,238,239,1,6.0,3.0,0.5,1.47,0.0,0.3,11.27,2.5,
1,2020-01-01 00:35:39,2020-01-01 00:43:04,1.0,1.2,1.0,N,239,238,1,7.0,3.0,0.5,1.5,0.0,0.3,12.3,2.5,
```

* Original Enron Data (`emails.csv`)
```bash
"file","message"
"allen-p/_sent_mail/1.","Message-ID: <18782981.1075855378110.JavaMail.evans@thyme>
Date: Mon, 14 May 2001 16:39:00 -0700 (PDT)
From: phillip.allen@enron.com
To: tim.belden@enron.com
Subject: 
Mime-Version: 1.0
Content-Type: text/plain; charset=us-ascii
Content-Transfer-Encoding: 7bit
X-From: Phillip K Allen
X-To: Tim Belden <Tim Belden/Enron@EnronXGate>
X-cc: 
X-bcc: 
X-Folder: \Phillip_Allen_Jan2002_1\Allen, Phillip K.\'Sent Mail
X-Origin: Allen-P
X-FileName: pallen (Non-Privileged).pst

Here is our forecast
 "
```

* Enron Cleaned Data (`enron_spam_data_cleaned.csv`)
```bash
Message-ID,Date,From,To,Subject,X-Folder,Body
18782981.1075855378110.JavaMail.evans@thyme,14-05-2001 16:39:00,Phillip K Allen,Tim Belden <Tim Belden/Enron@EnronXGate>,UNKNOWN,'sent mail,Here is our forecast
```

* Enron Exploded Data (`enron_spam_data_exploded.csv`)
```bash
Word,Message-ID
here,18782981.1075855378110.JavaMail.evans@thyme
forecast,18782981.1075855378110.JavaMail.evans@thyme
traveling,15464986.1075855378456.JavaMail.evans@thyme
```

* Pokec Relations Data (`pokec-relations.csv`)
```bash
source_node,destination_node
1,13
1,11
1,6
```

## Step C: Rya Protocol Preprocessing (Important)
The generated `.csv` files contain raw plaintext strings. Since the Rya protocol relies on oblivious methods, it operates on **integers keys**! That is, if you want to perform Rya protocol based on the keys with String types, please utilize Step0_Client_Data_Process to map and convert the String kyes into Integers keys.
* Before feeding the CSVs into Rya:
 - Navigate to the **Client_Data_Process** module.
 - Execute the parsing logic to map and convert the selected string keys columns from the .csv files into integers keys.
 
 
## Step D: Fair Comparison between Weave and Rya
In Rya, the OALLOC phase relies OSORT, which will always pad the input data #records to be exactly a power of 2. On the other hand, Weave does not use OSORT in this manner and does not require the input dataset to be padded to a power of 2. To ensure a strictly fair comparison of execution time between Weave and Rya, we must evaluate both systems on a dataset whose real record count is exactly a power of 2. 

You can use the `get_first_power_of_2_data.py` to crop your processed CSV files down to the largest power of 2 row count. The script also calculates the number of unique keys in the data, which is a required parameter (k) for Rya's OHIST.

Usage: `python process_csv.py <input_file> [column_name] [power_override (e.g., 2^25)]`

Example:
```bash
python3 get_first_power_of_2_data.py Enron_Exploded_Rya_Input.csv Word 2^26

python3 get_first_power_of_2_data.py yellow_tripdata_20212022_Rya_Input.csv pulocationid 2^25

python3 get_first_power_of_2_data.py pokec-relations_Rya_Input.csv source_node 2^24
```

This will output a new file (e.g., `Enron_Exploded_Rya_Input_2^26.csv`) that contains exactly 2^26 rows.


python3 get_first_power_of_2_data.py yellow_tripdata_20112026_Rya_Input.csv pulocationid 2^30