# Ensure virtual environment is activated if applicable
python3 -m venv venv
source venv/bin/activate

# Install pandas in the virtual environment
pip install pandas pyarrow

echo -e "\n========================================"
echo "Phase 1: Merging Parquet Datasets"
echo -e "========================================\n"

echo -e "\n----------------------------------------"
echo "Merge 2020 single year -> yellow_tripdata_2020_wy.parquet..."
echo -e "----------------------------------------\n"
python3 process_NY_Taxi.py merge_single_year 2020

echo -e "\n----------------------------------------"
echo "Merge multi years 2021-2026 -> yellow_tripdata_20212025.parquet..."
echo -e "----------------------------------------\n"
python3 process_NY_Taxi.py merge_multi_year 2021 2026

echo -e "\n----------------------------------------"
echo "Merge multi years 2015-2026 -> yellow_tripdata_20152026.parquet..."
echo -e "----------------------------------------\n"
python3 process_NY_Taxi.py merge_multi_year 2015 2026




echo -e "\n========================================"
echo "Phase 2: Converting Parquet to CSV"
echo -e "========================================\n"

echo -e "\n----------------------------------------"
echo "Convert 2020-01 parquet to CSV -> yellow_tripdata_2020-01.csv..."
echo -e "----------------------------------------\n"
python3 process_NY_Taxi.py convert_to_csv raw_data/yellow_tripdata_2020-01.parquet processed_data/yellow_tripdata_2020-01.csv

echo -e "\n----------------------------------------"
echo "Convert 2020 Parquet to CSV -> yellow_tripdata_2020_wy.csv..."
echo -e "----------------------------------------\n"
python3 process_NY_Taxi.py convert_to_csv processed_data/yellow_tripdata_2020_wy.parquet processed_data/yellow_tripdata_2020_wy.csv

echo -e "\n----------------------------------------"
echo "Convert 2021-2026 Parquet to CSV -> yellow_tripdata_20212026.csv..."
echo -e "----------------------------------------\n"
python3 process_NY_Taxi.py convert_to_csv processed_data/yellow_tripdata_20212026.parquet processed_data/yellow_tripdata_20212026.csv

echo -e "\n----------------------------------------"
echo "Convert 2015-2026 Parquet to CSV -> yellow_tripdata_20152026.csv..."
echo -e "----------------------------------------\n"
python3 process_NY_Taxi.py convert_to_csv processed_data/yellow_tripdata_20152026.parquet processed_data/yellow_tripdata_20152026.csv

# Quit virtual environment
deactivate

echo ""
echo "========================================"
echo "Reminder: The original data has been converted to plaintext CSV."
echo "If you want to perform Rya protocol based on the keys with String types,"
echo "please utilize Step0_Client_Data_Process to map and convert the String kyes"
echo "in the CSV into Integers keys."
echo "========================================"
