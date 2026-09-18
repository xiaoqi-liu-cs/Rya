# Ensure virtual environment is activated if applicable
python3 -m venv venv
source venv/bin/activate

# Install pandas in the virtual environment
pip install pandas pyarrow python-dateutil

# ========================================================
#python3 process_Enron_Email.py --input emails.csv --output processed_data/

python3 process_Enron_Email_Exploded_No_Stop_Word.py --input emails.csv --output processed_data/
# ========================================================

# Quit virtual environment
deactivate

echo ""
echo "========================================"
echo "Reminder: The original data has been converted to plaintext CSV."
echo "If you want to perform Rya protocol based on the keys with String types,"
echo "please utilize Step0_Client_Data_Process to map and convert the String kyes"
echo "in the CSV into Integers keys."
echo "========================================"